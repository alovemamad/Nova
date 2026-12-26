// Adapted from mirarr-app/network-checker (GPL-3.0), lib/core/services/masque_sni_scanner.dart
package app.novavpn.core.antifilter

import app.novavpn.core.net.NetworkProfile
import app.novavpn.core.net.NetworkProfiler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.util.Collections
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate

/**
 * Injectable probe backend so [AntiFilterScanner] is unit-testable with fake sockets/probes
 * without live network or SIM access.
 */
interface AntiFilterProbeBackend {
    suspend fun probeGateway(
        host: String,
        port: Int,
        sni: String,
        timeoutMs: Int
    ): GatewayProbeEntry?

    suspend fun probeSni(
        gatewayHost: String,
        gatewayPort: Int,
        sni: String,
        uploadBytes: Int,
        minUploadKbps: Double,
        timeoutMs: Int
    ): SniScanEntry

    suspend fun probeReachability(
        target: MasquePresets.ReachabilityTarget,
        socksHost: String?,
        socksPort: Int?,
        timeoutMs: Int
    ): ReachabilityEntry

    suspend fun probeInTunnelDns(
        socksHost: String,
        socksPort: Int,
        timeoutMs: Int
    ): Boolean

    suspend fun probeMtuStep(
        targetHost: String,
        mtu: Int,
        timeoutMs: Int
    ): Boolean
}

data class AntiFilterScanConfig(
    val totalTimeoutMs: Long = 25_000L,
    val gatewayConcurrency: Int = 24,
    val gatewayProbeTimeoutMs: Int = 2_000,
    val sniMaxCandidates: Int = 12,
    val sniMaxWorkers: Int = 3,
    val sniUploadBytes: Int = 256 * 1024,
    val minUploadKbps: Double = 50.0,
    val sniProbeTimeoutMs: Int = 4_000,
    val reachabilityTimeoutMs: Int = 2_500,
    val mtuSteps: List<Int> = listOf(1500, 1400, 1280)
) {
    companion object {
        const val DEFAULT_MIN_UPLOAD_KBPS_MOBILE = 20.0
        const val DEFAULT_MIN_UPLOAD_KBPS_WIFI = 50.0

        fun defaultMinUploadKbpsForTransport(transport: String): Double {
            val t = transport.trim().lowercase()
            return if (t.contains("cell") || t.contains("mobile") || t.contains("lte") || t.contains("4g") || t.contains("5g") || t.contains("3g")) {
                DEFAULT_MIN_UPLOAD_KBPS_MOBILE
            } else {
                DEFAULT_MIN_UPLOAD_KBPS_WIFI
            }
        }
    }
}

/**
 * Bounded, cancellable X1.1 anti-filtering scanner.
 * All phases run within [AntiFilterScanConfig.totalTimeoutMs] (default <= 25s) and stream
 * [AntiFilterProgress] updates to the UI.
 */
