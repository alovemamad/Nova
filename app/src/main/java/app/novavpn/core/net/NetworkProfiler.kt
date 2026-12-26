package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

enum class CarrierChoice {
    H3,
    H2
}

data class ConnectPlan(
    val carrier: CarrierChoice,
    val usePsiphon: Boolean,
    val firstPort: Int?,
    val reasonFa: String
)

data class H3PolicyDecision(
    val blockH3: Boolean,
    val disagreedWithHistory: Boolean,
    val reason: String
)

@Serializable
data class NetworkProfile(
    val operatorKey: String,
    val atMs: Long,
    val udpOpen: Boolean,
    val udpScore: Int,
    val quicReachable: Boolean,
    val h2Port: Int?,
    val h2LatencyMs: Long?,
    val dnsPoisoned: Boolean,
    val tcp443: Boolean,
    val dohReachable: Boolean = false,
    val dotReachable: Boolean = false,
    val tcpJitterStats: String? = null,
    val ipv6Working: Boolean = true,
    val probedMtu: Int? = null,
    val notes: List<String>,
    val probeLines: List<String> = emptyList(),
    val cacheContextKey: String = "",
    val h2V6Reachable: Boolean? = null,
    val h2V6LatencyMs: Long? = null,
    val tcpPortsOpen: List<Int> = emptyList(),
    val dnsOverTcpReachable: Boolean? = null,
    val dnsOverTcpLatencyMs: Long? = null,
    val rttMedianMs: Long? = null,
    val quicAnsweredEndpoints: List<String> = emptyList(),
    val h3StunOpenerOk: Boolean? = null,
    val mobileNetworkToken: String = "",
    val h3Dataplane: H3DataplaneState = H3DataplaneState.UNKNOWN,
    val plainH3Failed: Boolean = false,
    val h3ViaSucceeded: Boolean = false,
    val h3ProbeState: H3ProbeState? = null,
    val h3ProbeSummary: String? = null
)

@Serializable
enum class H3DataplaneState {
    OK,
    FAIL,
    UNKNOWN
}

/**
 * Clean-room pre-connect network profiler (~3s parallel probes) that characterizes the active
 * physical network (UDP DNS/NTP, QUIC Version Negotiation, H2 race over ports 443/4500, system DNS
 * poisoning, and TCP/443 reachability) and recommends whether to start with H3 or skip straight
 * to H2 (+Psiphon when an exit country is selected).
 */
