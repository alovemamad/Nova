package app.novavpn.core.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager
import app.novavpn.data.log.LogRepository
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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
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
    val cacheContextKey: String = ""
)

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
        val changed = invalidateNow || (prev != null && networkHandle != null && prev != networkHandle)
        if (networkHandle != null) {
            lastObservedNetworkHandle = networkHandle
        }
        if (changed) {
            clearCache(null)
            LogRepository.i(LOG_TAG, "cache invalidated on network change (prev=$prev next=$networkHandle)")
        }
    }

    fun onLinkRecovered(networkHandle: Long?, reason: String) {
        val isSwitchReason = reason.contains("handle_changed", ignoreCase = true) ||
            reason.contains("network_switch", ignoreCase = true)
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
        val dnsLines = arrayOf("udp_dns_1.1.1.1=FAIL", "udp_dns_8.8.8.8=FAIL")
        val dnsScore = AtomicInteger(0)

        val ntpLines = arrayOf(
            "udp_ntp_time.google.com=FAIL",
            "udp_ntp_time.windows.com=FAIL"
        )
        val ntpScore = AtomicInteger(0)

        val quicLines = Array(MASQUE_CANDIDATE_IPS.size) { i ->
            "quic_${MASQUE_CANDIDATE_IPS[i]}=FAIL"
        }
        val quicAnyOk = AtomicInteger(0)

        val h2Result = AtomicReference<Pair<Int, Long>?>(null)
        val dnsPoisonedRef = AtomicInteger(0)
        val poisonedDetailRef = AtomicReference<String?>(null)
        val tcp443Ok = AtomicInteger(0)
        val tcp443Line = AtomicReference("tcp_443=FAIL")
        val dohOkRef = AtomicBoolean(false)
        val dotOkRef = AtomicBoolean(false)
        val ipv6OkRef = AtomicBoolean(true)
        val tcpJitterRef = AtomicReference<String?>(null)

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

                    val quicJobs = MASQUE_CANDIDATE_IPS.mapIndexed { idx, ip ->
                        async {
                            val start = System.nanoTime()
                            val ok = probeQuicReach(ip, underlyingNetwork, openSockets)
                            val ms = elapsedMsSinceNano(start)
                            quicLines[idx] = if (ok) "quic_${ip}=OK ${ms}ms" else "quic_${ip}=FAIL"
                            if (ok) quicAnyOk.incrementAndGet()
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
                        val ok = probeTcp443(underlyingNetwork, openSockets)
                        val ms = elapsedMsSinceNano(start)
                        if (ok) {
                            tcp443Ok.set(1)
                            tcp443Line.set("tcp_443=OK ${ms}ms")
                        }
                    }

                    val dohJob = async {
                        dohOkRef.set(probeDoh(underlyingNetwork, openSockets))
                    }

                    val dotJob = async {
                        dotOkRef.set(probeDot(underlyingNetwork, openSockets))
                    }

                    val ipv6Job = async {
                        ipv6OkRef.set(probeIpv6(underlyingNetwork, openSockets))
                    }

                    (dnsJobs + ntpJobs + quicJobs + listOf(h2Job, hijackJob, tcpJob, dohJob, dotJob, ipv6Job)).awaitAll()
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
        val finalQuic = quicAnyOk.get() > 0
        val finalUdpOpen = classifyUdpOpen(finalUdpScore, finalQuic)
        val finalH2 = h2Result.get()
        val finalDnsPoisoned = dnsPoisonedRef.get() > 0
        val finalTcp443 = tcp443Ok.get() > 0
        val finalDoh = dohOkRef.get()
        val finalDot = dotOkRef.get()
        val finalIpv6Working = ipv6OkRef.get()
        val finalTcpJitter = tcpJitterRef.get()

        val h2Line = if (finalH2 != null) {
            "h2_best=${finalH2.first} ${finalH2.second}ms"
        } else {
            "h2_best=FAIL"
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
            addAll(quicLines)
            add(h2Line)
            add(dnsHijackLine)
            add(tcp443Line.get())
            add("doh_reachable=$finalDoh")
            add("dot_reachable=$finalDot")
            add("ipv6_working=$finalIpv6Working")
            if (finalTcpJitter != null) {
                add("tcp_jitter=$finalTcpJitter")
            }
        }

        val notes = buildList {
            if (!finalUdpOpen && !finalQuic) add("udp_blocked")
            else if (finalUdpScore <= 1 && !finalQuic) add("udp_degraded_no_quic")
            if (finalH2 != null) add("h2_port_${finalH2.first}")
            if (finalDnsPoisoned) {
                add("DNS سیستم آلوده است (${poisonedDetailRef.get() ?: "private/hijacked"})")
            }
            if (!finalTcp443) add("tcp_443_blocked")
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
            probeLines = allProbeLines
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
            "profile($operatorKey): udp=$finalUdpScore/4 quic=$finalQuic h2=$h2Summary dnsPoisoned=$finalDnsPoisoned tcp443=$finalTcp443 -> plan=$planTag"
        )
        return profile
    }

    private fun probeIpv6(network: Network?, registry: MutableSet<Closeable>): Boolean {
        var sock: Socket? = null
        return try {
            sock = createBoundTcpSocket(network, registry)
            sock.soTimeout = 1_500
            sock.connect(InetSocketAddress("2606:4700:4700::1111", 443), 1_500)
            true
        } catch (_: Throwable) {
            false
        } finally {
            sock?.let {
                registry.remove(it)
                runCatching { it.close() }
            }
        }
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
            val wrapped = factory.createSocket(raw, "1.1.1.1", 853, true) as SSLSocket
            ssl = wrapped
            registry.add(wrapped)
            wrapped.soTimeout = 2_000
            wrapped.startHandshake()
            true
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
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean {
        val dcid = ByteArray(8).also { rng.nextBytes(it) }
        val pkt = buildQuicGreasePacket(dcid)
        var ds: DatagramSocket? = null
        return try {
            ds = createBoundUdpSocket(network, PROBE_TIMEOUT_MS, registry)
            val addr = InetAddress.getByName(gatewayIp)
            ds.send(DatagramPacket(pkt, pkt.size, addr, 443))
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

    private suspend fun probeTcp443(
        network: Network?,
        registry: MutableSet<Closeable>
    ): Boolean = coroutineScope {
        val winner = CompletableDeferred<Boolean>()
        val jobs = UDP_DNS_TARGETS.map { ip ->
            launch {
                var sock: Socket? = null
                try {
                    sock = createBoundTcpSocket(network, registry)
                    sock.soTimeout = PROBE_TIMEOUT_MS
                    sock.connect(InetSocketAddress(ip, 443), PROBE_TIMEOUT_MS)
                    winner.complete(true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Ignore failure of single IP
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
            withTimeoutOrNull(PROBE_TIMEOUT_MS.toLong()) { winner.await() } ?: false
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

        private fun buildCacheContextKey(context: Context, operatorKey: String): String {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val network = ConnectivityHelper.underlyingNetwork(cm)
            val capabilities = network?.let { runCatching { cm?.getNetworkCapabilities(it) }.getOrNull() }
                ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
            val transport = capabilities?.let { caps ->
                listOf(
                    NetworkCapabilities.TRANSPORT_CELLULAR to "cellular",
                    NetworkCapabilities.TRANSPORT_WIFI to "wifi",
                    NetworkCapabilities.TRANSPORT_ETHERNET to "ethernet"
                ).filter { (type, _) -> caps.hasTransport(type) }
                    .joinToString("+") { it.second }
                    .ifBlank { "other" }
            } ?: "offline"
            val subId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
                    .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            } else {
                SubscriptionManager.INVALID_SUBSCRIPTION_ID
            }
            val networkHandle = network?.let { runCatching { it.networkHandle }.getOrNull() } ?: -1L
            return "${normalizeOperatorKey(operatorKey)}|handle=$networkHandle|transport=$transport|subId=$subId"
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

        fun isH3NotViable(udpScore: Int, quicReachable: Boolean): Boolean {
            return !quicReachable
        }

        fun recommendPlan(p: NetworkProfile, hasCountry: Boolean): ConnectPlan {
            val h3Blocked = isH3NotViable(p.udpScore, p.quicReachable)
            return if (h3Blocked) {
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
            } else {
                ConnectPlan(
                    carrier = CarrierChoice.H3,
                    usePsiphon = false,
                    firstPort = null,
                    reasonFa = "UDP و QUIC روی این شبکه باز است؛ اتصال با H3 برقرار می‌شود"
                )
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
                    add("h2_best=${if (p.h2Port != null) "${p.h2Port} ${p.h2LatencyMs ?: 0}ms" else "FAIL"}")
                    add("dns_poisoned=${p.dnsPoisoned}")
                    add("tcp_443=${if (p.tcp443) "OK" else "FAIL"}")
                }
                add("recommended_carrier=${plan.carrier.name}")
                add("recommended_psiphon=${plan.usePsiphon}")
                if (p.notes.isNotEmpty()) {
                    add("notes=${p.notes.joinToString("; ")}")
                }
            }
            return lines.joinToString("\n")
        }
    }
}