class AntiFilterScanner(
    private val backend: AntiFilterProbeBackend = DefaultAntiFilterProbeBackend(),
    private val config: AntiFilterScanConfig = AntiFilterScanConfig(),
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    fun scanStream(
        scope: AntiFilterScopeKey,
        userSnis: List<String> = emptyList(),
        existingProfile: NetworkProfile? = null,
        h3StunOpenerOk: Boolean? = null,
        tunnelSocksHost: String? = null,
        tunnelSocksPort: Int? = null
    ): Flow<AntiFilterProgress> = channelFlow {
        val startedAt = nowMs()
        val deadlineMs = startedAt + config.totalTimeoutMs
        val viaTunnel = tunnelSocksPort != null && tunnelSocksPort in 1..65535
        val ipv6Working = existingProfile?.ipv6Working ?: false

        var gateways: List<GatewayProbeEntry> = emptyList()
        var sniEntries: List<SniScanEntry> = emptyList()
        var reachability: List<ReachabilityEntry> = emptyList()
        var probedMtu: Int? = existingProfile?.probedMtu
        var inTunnelDnsOk: Boolean? = null
        val directUdpDnsOk = (existingProfile?.udpScore ?: 0) >= 1
        var dnsSummary = DnsScanSummary(
            poisoned = existingProfile?.dnsPoisoned ?: false,
            dohReachable = existingProfile?.dohReachable ?: false,
            dotReachable = existingProfile?.dotReachable ?: false,
            directUdpDnsOk = directUdpDnsOk,
            inTunnelDnsWorks = null
        )
        val notes = mutableListOf<String>()

        fun snapshotResult(isCancelled: Boolean = false): AntiFilterScanResult {
            val tcp443CfBlocked = gateways.none { it.port == 443 && !it.isIpv6 } &&
                (existingProfile?.tcp443 == false || (gateways.isEmpty() && !isCancelled))
            return AntiFilterScanResult(
                scope = scope,
                scannedAtMs = nowMs(),
                durationMs = (nowMs() - startedAt).coerceAtLeast(1L),
                viaTunnel = viaTunnel,
                gateways = gateways,
                sniResults = sniEntries.sortedWith(
                    compareByDescending<SniScanEntry> { it.ok }
                        .thenByDescending { it.uploadKbps }
                        .thenBy { it.rttMs ?: Long.MAX_VALUE }
                ),
                quicReachable = existingProfile?.quicReachable,
                h3StunOpenerOk = h3StunOpenerOk ?: existingProfile?.h3StunOpenerOk,
                dns = dnsSummary,
                reachability = reachability,
                probedMtu = probedMtu,
                ipv4Works = gateways.any { !it.isIpv6 } || (existingProfile?.tcp443 ?: true),
                ipv6Working = ipv6Working,
                h2V6Works = existingProfile?.h2V6Reachable == true,
                tcp443CfBlocked = tcp443CfBlocked,
                cancelled = isCancelled,
                notes = notes.toList()
            )
        }

        try {
            // (a) Gateway race (concurrency <= 24, per-probe 2s); only include IPv6 when data-plane verified
            trySend(AntiFilterProgress(AntiFilterStage.GATEWAY_RACE, 0, 1, "gateway_race", partialResult = snapshotResult()))
            val gwRemaining = (deadlineMs - nowMs()).coerceAtMost(6_000L)
            if (gwRemaining > 200L) {
                val gwCandidates = MasquePresets.buildGatewayCandidates(existingProfile?.h2V6Reachable == true)
                val probeSni = userSnis.firstNotNullOfOrNull { MasquePresets.normalizeDomain(it) }
                    ?: "www.cloudflare.com"
                gateways = raceGateways(gwCandidates, probeSni, gwRemaining)
                trySend(
                    AntiFilterProgress(
                        stage = AntiFilterStage.GATEWAY_RACE,
                        completed = 1,
                        total = 1,
                        detail = "gateways=${gateways.size}",
                        partialResult = snapshotResult()
                    )
                )
            }

            // (b) SNI scan on best gateway (max 12 candidates, maxWorkers 3, 256 KB upload)
            val bestGw = gateways.firstOrNull()
            val sniCandidates = MasquePresets.buildSniCandidates(userSnis, config.sniMaxCandidates)
            trySend(AntiFilterProgress(AntiFilterStage.SNI_SCAN, 0, sniCandidates.size, "sni_scan"))
            val sniRemaining = (deadlineMs - nowMs()).coerceAtMost(10_000L)
            if (bestGw != null && sniCandidates.isNotEmpty() && sniRemaining > 300L) {
                sniEntries = scanSnis(bestGw, sniCandidates, sniRemaining)
                val okCount = sniEntries.count { it.ok }
                val throttledCount = sniEntries.count { it.isThrottled }
                if (okCount == 0 && existingProfile?.quicReachable == true) {
                    val h3Candidates = sniCandidates.take(5).joinToString(",")
                    notes.add("h2_sni_empty_quic_open(throttled=$throttledCount):$h3Candidates")
                } else if (okCount == 0 && throttledCount > 0) {
                    notes.add("h2_sni_throttled=$throttledCount")
                }
                trySend(
                    AntiFilterProgress(
                        stage = AntiFilterStage.SNI_SCAN,
                        completed = sniEntries.size,
                        total = sniCandidates.size,
                        detail = "sni_ok=$okCount,throttled=$throttledCount",
                        partialResult = snapshotResult()
                    )
                )
            } else if (bestGw == null) {
                notes.add("no_reachable_gateway")
            }

            // (c) H3 check: reuse existing NetworkProfiler result, never re-implement QUIC VN probes here
            val effectiveStunOk = h3StunOpenerOk ?: existingProfile?.h3StunOpenerOk
            trySend(
                AntiFilterProgress(
                    stage = AntiFilterStage.H3_CHECK,
                    completed = 1,
                    total = 1,
                    detail = "quic=${existingProfile?.quicReachable},stun=$effectiveStunOk",
                    partialResult = snapshotResult()
                )
            )

            // (d) DNS check: reuse NetworkProfiler poisoned/DoH/DoT + optional in-tunnel DNS verification
            trySend(AntiFilterProgress(AntiFilterStage.DNS_CHECK, 0, 1, "dns_check"))
            if (viaTunnel && (deadlineMs - nowMs()) > 300L) {
                inTunnelDnsOk = withTimeoutOrNull(minOf(2_500L, deadlineMs - nowMs())) {
                    backend.probeInTunnelDns(
                        socksHost = tunnelSocksHost ?: "127.0.0.1",
                        socksPort = tunnelSocksPort!!,
                        timeoutMs = 2_000
                    )
                }
            }
            dnsSummary = DnsScanSummary(
                poisoned = existingProfile?.dnsPoisoned ?: false,
                dohReachable = existingProfile?.dohReachable ?: false,
                dotReachable = existingProfile?.dotReachable ?: false,
                directUdpDnsOk = directUdpDnsOk,
                inTunnelDnsWorks = inTunnelDnsOk
            )
            trySend(
                AntiFilterProgress(
                    stage = AntiFilterStage.DNS_CHECK,
                    completed = 1,
                    total = 1,
                    detail = "poisoned=${dnsSummary.poisoned}",
                    partialResult = snapshotResult()
                )
            )

            // (e) Reachability matrix (via tunnel when connected, direct when down)
            val targets = MasquePresets.reachabilityTargets
            trySend(AntiFilterProgress(AntiFilterStage.REACHABILITY, 0, targets.size, "reachability"))
            val reachRemaining = (deadlineMs - nowMs()).coerceAtMost(5_000L)
            if (reachRemaining > 300L) {
                reachability = checkReachability(
                    targets = targets,
                    socksHost = if (viaTunnel) (tunnelSocksHost ?: "127.0.0.1") else null,
                    socksPort = if (viaTunnel) tunnelSocksPort else null,
                    budgetMs = reachRemaining
                )
            }
            trySend(
                AntiFilterProgress(
                    stage = AntiFilterStage.REACHABILITY,
                    completed = reachability.size,
                    total = targets.size,
                    detail = "blocked=${reachability.count { !it.reachable }}",
                    partialResult = snapshotResult()
                )
            )

            // (f) MTU black-hole probe (1500/1400/1280 steps; store measured MTU only)
            trySend(AntiFilterProgress(AntiFilterStage.MTU_PROBE, 0, config.mtuSteps.size, "mtu_probe"))
            val mtuHost = bestGw?.host ?: "1.1.1.1"
            val mtuRemaining = (deadlineMs - nowMs()).coerceAtMost(3_000L)
            if (mtuRemaining > 200L) {
                probedMtu = probeLargestMtu(mtuHost, mtuRemaining) ?: probedMtu
            }
            trySend(
                AntiFilterProgress(
                    stage = AntiFilterStage.MTU_PROBE,
                    completed = config.mtuSteps.size,
                    total = config.mtuSteps.size,
                    detail = "mtu=${probedMtu ?: "unknown"}",
                    partialResult = snapshotResult()
                )
            )

            val result = snapshotResult(isCancelled = false)
            send(
                AntiFilterProgress(
                    stage = AntiFilterStage.COMPLETE,
                    completed = 1,
                    total = 1,
                    detail = "done",
                    partialResult = result
                )
            )
        } catch (ce: CancellationException) {
            // Neutral cancellation via trySend only (never emit in finally or violate Flow transparency)
            trySend(
                AntiFilterProgress(
                    stage = AntiFilterStage.CANCELLED,
                    detail = "cancelled",
                    partialResult = snapshotResult(isCancelled = true)
                )
            )
            throw ce
        }
    }.flowOn(Dispatchers.IO)

    suspend fun scan(
        scope: AntiFilterScopeKey,
        userSnis: List<String> = emptyList(),
        existingProfile: NetworkProfile? = null,
        h3StunOpenerOk: Boolean? = null,
        tunnelSocksHost: String? = null,
        tunnelSocksPort: Int? = null
    ): AntiFilterScanResult {
        var finalResult: AntiFilterScanResult? = null
        scanStream(
            scope = scope,
            userSnis = userSnis,
            existingProfile = existingProfile,
            h3StunOpenerOk = h3StunOpenerOk,
            tunnelSocksHost = tunnelSocksHost,
            tunnelSocksPort = tunnelSocksPort
        ).collect { progress ->
            if (progress.partialResult != null) {
                finalResult = progress.partialResult
            }
        }
        return finalResult ?: AntiFilterScanResult(
            scope = scope,
            scannedAtMs = nowMs(),
            durationMs = 0L,
            viaTunnel = tunnelSocksPort != null && tunnelSocksPort in 1..65535,
            cancelled = true
        )
    }

    internal suspend fun raceGateways(
        candidates: List<Pair<String, Int>>,
        probeSni: String,
        budgetMs: Long
    ): List<GatewayProbeEntry> {
        val results = Collections.synchronizedList(mutableListOf<GatewayProbeEntry>())
        val semaphore = Semaphore(config.gatewayConcurrency.coerceIn(1, 24))
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                candidates.map { (host, port) ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val hit = runCatching {
                                backend.probeGateway(host, port, probeSni, config.gatewayProbeTimeoutMs)
                            }.onFailure { if (it is CancellationException) throw it }.getOrNull()
                            if (hit != null) {
                                results.add(hit)
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return synchronized(results) {
            results.sortedBy { it.rttMs }
        }
    }

    internal suspend fun scanSnis(
        gateway: GatewayProbeEntry,
        snis: List<String>,
        budgetMs: Long
    ): List<SniScanEntry> {
        val limited = snis.take(config.sniMaxCandidates)
        val results = Collections.synchronizedList(mutableListOf<SniScanEntry>())
        val semaphore = Semaphore(config.sniMaxWorkers.coerceIn(1, 3))
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                limited.map { sni ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val entry = try {
                                backend.probeSni(
                                    gatewayHost = gateway.host,
                                    gatewayPort = gateway.port,
                                    sni = sni,
                                    uploadBytes = config.sniUploadBytes,
                                    minUploadKbps = config.minUploadKbps,
                                    timeoutMs = config.sniProbeTimeoutMs
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                SniScanEntry(
                                    sni = sni,
                                    gateway = gateway.endpoint,
                                    ok = false,
                                    rejectReason = SniRejectReason.TIMEOUT,
                                    error = t.message
                                )
                            }
                            results.add(entry)
                        }
                    }
                }.awaitAll()
            }
        }
        return synchronized(results) { results.toList() }
    }

    internal suspend fun checkReachability(
        targets: List<MasquePresets.ReachabilityTarget>,
        socksHost: String?,
        socksPort: Int?,
        budgetMs: Long
    ): List<ReachabilityEntry> {
        val viaTunnel = socksPort != null && socksPort in 1..65535
        val results = Collections.synchronizedList(mutableListOf<ReachabilityEntry>())
        val semaphore = Semaphore(6)
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                targets.map { target ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            val entry = try {
                                backend.probeReachability(target, socksHost, socksPort, config.reachabilityTimeoutMs)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                ReachabilityEntry(
                                    serviceId = target.id,
                                    host = target.host,
                                    reachable = false,
                                    viaTunnel = viaTunnel,
                                    error = t.message
                                )
                            }
                            results.add(entry)
                        }
                    }
                }.awaitAll()
            }
        }
        val byId = synchronized(results) { results.associateBy { it.serviceId } }
        return targets.mapNotNull { byId[it.id] }
    }

    internal suspend fun probeLargestMtu(
        targetHost: String,
        budgetMs: Long
    ): Int? {
        val ordered = config.mtuSteps.sortedDescending()
        return withTimeoutOrNull(budgetMs) {
            for (mtu in ordered) {
                currentCoroutineContext().ensureActive()
                val ok = runCatching {
                    backend.probeMtuStep(targetHost, mtu, 1_000)
                }.onFailure { if (it is CancellationException) throw it }.getOrDefault(false)
                if (ok) return@withTimeoutOrNull mtu
            }
            null
        }
    }
}