class NetworkProfiler(
    private val context: Context? = null,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val cacheContextProvider: (String) -> String = { operatorKey ->
        context?.let { buildCacheContextKey(it, operatorKey) } ?: normalizeOperatorKey(operatorKey)
    }
) {
    private val memoryCache = ConcurrentHashMap<String, NetworkProfile>()
    private val profileMutex = Mutex()
    private val _latestProfile = MutableStateFlow<NetworkProfile?>(null)
    val latestProfile: StateFlow<NetworkProfile?> = _latestProfile.asStateFlow()

    @Volatile
    private var lastObservedNetworkHandle: Long? = null
    @Volatile
    private var lastObservedCacheContextKey: String? = null

    private val prefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun cached(operatorKey: String): NetworkProfile? {
        val normKey = normalizeOperatorKey(operatorKey)
        if (normKey.isEmpty()) return null
        val expectedContextKey = cacheContextProvider(normKey)
        observeCacheContext(expectedContextKey)
        val now = nowMs()
        val inMem = memoryCache[normKey]
        if (inMem != null) {
            if (!isCacheExpired(inMem.atMs, now) && inMem.cacheContextKey == expectedContextKey) {
                return inMem
            }
            memoryCache.remove(normKey)
        }
        val storedJson = prefs?.getString(prefKey(normKey), null) ?: return null
        val decoded = runCatching { cacheJson.decodeFromString<NetworkProfile>(storedJson) }.getOrNull()
        if (decoded == null || isCacheExpired(decoded.atMs, now) || decoded.cacheContextKey != expectedContextKey) {
            prefs?.edit()?.remove(prefKey(normKey))?.apply()
            return null
        }
        memoryCache[normKey] = decoded
        return decoded
    }

    internal fun putCached(profile: NetworkProfile) {
        val normKey = normalizeOperatorKey(profile.operatorKey)
        if (normKey.isEmpty()) return
        val contextKey = cacheContextProvider(normKey)
        observeCacheContext(contextKey)
        val normalized = profile.copy(operatorKey = normKey, cacheContextKey = contextKey)
        memoryCache[normKey] = normalized
        _latestProfile.value = normalized
        runCatching {
            prefs?.edit()?.putString(prefKey(normKey), cacheJson.encodeToString(normalized))?.apply()
        }
    }

    fun clearCache(operatorKey: String? = null) {
        if (operatorKey.isNullOrBlank()) {
            memoryCache.clear()
            _latestProfile.value = null
            lastObservedCacheContextKey = null
            runCatching { prefs?.edit()?.clear()?.apply() }
        } else {
            val normKey = normalizeOperatorKey(operatorKey)
            memoryCache.remove(normKey)
            if (_latestProfile.value?.operatorKey == normKey) {
                _latestProfile.value = null
            }
            runCatching { prefs?.edit()?.remove(prefKey(normKey))?.apply() }
        }
    }

    private fun observeCacheContext(contextKey: String) {
        val previous = lastObservedCacheContextKey
        if (previous != null && previous != contextKey) {
            clearCache()
            LogRepository.i(LOG_TAG, "cache invalidated on operator/SIM/transport change")
        }
        lastObservedCacheContextKey = contextKey
    }

    fun onNetworkChanged(networkHandle: Long?, invalidateNow: Boolean = false) {
        val prev = lastObservedNetworkHandle
        if (networkHandle != null) {
            lastObservedNetworkHandle = networkHandle
        }
        if (invalidateNow) {
            clearCache(null)
            LogRepository.i(LOG_TAG, "cache invalidated on explicit network switch (prev=$prev next=$networkHandle)")
        } else if (prev != null && networkHandle != null && prev != networkHandle) {
            // A7: Do not clear cached NetProfile on mere handle churn / route switch; contextKey (operator/SSID/SIM/transport) handles real changes.
            LogRepository.d(LOG_TAG, "network handle changed (prev=$prev next=$networkHandle); keeping cache within TTL until context changes")
        }
    }

    fun onLinkRecovered(networkHandle: Long?, reason: String) {
        val isSwitchReason = reason.contains("network_switch", ignoreCase = true)
        onNetworkChanged(networkHandle, invalidateNow = isSwitchReason)
    }

    fun recommend(p: NetworkProfile, hasCountry: Boolean): ConnectPlan =
        recommendPlan(p, hasCountry)

    suspend fun profile(
        operatorKey: String,
        force: Boolean = false
    ): NetworkProfile = profile(
        operatorKey = operatorKey,
        force = force,
        masqueSni = VpnProfile.DEFAULT_MASQUE_SNI,
        includeExtendedDiagnostics = false
    )

    suspend fun profile(
        operatorKey: String,
        force: Boolean = false,
        masqueSni: String = VpnProfile.DEFAULT_MASQUE_SNI,
        includeExtendedDiagnostics: Boolean = false
    ): NetworkProfile {
        val normKey = normalizeOperatorKey(operatorKey).ifEmpty { "unknown" }
        if (!force) {
            cached(normKey)?.let { hit ->
                _latestProfile.value = hit
                return hit
            }
        }
        return profileMutex.withLock {
            if (!force) {
                cached(normKey)?.let { hit ->
                    _latestProfile.value = hit
                    return@withLock hit
                }
            }
            val result = withContext(Dispatchers.IO) {
                executeAllProbes(
                    operatorKey = normKey,
                    masqueSni = masqueSni.trim().ifBlank { VpnProfile.DEFAULT_MASQUE_SNI },
                    includeExtendedDiagnostics = includeExtendedDiagnostics
                )
            }.copy(cacheContextKey = cacheContextProvider(normKey))
            putCached(result)
            result
        }
    }

    private suspend fun executeAllProbes(
        operatorKey: String,
        masqueSni: String,
        includeExtendedDiagnostics: Boolean = false
    ): NetworkProfile {
        val cm = context?.getSystemService(ConnectivityManager::class.java)
        val underlyingNetwork = ConnectivityHelper.underlyingNetwork(cm)
        if (underlyingNetwork != null) {
            runCatching { underlyingNetwork.networkHandle }.getOrNull()?.let { handle ->
                lastObservedNetworkHandle = handle
            }
        }

        val openSockets = ConcurrentHashMap.newKeySet<Closeable>()
        val dnsLines = arrayOf("udp_dns_1.1.1.1=TIMEOUT", "udp_dns_8.8.8.8=TIMEOUT")
        val dnsScore = AtomicInteger(0)

        val ntpLines = arrayOf(
            "udp_ntp_time.google.com=TIMEOUT",
            "udp_ntp_time.windows.com=TIMEOUT"
        )
        val ntpScore = AtomicInteger(0)

        val quicTargets = MASQUE_CANDIDATE_IPS.flatMap { ip ->
            QUIC_CANDIDATE_PORTS.map { port -> ip to port }
        }
        val quicAnswered = Collections.synchronizedList(mutableListOf<String>())
        val quicAnyOk = AtomicInteger(0)
        val quicStunAnyOk = AtomicInteger(0)
        val quicStunAnswered = Collections.synchronizedList(mutableListOf<String>())
        val quicSemaphore = Semaphore(QUIC_PROBE_MAX_CONCURRENCY)

        val h2Result = AtomicReference<Pair<Int, Long>?>(null)
        val dnsPoisonedRef = AtomicInteger(0)
        val poisonedDetailRef = AtomicReference<String?>(null)
        val tcp443Ok = AtomicInteger(0)
        val tcp443Line = AtomicReference("tcp_443=TIMEOUT")
        val openPortsMap = ConcurrentHashMap<Int, Long>()
        val dnsTcpResultRef = AtomicReference<Pair<Boolean, Long>?>(null)
        val rttMedianRef = AtomicReference<Long?>(null)
        val dohOkRef = AtomicBoolean(false)
        val dotOkRef = AtomicBoolean(false)
        val ipv6OkRef = AtomicReference<Boolean?>(null)
        val h2V6ResultRef = AtomicReference<Pair<Boolean, Long>?>(null)
        val tcpJitterRef = AtomicReference<String?>(null)
        val h3MultiSampleRef = AtomicReference<H3MultiSampleReport?>(null)

        try {
            withTimeoutOrNull(TOTAL_CAP_MS) {
                coroutineScope {
                    val dnsJobs = UDP_DNS_TARGETS.mapIndexed { idx, ip ->
                        async {
                            val start = System.nanoTime()
                            val ok = probeUdpDns(ip, underlyingNetwork, openSockets)
                            val ms = elapsedMsSinceNano(start)
                            dnsLines[idx] = if (ok) "udp_dns_${ip}=OK ${ms}ms" else "udp_dns_${ip}=FAIL"
                            if (ok) dnsScore.incrementAndGet()
                        }
                    }

                    val ntpJobs = NTP_HOSTS.mapIndexed { idx, host ->
                        async {
                            val start = System.nanoTime()
                            val outcome = probeUdpNtp(host, underlyingNetwork, openSockets)
                            val ms = elapsedMsSinceNano(start)
                            when (outcome) {
                                NtpProbeOutcome.OK -> {
                                    ntpLines[idx] = "udp_ntp_${host}=OK ${ms}ms"
                                    ntpScore.incrementAndGet()
                                }
                                NtpProbeOutcome.SKIPPED_POISONED -> {
                                    ntpLines[idx] = "udp_ntp_${host}=FAIL(dns_poisoned)"
                                }
                                NtpProbeOutcome.FAIL -> {
                                    ntpLines[idx] = "udp_ntp_${host}=FAIL"
                                }
                            }
                        }
                    }

                    val quicJob = async {
                        withTimeoutOrNull(QUIC_PROBE_CAP_MS) {
                            coroutineScope {
                                val plainJobs = quicTargets.map { (ip, port) ->
                                    async {
                                        quicSemaphore.withPermit {
                                            val start = System.nanoTime()
                                            val ok = probeQuicReach(ip, port, underlyingNetwork, openSockets)
                                            if (ok) {
                                                val ms = elapsedMsSinceNano(start)
                                                val ep = "$ip:$port"
                                                quicAnswered.add(ep)
                                                quicAnyOk.incrementAndGet()
                                                LogRepository.d(LOG_TAG, "quic_answered=$ep (${ms}ms)")
                                            }
                                        }
                                    }
                                }
                                val stunTargets = MASQUE_CANDIDATE_IPS.take(2).flatMap { ip ->
                                    listOf(443, 4500).map { port -> ip to port }
                                }
                                val stunJobs = stunTargets.map { (ip, port) ->
                                    async {
                                        quicSemaphore.withPermit {
                                            val start = System.nanoTime()
                                            val ok = probeQuicReachWithStunOpener(ip, port, underlyingNetwork, openSockets)
                                            if (ok) {
                                                val ms = elapsedMsSinceNano(start)
                                                val ep = "$ip:$port"
                                                quicStunAnswered.add(ep)
                                                quicStunAnyOk.incrementAndGet()
                                                LogRepository.d(LOG_TAG, "quic_stun_opener_answered=$ep (${ms}ms)")
                                            }
                                        }
                                    }
                                }
                                (plainJobs + stunJobs).awaitAll()
                                val multiReport = H3MultiSampleProbe.run(
                                    operatorKey = operatorKey,
                                    network = underlyingNetwork,
                                    registry = openSockets,
                                    nowMs = nowMs()
                                )
                                h3MultiSampleRef.set(multiReport)
                            }
                        }
                    }

                    val h2Job = async {
                        val win = raceH2Candidates(masqueSni, underlyingNetwork, openSockets)
                        if (win != null) {
                            h2Result.set(win)
                        }
                    }

                    val hijackJob = async {
                        val poisonedIp = probeDnsHijack(underlyingNetwork)
                        if (poisonedIp != null) {
                            dnsPoisonedRef.set(1)
                            poisonedDetailRef.set(poisonedIp)
                        }
                    }

                    val tcpJob = async {
                        val start = System.nanoTime()
                        val ok = probeTcpPort(UDP_DNS_TARGETS, 443, PROBE_TIMEOUT_MS, underlyingNetwork, openSockets)
                        val ms = elapsedMsSinceNano(start)
                        if (ok && ms < PROBE_TIMEOUT_MS - 20L) {
                            tcp443Ok.set(1)
                            openPortsMap[443] = ms
                            tcp443Line.set("tcp_443=OK ${ms}ms")
                        } else if (ok) {
                            tcp443Line.set("tcp_443=timeout")
                        } else {
                            tcp443Line.set("tcp_443=FAIL")
                        }
                    }

                    val extraTcpJobs = EXTRA_TCP_PORTS.map { port ->
                        async {
                            val start = System.nanoTime()
                            val ok = probeTcpPort(UDP_DNS_TARGETS, port, PROBE_TIMEOUT_MS, underlyingNetwork, openSockets)
                            val ms = elapsedMsSinceNano(start)
                            if (ok && ms < PROBE_TIMEOUT_MS - 20L) {
                                openPortsMap[port] = ms
                            } else if (ok) {
                                openPortsMap[port] = -1L // sentinel for timeout
                            }
                        }
                    }

                    val dnsTcpJob = async {
                        val start = System.nanoTime()
                        val ok = probeDnsOverTcp53(UDP_DNS_TARGETS, underlyingNetwork, openSockets)
                        val ms = elapsedMsSinceNano(start)
                        dnsTcpResultRef.set(ok to ms)
                    }

                    val rttJob = async {
                        val med = probeRttMedian(underlyingNetwork, openSockets)
                        if (med != null) {
                            rttMedianRef.set(med)
                        }
                    }

                    val dohJob = async {
                        dohOkRef.set(probeDoh(underlyingNetwork, openSockets))
                    }

                    val dotJob = async {
                        dotOkRef.set(probeDot(underlyingNetwork, openSockets))
                    }

                    val ipv6AndH2V6Job = async {
                        val v6Ok = probeIpv6(underlyingNetwork, openSockets)
                        ipv6OkRef.set(v6Ok)
                        if (v6Ok) {
                            val t0 = System.nanoTime()
                            val h2V6Ok = probeH2Ipv6(underlyingNetwork, openSockets)
                            val ms = elapsedMsSinceNano(t0)
                            h2V6ResultRef.set(h2V6Ok to ms)
                        }
                    }

                    (dnsJobs + ntpJobs + extraTcpJobs + listOf(
                        quicJob,
                        h2Job,
                        hijackJob,
                        tcpJob,
                        dnsTcpJob,
                        rttJob,
                        dohJob,
                        dotJob,
                        ipv6AndH2V6Job
                    )).awaitAll()
                }
            }
            if (includeExtendedDiagnostics) {
                val targetPort = h2Result.get()?.first ?: 443
                withTimeoutOrNull(2_500L) {
                    val jitter = probeTcpJitter(masqueSni, targetPort, underlyingNetwork, openSockets)
                    if (jitter != null) {
                        tcpJitterRef.set(jitter)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                openSockets.forEach { sock ->
                    runCatching { sock.close() }
                }
                openSockets.clear()
            }
        }

        val finalUdpScore = (dnsScore.get() + ntpScore.get()).coerceIn(0, 4)
        val answeredList = synchronized(quicAnswered) { quicAnswered.distinct() }
        val stunAnsweredList = synchronized(quicStunAnswered) { quicStunAnswered.distinct() }
        val multiSample = h3MultiSampleRef.get()
        val plainQuicOk = answeredList.isNotEmpty() || quicAnyOk.get() > 0 || multiSample?.state == H3ProbeState.OPEN
        val stunQuicOk = stunAnsweredList.isNotEmpty() || quicStunAnyOk.get() > 0
        // R8: Only CLOSED (two consecutive rounds <20%) may classify H3 as unreachable; PARTIAL stays viable.
        val finalQuic = when (multiSample?.state) {
            H3ProbeState.OPEN -> true
            H3ProbeState.PARTIAL -> true
            H3ProbeState.CLOSED -> stunQuicOk
            null -> plainQuicOk || stunQuicOk
        }
        val finalUdpOpen = classifyUdpOpen(finalUdpScore, finalQuic)
        val finalH2 = h2Result.get()
        val finalDnsPoisoned = dnsPoisonedRef.get() > 0
        val finalTcp443 = tcp443Ok.get() > 0
        val finalDoh = dohOkRef.get()
        val finalDot = dotOkRef.get()
        val finalIpv6Working = ipv6OkRef.get() ?: false
        val finalH2V6 = h2V6ResultRef.get()
        val finalOpenPorts = openPortsMap.filterValues { it > 0L }.keys.sorted()
        val finalDnsTcp = dnsTcpResultRef.get()
        val finalRttMedian = rttMedianRef.get()
        val finalTcpJitter = tcpJitterRef.get()

        val h2Line = if (finalH2 != null) {
            "h2_best=${finalH2.first} ${finalH2.second}ms"
        } else {
            "h2_best=FAIL"
        }
        val quicSummaryLines = buildList {
            if (answeredList.isNotEmpty()) {
                LogRepository.d(LOG_TAG, answeredList.joinToString(" ") { ep -> "quic_$ep=OK" })
                add("quic_ok_count=${answeredList.size}")
            } else {
                add("quic_ports(${QUIC_CANDIDATE_PORTS.joinToString(",")})=FAIL")
            }
            add("quic_plain=${if (plainQuicOk) "OK" else "FAIL"}")
            add("quic_stun_opener=${if (stunQuicOk) "OK" else "FAIL"}")
        }
        val h2V6Line = when {
            ipv6OkRef.get() == false -> "h2_v6=SKIP(ipv6_down)"
            finalH2V6 == null -> "h2_v6=TIMEOUT"
            finalH2V6.first -> "h2_v6=OK ${finalH2V6.second}ms"
            else -> "h2_v6=FAIL"
        }
        val dnsTcpLine = when {
            finalDnsTcp == null -> "dns_tcp_53=TIMEOUT"
            finalDnsTcp.first -> "dns_tcp_53=OK ${finalDnsTcp.second}ms"
            else -> "dns_tcp_53=FAIL"
        }
        val extraTcpLines = EXTRA_TCP_PORTS.map { port ->
            val lat = openPortsMap[port]
            when {
                lat == null -> "tcp_${port}=FAIL"
                lat < 0L -> "tcp_${port}=timeout"
                else -> "tcp_${port}=OK ${lat}ms"
            }
        }
        val dnsHijackLine = buildString {
            append("dns_poisoned=").append(finalDnsPoisoned)
            poisonedDetailRef.get()?.let { detail ->
                append(" (").append(detail).append(')')
            }
        }
        val allProbeLines = buildList {
            addAll(dnsLines)
            addAll(ntpLines)
            addAll(quicSummaryLines)
            add(h2Line)
            add(h2V6Line)
            add(dnsHijackLine)
            add(tcp443Line.get())
            addAll(extraTcpLines)
            add(dnsTcpLine)
            if (finalRttMedian != null) add("rtt_median=${finalRttMedian}ms")
            add("doh_reachable=$finalDoh")
            add("dot_reachable=$finalDot")
            add("ipv6_working=$finalIpv6Working")
            if (finalTcpJitter != null) {
                add("tcp_jitter=$finalTcpJitter")
            }
        }

        val notes = buildList {
            when (multiSample?.state) {
                H3ProbeState.PARTIAL -> add("h3_partial_flaky (${multiSample.okCount}/${multiSample.totalCount})")
                H3ProbeState.CLOSED -> add("h3_closed_2rounds (${multiSample.okCount}/${multiSample.totalCount})")
                H3ProbeState.OPEN -> add("h3_open (${multiSample.okCount}/${multiSample.totalCount})")
                null -> Unit
            }
            if (!plainQuicOk && !stunQuicOk && multiSample?.state != H3ProbeState.PARTIAL) {
                add("UDP به Cloudflare پاسخ نداد (نیاز به تأیید با تونل واقعی)")
            } else if (!plainQuicOk && stunQuicOk) {
                add("h3_needs_stun_opener")
            }
            // R8: If UDP:53 timed out while NTP responded (ntpScore > 0), do NOT conclude UDP is completely blocked.
            if (dnsScore.get() == 0 && ntpScore.get() > 0) {
                add("udp53_timeout_but_ntp_ok")
            } else if (!finalUdpOpen && !finalQuic && ntpScore.get() == 0) {
                add("udp_blocked")
            } else if (finalUdpScore == 0 && finalQuic) {
                add("udp_partial_quic_ok")
            } else if (finalUdpScore <= 1 && !finalQuic && ntpScore.get() == 0) {
                add("udp_degraded_no_quic")
            }
            if (finalH2 != null) add("h2_port_${finalH2.first}")
            if (finalH2V6?.first == true) add("h2_v6_ok")
            if (finalDnsPoisoned) {
                add("DNS سیستم آلوده است (${poisonedDetailRef.get() ?: "private/hijacked"})")
            }
            if (!finalTcp443) add("tcp_443_blocked")
            if (finalDnsTcp?.first == true) add("dns_tcp_53_ok")
            if (!finalDoh) add("doh_blocked")
            if (!finalIpv6Working && finalTcp443) add("ipv6_unreachable")
            if (finalTcpJitter?.contains("THROTTLE", ignoreCase = true) == true) add("tcp_throttle")
        }

        val profile = NetworkProfile(
            operatorKey = operatorKey,
            atMs = nowMs(),
            udpOpen = finalUdpOpen,
            udpScore = finalUdpScore,
            quicReachable = finalQuic,
            h2Port = finalH2?.first,
            h2LatencyMs = finalH2?.second,
            dnsPoisoned = finalDnsPoisoned,
            tcp443 = finalTcp443,
            dohReachable = finalDoh,
            dotReachable = finalDot,
            tcpJitterStats = finalTcpJitter,
            ipv6Working = finalIpv6Working,
            probedMtu = null,
            notes = notes,
            probeLines = allProbeLines,
            h2V6Reachable = finalH2V6?.first,
            h2V6LatencyMs = finalH2V6?.second,
            tcpPortsOpen = finalOpenPorts,
            dnsOverTcpReachable = finalDnsTcp?.first,
            dnsOverTcpLatencyMs = finalDnsTcp?.second,
            rttMedianMs = finalRttMedian,
            quicAnsweredEndpoints = (answeredList + stunAnsweredList).distinct(),
            h3StunOpenerOk = stunQuicOk,
            mobileNetworkToken = context?.let { readMobileNetworkToken(it) }.orEmpty(),
            h3ProbeState = multiSample?.state,
            h3ProbeSummary = multiSample?.formatEvidence()
        )

        allProbeLines.forEach { line ->
            LogRepository.i(LOG_TAG, line)
        }
        val planPreview = recommend(profile, hasCountry = false)
        val planTag = when {
            planPreview.carrier == CarrierChoice.H2 -> "H2"
            else -> "H3"
        }
        val h2Summary = if (finalH2 != null) "${finalH2.first}@${finalH2.second}ms" else "none"
        LogRepository.i(
            LOG_TAG,
            "profile($operatorKey): udp=$finalUdpScore/4 quic_plain=$plainQuicOk quic_stun=$stunQuicOk quic=$finalQuic answered=${answeredList.size} h2=$h2Summary h2_v6=${finalH2V6?.first} dnsTcp53=${finalDnsTcp?.first} rttMed=${finalRttMedian}ms dnsPoisoned=$finalDnsPoisoned tcp443=$finalTcp443 -> plan=$planTag"
        )
        return profile
    }

    private suspend fun probeIpv6(network: Network?, registry: MutableSet<Closeable>): Boolean = coroutineScope {
        val winner = CompletableDeferred<Boolean>()
        val jobs = IPV6_CONNECTIVITY_TARGETS.map { ip ->
            launch {
                var sock: Socket? = null
                try {
                    sock = createBoundTcpSocket(network, registry)
                    sock.soTimeout = IPV6_PROBE_TIMEOUT_MS
                    sock.connect(InetSocketAddress(ip, 443), IPV6_PROBE_TIMEOUT_MS)
                    winner.complete(true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                } finally {
                    sock?.let {
                        registry.remove(it)
                        runCatching { it.close() }
                    }
                }
            }
        }
        val watcher = launch {
            jobs.forEach { it.join() }
            if (!winner.isCompleted) winner.complete(false)
        }
        val ok = try {
            withTimeoutOrNull(IPV6_PROBE_TIMEOUT_MS.toLong()) { winner.await() } ?: false
        } finally {
            watcher.cancel()
            jobs.forEach { it.cancel() }
        }
        ok
    }

    private fun probeH2Ipv6(network: Network?, registry: MutableSet<Closeable>): Boolean {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = createBoundTcpSocket(network, registry)
            raw.soTimeout = IPV6_PROBE_TIMEOUT_MS
            raw.connect(InetSocketAddress(H2_V6_TARGET_IP, 443), IPV6_PROBE_TIMEOUT_MS)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(raw, H2_V6_SNI, 443, true) as SSLSocket
            ssl = wrapped
            registry.add(wrapped)
            wrapped.soTimeout = IPV6_PROBE_TIMEOUT_MS
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(H2_V6_SNI))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                params.applicationProtocols = arrayOf("h2", "http/1.1")
            }
            wrapped.sslParameters = params
            wrapped.startHandshake()
            true
        } catch (_: Throwable) {
            false
        } finally {
            ssl?.let {
                registry.remove(it)
                runCatching { it.close() }
            }
            raw?.let {
                registry.remove(it)
                runCatching { it.close() }
            }
        }
    }

    private fun probeDnsOverTcp53(
        dnsServerIps: List<String>,
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean {
        val txId = rng.nextInt(0x10000)
        val framedQuery = buildTcpDnsQueryFrame("example.com", txId)
        for (ip in dnsServerIps) {
            var sock: Socket? = null
            try {
                sock = createBoundTcpSocket(network, registry)
                sock.soTimeout = PROBE_TIMEOUT_MS
                sock.connect(InetSocketAddress(ip, 53), PROBE_TIMEOUT_MS)
                val out = sock.getOutputStream()
                out.write(framedQuery)
                out.flush()
                val dis = DataInputStream(sock.getInputStream())
                val len = dis.readUnsignedShort()
                if (len in 12..4096) {
                    val reply = ByteArray(len)
                    dis.readFully(reply)
                    if (isValidDnsReply(reply, len, txId)) {
                        return true
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
            } finally {
                sock?.let {
                    registry.remove(it)
                    runCatching { it.close() }
                }
            }
        }
        return false
    }

    private fun probeRttMedian(
        network: Network?,
        registry: MutableSet<Closeable>
    ): Long? {
        val targetIp = UDP_DNS_TARGETS.firstOrNull() ?: return null
        val samples = mutableListOf<Long>()
        repeat(3) {
            val t0 = System.nanoTime()
            var sock: Socket? = null
            val ok = try {
                sock = createBoundTcpSocket(network, registry)
                sock.soTimeout = 1_200
                sock.connect(InetSocketAddress(targetIp, 443), 1_200)
                true
            } catch (_: Throwable) {
                false
            } finally {
                sock?.let {
                    registry.remove(it)
                    runCatching { it.close() }
                }
            }
            if (ok) {
                samples.add(elapsedMsSinceNano(t0))
            }
        }
        return computeMedianMs(samples)
    }

    private fun probeTcpJitter(
        sni: String,
        port: Int,
        network: Network?,
        registry: MutableSet<Closeable>
    ): String? {
        val gatewayIp = MASQUE_CANDIDATE_IPS.firstOrNull() ?: return null
        val samples = mutableListOf<Long>()
        var failCount = 0
        for (i in 0 until 5) {
            val t0 = System.nanoTime()
            var raw: Socket? = null
            var ssl: SSLSocket? = null
            val ok = try {
                raw = createBoundTcpSocket(network, registry)
                raw.soTimeout = 900
                raw.connect(InetSocketAddress(gatewayIp, port), 900)
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                val wrapped = factory.createSocket(raw, sni, port, true) as SSLSocket
                ssl = wrapped
                registry.add(wrapped)
                wrapped.soTimeout = 900
                val params = wrapped.sslParameters
                params.serverNames = listOf(SNIHostName(sni))
                wrapped.sslParameters = params
                wrapped.startHandshake()
                true
            } catch (_: Throwable) {
                false
            } finally {
                ssl?.let {
                    registry.remove(it)
                    runCatching { it.close() }
                }
                raw?.let {
                    registry.remove(it)
                    runCatching { it.close() }
                }
            }
            if (ok) {
                samples.add(elapsedMsSinceNano(t0))
            } else {
                failCount++
            }
        }
        if (samples.isEmpty()) return "min=0ms median=0ms max=0ms fail=$failCount THROTTLE"
        val sorted = samples.sorted()
        val min = sorted.first()
        val median = sorted[sorted.size / 2]
        val max = sorted.last()
        val isThrottle = failCount > 0 || (median > 0 && max > median * 4)
        return "min=${min}ms median=${median}ms max=${max}ms fail=$failCount${if (isThrottle) " THROTTLE" else ""}"
    }

    private fun probeDoh(network: Network?, registry: MutableSet<Closeable>): Boolean {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = createBoundTcpSocket(network, registry)
            raw.soTimeout = 2_000
            raw.connect(InetSocketAddress("1.1.1.1", 443), 2_000)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(raw, "cloudflare-dns.com", 443, true) as SSLSocket
            ssl = wrapped
            registry.add(wrapped)
            wrapped.soTimeout = 2_000
            wrapped.startHandshake()
            val out = wrapped.outputStream
            val req = "GET /dns-query?name=example.com&type=A HTTP/1.1\r\nHost: cloudflare-dns.com\r\nAccept: application/dns-json\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII)
            out.write(req)
            out.flush()
            val buf = ByteArray(256)
            val read = wrapped.inputStream.read(buf)
            if (read > 0) {
                val resp = String(buf, 0, read, Charsets.US_ASCII)
                resp.contains("200 OK") || resp.contains("Answer")
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    private fun probeDot(network: Network?, registry: MutableSet<Closeable>): Boolean {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = createBoundTcpSocket(network, registry)
            raw.soTimeout = 2_000
            raw.connect(InetSocketAddress("1.1.1.1", 853), 2_000)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(raw, "cloudflare-dns.com", 853, true) as SSLSocket
            ssl = wrapped
            registry.add(wrapped)
            wrapped.soTimeout = 2_000
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName("cloudflare-dns.com"))
            params.endpointIdentificationAlgorithm = "HTTPS"
            wrapped.sslParameters = params
            wrapped.startHandshake()
            if (!wrapped.session.isValid) return false
            val txId = 0x4E56
            val query = buildTcpDnsQueryFrame("example.com", txId)
            val out = wrapped.outputStream
            out.write(query)
            out.flush()
            val input = DataInputStream(wrapped.inputStream)
            val respLen = input.readUnsignedShort()
            if (respLen < 12 || respLen > 4096) return false
            val resp = ByteArray(respLen)
            input.readFully(resp)
            val respTxId = ((resp[0].toInt() and 0xFF) shl 8) or (resp[1].toInt() and 0xFF)
            respTxId == txId
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { ssl?.close() }
            runCatching { raw?.close() }
        }
    }

    private fun createBoundUdpSocket(
        network: Network?,
        timeoutMs: Int,
        registry: MutableSet<Closeable>
    ): DatagramSocket {
        val ds = DatagramSocket()
        ds.soTimeout = timeoutMs
        if (network != null) {
            runCatching { network.bindSocket(ds) }
        }
        registry.add(ds)
        return ds
    }

    private fun createBoundTcpSocket(
        network: Network?,
        registry: MutableSet<Closeable>
    ): Socket {
        val s = if (network != null) {
            runCatching { network.socketFactory.createSocket() }.getOrElse {
                Socket().also { raw -> runCatching { network.bindSocket(raw) } }
            }
        } else {
            Socket()
        }
        registry.add(s)
        return s
    }

    private fun resolveAllInetAddresses(network: Network?, host: String): Array<InetAddress> {
        if (network != null) {
            val netResolved = runCatching { network.getAllByName(host) }.getOrNull()
            if (!netResolved.isNullOrEmpty()) return netResolved
        }
        return InetAddress.getAllByName(host)
    }

    private fun probeUdpDns(
        dnsServerIp: String,
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean {
        val txId = rng.nextInt(0x10000)
        val query = buildDnsAQuery("example.com", txId)
        var ds: DatagramSocket? = null
        return try {
            ds = createBoundUdpSocket(network, PROBE_TIMEOUT_MS, registry)
            val addr = InetAddress.getByName(dnsServerIp)
            ds.send(DatagramPacket(query, query.size, addr, 53))
            val rxBuf = ByteArray(512)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            ds.receive(rxPacket)
            isValidDnsReply(rxBuf, rxPacket.length, txId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            if (ds != null) {
                registry.remove(ds)
                runCatching { ds.close() }
            }
        }
    }

    private enum class NtpProbeOutcome {
        OK,
        FAIL,
        SKIPPED_POISONED
    }

    private fun probeUdpNtp(
        host: String,
        network: Network?,
        registry: MutableSet<Closeable>
    ): NtpProbeOutcome {
        val candidates = runCatching { resolveAllInetAddresses(network, host) }.getOrNull()
            .orEmpty()
            .filterIsInstance<Inet4Address>()
        if (candidates.isEmpty()) return NtpProbeOutcome.FAIL
        val cleanIp = candidates.firstOrNull { addr ->
            val ip = addr.hostAddress ?: return@firstOrNull false
            !isPoisonedAnswer(ip)
        } ?: return NtpProbeOutcome.SKIPPED_POISONED

        val req = buildNtpRequest()
        var ds: DatagramSocket? = null
        return try {
            ds = createBoundUdpSocket(network, PROBE_TIMEOUT_MS, registry)
            ds.send(DatagramPacket(req, req.size, cleanIp, 123))
            val rxBuf = ByteArray(128)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            ds.receive(rxPacket)
            if (isValidNtpReply(rxPacket.length)) NtpProbeOutcome.OK else NtpProbeOutcome.FAIL
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            NtpProbeOutcome.FAIL
        } finally {
            if (ds != null) {
                registry.remove(ds)
                runCatching { ds.close() }
            }
        }
    }

    private fun probeQuicReach(
        gatewayIp: String,
        port: Int,
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean {
        val dcid = ByteArray(8).also { rng.nextBytes(it) }
        val pkt = buildQuicGreasePacket(dcid)
        var ds: DatagramSocket? = null
        return try {
            ds = createBoundUdpSocket(network, PROBE_TIMEOUT_MS, registry)
            val addr = InetAddress.getByName(gatewayIp)
            ds.send(DatagramPacket(pkt, pkt.size, addr, port))
            val rxBuf = ByteArray(1500)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            ds.receive(rxPacket)
            isQuicVersionNegotiation(rxBuf, rxPacket.length)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            if (ds != null) {
                registry.remove(ds)
                runCatching { ds.close() }
            }
        }
    }

    private fun probeQuicReachWithStunOpener(
        gatewayIp: String,
        port: Int,
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean {
        val stunPkt = buildStunBindingRequest()
        val dcid = ByteArray(8).also { rng.nextBytes(it) }
        val quicPkt = buildQuicGreasePacket(dcid)
        var ds: DatagramSocket? = null
        return try {
            ds = createBoundUdpSocket(network, PROBE_TIMEOUT_MS, registry)
            val addr = InetAddress.getByName(gatewayIp)
            ds.send(DatagramPacket(stunPkt, stunPkt.size, addr, port))
            ds.send(DatagramPacket(quicPkt, quicPkt.size, addr, port))
            val rxBuf = ByteArray(1500)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            ds.receive(rxPacket)
            isQuicVersionNegotiation(rxBuf, rxPacket.length)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            if (ds != null) {
                registry.remove(ds)
                runCatching { ds.close() }
            }
        }
    }

    private suspend fun raceH2Candidates(
        sni: String,
        network: Network?,
        parentRegistry: MutableSet<Closeable>
    ): Pair<Int, Long>? {
        val winner = CompletableDeferred<Pair<Int, Long>?>()
        val localSockets = ConcurrentHashMap.newKeySet<Closeable>()
        val targets = MASQUE_CANDIDATE_IPS.flatMap { ip ->
            H2_CANDIDATE_PORTS.map { port -> ip to port }
        }
        val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val jobs = targets.map { (ip, port) ->
            raceScope.launch {
                val t0 = System.nanoTime()
                var raw: Socket? = null
                var ssl: SSLSocket? = null
                try {
                    raw = createBoundTcpSocket(network, localSockets).also { parentRegistry.add(it) }
                    raw.soTimeout = H2_RACE_TIMEOUT_MS
                    raw.connect(InetSocketAddress(ip, port), H2_RACE_TIMEOUT_MS)
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val wrapped = factory.createSocket(raw, sni, port, true) as SSLSocket
                    ssl = wrapped
                    localSockets.add(wrapped)
                    parentRegistry.add(wrapped)
                    wrapped.soTimeout = H2_RACE_TIMEOUT_MS
                    val params = wrapped.sslParameters
                    params.serverNames = listOf(SNIHostName(sni))
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        params.applicationProtocols = arrayOf("h2", "http/1.1")
                    }
                    wrapped.sslParameters = params
                    wrapped.startHandshake()
                    val latencyMs = elapsedMsSinceNano(t0)
                    winner.complete(port to latencyMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Handled by timeout or sibling winner
                } finally {
                    ssl?.let {
                        localSockets.remove(it)
                        parentRegistry.remove(it)
                        runCatching { it.close() }
                    }
                    raw?.let {
                        localSockets.remove(it)
                        parentRegistry.remove(it)
                        runCatching { it.close() }
                    }
                }
            }
        }

        return try {
            val allDone = raceScope.launch {
                jobs.forEach { it.join() }
                if (!winner.isCompleted) {
                    winner.complete(null)
                }
            }
            val result = withTimeoutOrNull(H2_RACE_TIMEOUT_MS.toLong()) {
                winner.await()
            }
            allDone.cancel()
            result
        } finally {
            jobs.forEach { it.cancel() }
            localSockets.forEach { sock ->
                parentRegistry.remove(sock)
                runCatching { sock.close() }
            }
            localSockets.clear()
        }
    }

    private suspend fun probeDnsHijack(network: Network?): String? = coroutineScope {
        val checks = DNS_HIJACK_HOSTS.map { host ->
            async {
                val addrs = runCatching { resolveAllInetAddresses(network, host) }.getOrNull().orEmpty()
                for (addr in addrs) {
                    if (addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (isPoisonedAnswer(ip)) {
                            return@async "$host->$ip"
                        }
                    }
                }
                null
            }
        }
        checks.awaitAll().firstOrNull { !it.isNullOrBlank() }
    }

    private suspend fun probeTcpPort(
        ips: List<String>,
        port: Int,
        timeoutMs: Int,
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean = coroutineScope {
        val winner = CompletableDeferred<Boolean>()
        val jobs = ips.map { ip ->
            launch {
                var sock: Socket? = null
                try {
                    sock = createBoundTcpSocket(network, registry)
                    sock.soTimeout = timeoutMs
                    sock.connect(InetSocketAddress(ip, port), timeoutMs)
                    winner.complete(true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                } finally {
                    sock?.let {
                        registry.remove(it)
                        runCatching { it.close() }
                    }
                }
            }
        }
        val watcher = launch {
            jobs.forEach { it.join() }
            if (!winner.isCompleted) winner.complete(false)
        }
        val ok = try {
            withTimeoutOrNull(timeoutMs.toLong()) { winner.await() } ?: false
        } finally {
            watcher.cancel()
            jobs.forEach { it.cancel() }
        }
        ok
    }

    companion object {
        const val LOG_TAG = "NetProfile"
        const val CACHE_TTL_MS = 10L * 60L * 1000L // 10 minutes
        const val TOTAL_CAP_MS = 5_000L
        const val PROBE_TIMEOUT_MS = 1_500
        const val QUIC_PROBE_CAP_MS = 1_500L
        const val QUIC_PROBE_MAX_CONCURRENCY = 24
        const val IPV6_PROBE_TIMEOUT_MS = 2_000
        const val H2_RACE_TIMEOUT_MS = 3_000
        private const val PREFS_NAME = "nova_network_profiler"
        private const val PREF_KEY_PREFIX = "profile_"

        val MASQUE_CANDIDATE_IPS: List<String> = listOf(
            "162.159.198.1",
            "162.159.198.2",
            "162.159.199.1",
            "162.159.199.2"
        )
        val MASQUE_CANDIDATE_IPV6S: List<String> = listOf(
            "2606:4700:103::1",
            "2606:4700:103::2"
        )
        val IPV6_CONNECTIVITY_TARGETS: List<String> = listOf(
            "2606:4700:4700::1111",
            "2606:4700:103::1"
        )
        const val H2_V6_TARGET_IP = "2606:4700:103::1"
        const val H2_V6_SNI = "www.chess.com"
        val EXTRA_TCP_PORTS: List<Int> = listOf(80, 8080, 8443)
        val QUIC_CANDIDATE_PORTS: List<Int> = listOf(443, 4500, 4443, 8443, 500, 1701, 8095)
        val H2_CANDIDATE_PORTS: List<Int> = listOf(443, 4500)
        val UDP_DNS_TARGETS: List<String> = listOf("1.1.1.1", "8.8.8.8")
        val NTP_HOSTS: List<String> = listOf("time.google.com", "time.windows.com")
        val DNS_HIJACK_HOSTS: List<String> = listOf("dns.google", "one.one.one.one", "example.com")

        private val rng = SecureRandom()
        private val cacheJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        private val POISONED_EXACT_IPS = setOf(
            "10.10.34.34",
            "10.10.34.35",
            "10.10.34.36"
        )

        private fun normalizeOperatorKey(key: String): String =
            key.trim().lowercase(Locale.US)

        fun readActiveDataSimSubId(context: Context): Int? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return null
            val subId = runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
                .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            return subId.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
        }

        fun readMobileNetworkToken(context: Context): String {
            val tm = runCatching { context.applicationContext.getSystemService(TelephonyManager::class.java) }.getOrNull()
                ?: return ""
            val subId = readActiveDataSimSubId(context)
            val scopedTm = if (subId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { tm.createForSubscriptionId(subId) }.getOrDefault(tm)
            } else {
                tm
            }
            val op = runCatching {
                scopedTm.networkOperator?.trim()?.takeIf { it.isNotBlank() }
                    ?: scopedTm.simOperator?.trim()?.takeIf { it.isNotBlank() }
            }.getOrNull().orEmpty()
            val netType = try {
                @Suppress("MissingPermission")
                scopedTm.dataNetworkType
            } catch (_: Throwable) {
                TelephonyManager.NETWORK_TYPE_UNKNOWN
            }
            return "$op#$netType"
        }

        fun readActiveTransportLabel(context: Context): String {
            val cm = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
                ?: return "offline"
            val network = ConnectivityHelper.underlyingNetwork(cm)
            val capabilities = network?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
                ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
            return capabilities?.let { caps ->
                listOf(
                    NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
                    NetworkCapabilities.TRANSPORT_WIFI to "wifi",
                    NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet"
                ).filter { (type, _) -> caps.hasTransport(type) }
                    .joinToString("+") { it.second }
                    .ifBlank { "other" }
            } ?: "offline"
        }

        internal fun buildCacheContextKey(
            operatorKey: String,
            networkHandle: Long,
            transport: String,
            subId: Int?,
            mobileNetwork: String
        ): String =
            "${normalizeOperatorKey(operatorKey)}|handle=$networkHandle|transport=$transport|subId=${subId ?: -1}|mobile=${mobileNetwork.trim()}"

        private fun buildCacheContextKey(context: Context, operatorKey: String): String {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = ConnectivityHelper.underlyingNetwork(cm)
            val transport = readActiveTransportLabel(context)
            val subId = readActiveDataSimSubId(context)
            val mobileNetwork = readMobileNetworkToken(context)
            val networkHandle = network?.let { runCatching { it.networkHandle }.getOrNull() } ?: -1L
            return buildCacheContextKey(
                operatorKey = operatorKey,
                networkHandle = networkHandle,
                transport = transport,
                subId = subId,
                mobileNetwork = mobileNetwork
            )
        }

        private fun prefKey(normKey: String): String = "$PREF_KEY_PREFIX$normKey"

        private fun elapsedMsSinceNano(startNano: Long): Long =
            ((System.nanoTime() - startNano) / 1_000_000L).coerceAtLeast(1L)

        fun isCacheExpired(atMs: Long, nowMs: Long, ttlMs: Long = CACHE_TTL_MS): Boolean {
            if (atMs <= 0L) return true
            val age = nowMs - atMs
            return age < 0L || age >= ttlMs
        }

        fun classifyUdpOpen(udpScore: Int, quicReachable: Boolean): Boolean =
            udpScore >= 1 || quicReachable

        fun isH3NotViable(@Suppress("UNUSED_PARAMETER") udpScore: Int, quicReachable: Boolean): Boolean {
            return !quicReachable
        }

        fun resolveH3Policy(
            profile: NetworkProfile?,
            learnedCombo: LearnedMasqueCombo?,
            operatorKey: String,
            simSubId: Int?,
            transport: String,
            nowMs: Long,
            isManualChoice: Boolean = false,
            currentHardFailure: Boolean = false,
            verifyTrafficFailed: Boolean = false
        ): H3PolicyDecision {
            if (isManualChoice) {
                return H3PolicyDecision(
                    blockH3 = false,
                    disagreedWithHistory = false,
                    reason = "manual_choice"
                )
            }
            if (currentHardFailure || verifyTrafficFailed) {
                return H3PolicyDecision(
                    blockH3 = true,
                    disagreedWithHistory = false,
                    reason = if (verifyTrafficFailed) "verify_tunnel_traffic_failed" else "current_hard_failure"
                )
            }
            if (profile?.h3ProbeState == H3ProbeState.PARTIAL) {
                return H3PolicyDecision(
                    blockH3 = false,
                    disagreedWithHistory = false,
                    reason = "h3_probe_partial_try_both"
                )
            }
            if (LearnedComboPolicy.isH3Blocked(learnedCombo, nowMs)) {
                return H3PolicyDecision(
                    blockH3 = true,
                    disagreedWithHistory = false,
                    reason = "recent_h3_hard_block"
                )
            }
            if (profile != null && isH3NotViable(profile.udpScore, profile.quicReachable)) {
                val hasFreshH3 = LearnedComboPolicy.hasFreshH3Success(
                    combo = learnedCombo,
                    networkOperatorKey = operatorKey,
                    simSubId = simSubId,
                    transport = transport,
                    nowMs = nowMs
                )
                return if (hasFreshH3) {
                    H3PolicyDecision(
                        blockH3 = false,
                        disagreedWithHistory = true,
                        reason = "profile disagrees with history"
                    )
                } else {
                    H3PolicyDecision(
                        blockH3 = true,
                        disagreedWithHistory = false,
                        reason = "quic_unreachable"
                    )
                }
            }
            return H3PolicyDecision(
                blockH3 = false,
                disagreedWithHistory = false,
                reason = "quic_viable"
            )
        }

        fun computeMedianMs(samples: List<Long>): Long? {
            if (samples.isEmpty()) return null
            val sorted = samples.sorted()
            return sorted[sorted.size / 2]
        }

        fun buildTcpDnsQueryFrame(domain: String, txId: Int): ByteArray {
            val payload = buildDnsAQuery(domain, txId)
            val framed = ByteArray(2 + payload.size)
            framed[0] = ((payload.size ushr 8) and 0xFF).toByte()
            framed[1] = (payload.size and 0xFF).toByte()
            System.arraycopy(payload, 0, framed, 2, payload.size)
            return framed
        }

        fun recommendPlan(p: NetworkProfile, hasCountry: Boolean): ConnectPlan {
            val h3Blocked = isH3NotViable(p.udpScore, p.quicReachable)
            return when {
                p.quicReachable && p.plainH3Failed && p.h3ViaSucceeded -> {
                    ConnectPlan(
                        carrier = CarrierChoice.H3,
                        usePsiphon = true,
                        firstPort = null,
                        reasonFa = "QUIC پاسخ می‌دهد ولی دادهٔ H3 مستقیم عبور نمی‌کند؛ با handshake از طریق Psiphon کار می‌کند"
                    )
                }
                h3Blocked -> {
                    val reason = if (hasCountry) {
                        "QUIC روی این اپراتور پاسخ نداد (امتیاز UDP=${p.udpScore})؛ H3 غیرفعال و از H2 + Psiphon استفاده می‌شود"
                    } else {
                        "QUIC روی این اپراتور پاسخ نداد (امتیاز UDP=${p.udpScore})؛ H3 غیرفعال و از H2 استفاده می‌شود"
                    }
                    ConnectPlan(
                        carrier = CarrierChoice.H2,
                        usePsiphon = hasCountry,
                        firstPort = p.h2Port,
                        reasonFa = reason
                    )
                }
                else -> {
                    ConnectPlan(
                        carrier = CarrierChoice.H3,
                        usePsiphon = false,
                        firstPort = null,
                        reasonFa = "UDP و QUIC روی این شبکه باز است؛ اتصال با H3 برقرار می‌شود"
                    )
                }
            }
        }

        fun buildDnsAQuery(domain: String, txId: Int): ByteArray {
            val labels = domain.trim().trimEnd('.').split('.').filter { it.isNotEmpty() }
            val qnameSize = labels.sumOf { 1 + it.length } + 1
            val buf = ByteArray(12 + qnameSize + 4)
            // Transaction ID (2 bytes)
            buf[0] = ((txId ushr 8) and 0xFF).toByte()
            buf[1] = (txId and 0xFF).toByte()
            // Flags: standard query, recursion desired (0x0100)
            buf[2] = 0x01
            buf[3] = 0x00
            // QDCOUNT = 1
            buf[4] = 0x00
            buf[5] = 0x01
            var offset = 12
            for (label in labels) {
                val bytes = label.toByteArray(Charsets.US_ASCII)
                val len = bytes.size.coerceAtMost(63)
                buf[offset++] = len.toByte()
                System.arraycopy(bytes, 0, buf, offset, len)
                offset += len
            }
            buf[offset++] = 0x00 // root label
            // QTYPE = A (0x0001)
            buf[offset++] = 0x00
            buf[offset++] = 0x01
            // QCLASS = IN (0x0001)
            buf[offset++] = 0x00
            buf[offset] = 0x01
            return buf
        }

        fun isValidDnsReply(packet: ByteArray, length: Int, expectedTxId: Int): Boolean {
            if (length < 12 || packet.size < 12) return false
            val replyTxId = ((packet[0].toInt() and 0xFF) shl 8) or (packet[1].toInt() and 0xFF)
            val isResponse = (packet[2].toInt() and 0x80) != 0
            return isResponse && replyTxId == (expectedTxId and 0xFFFF)
        }

        fun buildNtpRequest(): ByteArray {
            val buf = ByteArray(48)
            buf[0] = 0x1B // LI=0, VN=3, Mode=3 (client)
            return buf
        }

        fun isValidNtpReply(length: Int): Boolean = length >= 48

        fun buildStunBindingRequest(): ByteArray {
            // RFC 5389 20-byte STUN Binding Request with magic cookie 0x2112A442
            val buf = ByteArray(20)
            buf[0] = 0x00
            buf[1] = 0x01
            buf[2] = 0x00
            buf[3] = 0x00
            buf[4] = 0x21
            buf[5] = 0x12
            buf[6] = 0xA4.toByte()
            buf[7] = 0x42
            val txId = ByteArray(12).also { rng.nextBytes(it) }
            System.arraycopy(txId, 0, buf, 8, 12)
            return buf
        }

        fun buildQuicGreasePacket(dcid: ByteArray = ByteArray(8).also { rng.nextBytes(it) }): ByteArray {
            val normalizedDcid = if (dcid.size <= 20 && dcid.isNotEmpty()) dcid else dcid.copyOf(8)
            val buf = ByteArray(1200)
            // Long Header form (1) + Fixed Bit (1) + Packet Type 0 (Initial) + PN length 4 bytes
            buf[0] = 0xC3.toByte()
            // Reserved greasing version 0x1a2a3a4a triggers Version Negotiation on compliant QUIC servers
            buf[1] = 0x1A
            buf[2] = 0x2A
            buf[3] = 0x3A
            buf[4] = 0x4A
            // DCID length + bytes
            buf[5] = normalizedDcid.size.toByte()
            System.arraycopy(normalizedDcid, 0, buf, 6, normalizedDcid.size)
            // SCID length = 0
            buf[6 + normalizedDcid.size] = 0x00
            return buf
        }

        fun isQuicVersionNegotiation(packet: ByteArray, length: Int): Boolean {
            if (length < 7 || packet.size < 7) return false
            val longHeader = (packet[0].toInt() and 0x80) != 0
            val versionIsZero = packet[1] == 0.toByte() &&
                packet[2] == 0.toByte() &&
                packet[3] == 0.toByte() &&
                packet[4] == 0.toByte()
            return longHeader && versionIsZero
        }

        fun isPoisonedAnswer(ip: String): Boolean {
            val trimmed = ip.trim()
            if (trimmed in POISONED_EXACT_IPS) return true
            val parts = trimmed.split('.')
            if (parts.size != 4) return false
            val b0 = parts[0].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b1 = parts[1].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b2 = parts[2].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b3 = parts[3].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            // Sanity check all octets parsed cleanly
            if (b2 !in 0..255 || b3 !in 0..255) return false
            return when {
                b0 == 10 -> true // 10.0.0.0/8 (includes 10.10.34.x)
                b0 == 127 -> true // 127.0.0.0/8
                b0 == 192 && b1 == 168 -> true // 192.168.0.0/16
                b0 == 172 && b1 in 16..31 -> true // 172.16.0.0/12
                else -> false
            }
        }

        fun formatPlainTextReport(p: NetworkProfile, hasCountry: Boolean = false): String {
            val plan = recommendPlan(p, hasCountry)
            val isoTime = runCatching {
                DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(p.atMs))
            }.getOrElse { p.atMs.toString() }
            val lines = buildList {
                add("nova_network_profile=v1")
                add("operatorKey=${p.operatorKey}")
                add("time=$isoTime")
                add("udp_score=${p.udpScore}/4")
                add("udp_open=${p.udpOpen}")
                add("quic_reachable=${p.quicReachable}")
                if (p.probeLines.isNotEmpty()) {
                    addAll(p.probeLines)
                } else {
                    if (p.h3StunOpenerOk != null) add("quic_stun_opener=${p.h3StunOpenerOk}")
                    add("h2_best=${if (p.h2Port != null) "${p.h2Port} ${p.h2LatencyMs ?: 0}ms" else "FAIL"}")
                    add("dns_poisoned=${p.dnsPoisoned}")
                    add("tcp_443=${if (p.tcp443) "OK" else "FAIL"}")
                }
                add("h3_dataplane=${p.h3Dataplane.name}")
                if (p.quicReachable && p.plainH3Failed && p.h3ViaSucceeded) {
                    add("recommended_carrier=H3+handshake-via")
                    add("recommended_carrier_fa=H3 با handshake از طریق Psiphon")
                } else {
                    add("recommended_carrier=${plan.carrier.name}")
                }
                add("recommended_psiphon=${plan.usePsiphon}")
                if (p.notes.isNotEmpty()) {
                    add("notes=${p.notes.joinToString("; ")}")
                }
            }
            return lines.joinToString("\n")
        }
    }
}