/**
 * Default real-socket implementation of [AntiFilterProbeBackend].
 * Uses pseudo-random 64 KiB payload chunks (no all-zero compression artifacts),
 * binds/closes every socket reliably, and supports SOCKS5 verification when connected.
 */
class DefaultAntiFilterProbeBackend : AntiFilterProbeBackend {

    private val openSockets = ConcurrentHashMap.newKeySet<Closeable>()

    private val uploadChunk64k: ByteArray by lazy {
        val rng = Random(0xA374E2L)
        ByteArray(64 * 1024).also { rng.nextBytes(it) }
    }

    private val permissiveTrustManager = arrayOf<javax.net.ssl.TrustManager>(
        object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    )

    override suspend fun probeGateway(
        host: String,
        port: Int,
        sni: String,
        timeoutMs: Int
    ): GatewayProbeEntry? = withContext(Dispatchers.IO) {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        val t0 = System.nanoTime()
        try {
            raw = Socket().also { openSockets.add(it) }
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, permissiveTrustManager, null)
            }
            val wrapped = sslCtx.socketFactory.createSocket(raw, sni, port, true) as SSLSocket
            ssl = wrapped
            openSockets.add(wrapped)
            wrapped.soTimeout = timeoutMs
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                params.applicationProtocols = arrayOf("h2", "http/1.1")
            }
            wrapped.sslParameters = params
            wrapped.startHandshake()
            val rtt = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            GatewayProbeEntry(host = host, port = port, rttMs = rtt, probeSni = sni)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } finally {
            ssl?.let { openSockets.remove(it); runCatching { it.close() } }
            raw?.let { openSockets.remove(it); runCatching { it.close() } }
        }
    }

    override suspend fun probeSni(
        gatewayHost: String,
        gatewayPort: Int,
        sni: String,
        uploadBytes: Int,
        minUploadKbps: Double,
        timeoutMs: Int
    ): SniScanEntry = withContext(Dispatchers.IO) {
        val gateway = if (gatewayHost.contains(':')) "[$gatewayHost]:$gatewayPort" else "$gatewayHost:$gatewayPort"
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        val t0 = System.nanoTime()
        try {
            raw = Socket().also { openSockets.add(it) }
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(gatewayHost, gatewayPort), timeoutMs)
            val sslCtx = javax.net.ssl.SSLContext.getInstance("TLS").apply {
                init(null, permissiveTrustManager, null)
            }
            val wrapped = sslCtx.socketFactory.createSocket(raw, sni, gatewayPort, true) as SSLSocket
            ssl = wrapped
            openSockets.add(wrapped)
            wrapped.soTimeout = timeoutMs
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                params.applicationProtocols = arrayOf("http/1.1")
            }
            wrapped.sslParameters = params
            wrapped.startHandshake()
            val handshakeMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            // Phase A: Cloudflare /cdn-cgi/trace check
            val out = wrapped.outputStream
            val traceReq = "GET /cdn-cgi/trace HTTP/1.1\r\nHost: $sni\r\nUser-Agent: NovaAntiFilter\r\nConnection: keep-alive\r\n\r\n"
            out.write(traceReq.toByteArray(Charsets.US_ASCII))
            out.flush()
            val traceBody = readHttpBodyBounded(wrapped, 4096)
            val traceMap = MasquePresets.parseCloudflareTrace(traceBody)
            val isCf = MasquePresets.isCloudflareTrace(traceMap)
            val colo = traceMap["colo"]
            if (!isCf) {
                return@withContext SniScanEntry(
                    sni = sni,
                    gateway = gateway,
                    ok = false,
                    connected = true,
                    isCloudflare = false,
                    negotiatedProtocol = "http/1.1",
                    rttMs = handshakeMs,
                    rejectReason = SniRejectReason.NO_TRACE,
                    error = "missing /cdn-cgi/trace markers"
                )
            }

            // Phase B: Chunked 256 KB upload test (64 KB pseudo-random chunks)
            val targetBytes = uploadBytes.coerceAtLeast(64 * 1024)
            var confirmed = 0
            val uploadStart = System.nanoTime()
            var uploadError: String? = null
            while (confirmed < targetBytes) {
                currentCoroutineContext().ensureActive()
                val chunkLen = minOf(uploadChunk64k.size, targetBytes - confirmed)
                try {
                    val header = "POST / HTTP/1.1\r\nHost: $sni\r\nUser-Agent: NovaAntiFilter\r\n" +
                        "Content-Type: application/octet-stream\r\nContent-Length: $chunkLen\r\nConnection: keep-alive\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(uploadChunk64k, 0, chunkLen)
                    out.flush()
                    readHttpHeaderLine(wrapped)
                    confirmed += chunkLen
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    uploadError = t.message
                    break
                }
            }
            val elapsedSec = ((System.nanoTime() - uploadStart) / 1_000_000_000.0).coerceAtLeast(0.001)
            val kbps = if (confirmed > 0) (confirmed / 1024.0) / elapsedSec else 0.0
            val ok = confirmed > 0 && kbps >= minUploadKbps
            SniScanEntry(
                sni = sni,
                gateway = gateway,
                ok = ok,
                connected = true,
                isCloudflare = true,
                colo = colo,
                negotiatedProtocol = "http/1.1",
                rttMs = handshakeMs,
                uploadKbps = kbps,
                uploadedBytes = confirmed,
                rejectReason = when {
                    ok -> null
                    uploadError != null && confirmed == 0 -> SniRejectReason.TIMEOUT
                    else -> SniRejectReason.THROTTLED
                },
                error = uploadError
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: java.net.SocketTimeoutException) {
            SniScanEntry(sni = sni, gateway = gateway, ok = false, rejectReason = SniRejectReason.TIMEOUT, error = t.message)
        } catch (t: Throwable) {
            SniScanEntry(sni = sni, gateway = gateway, ok = false, rejectReason = SniRejectReason.TLS_FAIL, error = t.message)
        } finally {
            ssl?.let { openSockets.remove(it); runCatching { it.close() } }
            raw?.let { openSockets.remove(it); runCatching { it.close() } }
        }
    }

    override suspend fun probeReachability(
        target: MasquePresets.ReachabilityTarget,
        socksHost: String?,
        socksPort: Int?,
        timeoutMs: Int
    ): ReachabilityEntry = withContext(Dispatchers.IO) {
        val viaTunnel = socksPort != null && socksPort in 1..65535
        val t0 = System.nanoTime()
        var conn: HttpsURLConnection? = null
        try {
            val url = URL(target.url)
            val proxy = if (viaTunnel) {
                Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksHost ?: "127.0.0.1", socksPort!!))
            } else {
                Proxy.NO_PROXY
            }
            conn = (url.openConnection(proxy) as HttpsURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NovaAntiFilter")
            }
            val code = conn.responseCode
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            ReachabilityEntry(
                serviceId = target.id,
                host = target.host,
                reachable = code in 200..399 || code == 403 || code == 405,
                viaTunnel = viaTunnel,
                rttMs = ms,
                statusCode = code
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            val ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            ReachabilityEntry(
                serviceId = target.id,
                host = target.host,
                reachable = false,
                viaTunnel = viaTunnel,
                rttMs = ms,
                error = t.message
            )
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    override suspend fun probeInTunnelDns(
        socksHost: String,
        socksPort: Int,
        timeoutMs: Int
    ): Boolean = withContext(Dispatchers.IO) {
        var sock: Socket? = null
        try {
            val txId = 0x4A21
            val framed = NetworkProfiler.buildTcpDnsQueryFrame("example.com", txId)
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(socksHost, socksPort))
            sock = Socket(proxy).also { openSockets.add(it) }
            sock.soTimeout = timeoutMs
            sock.connect(InetSocketAddress("1.1.1.1", 53), timeoutMs)
            val out = sock.getOutputStream()
            out.write(framed)
            out.flush()
            val dis = java.io.DataInputStream(sock.getInputStream())
            val len = dis.readUnsignedShort()
            if (len !in 12..4096) return@withContext false
            val reply = ByteArray(len)
            dis.readFully(reply)
            NetworkProfiler.isValidDnsReply(reply, len, txId)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            sock?.let { openSockets.remove(it); runCatching { it.close() } }
        }
    }

    override suspend fun probeMtuStep(
        targetHost: String,
        mtu: Int,
        timeoutMs: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val payloadSize = (mtu - 28).coerceAtLeast(68)
        runCatching {
            val proc = ProcessBuilder(
                "ping", "-c", "1", "-W", (timeoutMs / 1000).coerceAtLeast(1).toString(),
                "-M", "do", "-s", payloadSize.toString(), targetHost
            ).redirectErrorStream(true).start()
            val finished = proc.waitFor(timeoutMs.toLong() + 300L, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                false
            } else {
                proc.exitValue() == 0
            }
        }.getOrDefault(false)
    }

    private fun readHttpBodyBounded(ssl: SSLSocket, maxBytes: Int): String {
        val input = ssl.inputStream
        val buf = ByteArray(maxBytes)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, total, maxBytes - total)
            if (n <= 0) break
            total += n
            val current = String(buf, 0, total, Charsets.UTF_8)
            if (current.contains("\r\n\r\n") && current.contains("colo=")) {
                return current.substringAfter("\r\n\r\n")
            }
            if (current.contains("\r\n\r\n") && total > 1024) {
                return current.substringAfter("\r\n\r\n")
            }
        }
        val text = String(buf, 0, total, Charsets.UTF_8)
        return if (text.contains("\r\n\r\n")) text.substringAfter("\r\n\r\n") else text
    }

    private fun readHttpHeaderLine(ssl: SSLSocket) {
        val reader = BufferedReader(InputStreamReader(ssl.inputStream, Charsets.US_ASCII))
        // Consume status line and headers up to blank line to verify wire-level response ack
        var lines = 0
        while (lines < 32) {
            val line = reader.readLine() ?: break
            lines++
            if (line.isEmpty()) break
        }
    }
}
