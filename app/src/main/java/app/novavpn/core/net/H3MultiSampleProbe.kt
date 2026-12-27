// Adapted from mirarr-app/network-checker (GPL-3.0), lib/core/services/protocol_accessibility_service.dart
// Adapted from mirarr-app/network-checker (GPL-3.0), masque_scout_scanner.dart
package app.novavpn.core.net

import android.net.Network
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

@Serializable
enum class H3ProbeState {
    OPEN,
    PARTIAL,
    CLOSED
}

@Serializable
enum class H3EndpointOutcome {
    H3_OK,
    H2_FALLBACK,
    TIMEOUT,
    ERROR
}

data class H3EndpointSample(
    val target: String,
    val sampleIndex: Int,
    val outcome: H3EndpointOutcome,
    val latencyMs: Long
)

data class H3MultiSampleReport(
    val okCount: Int,
    val totalCount: Int,
    val h2FallbackCount: Int,
    val timeoutCount: Int,
    val state: H3ProbeState,
    val perEndpoint: Map<String, H3EndpointOutcome>,
    val ratio: Double,
    val samples: List<H3EndpointSample>
) {
    fun formatLogLine(): String =
        "Probe h3 samples=$okCount/$totalCount state=${state.name} persisted=none"

    fun formatEvidence(): String =
        "h3_samples=$okCount/$totalCount h2_fallback=$h2FallbackCount timeout=$timeoutCount state=${state.name}"
}

/**
 * Multi-sample HTTP/3 & QUIC probe inspired by mirarr-app/network-checker (GPL-3.0):
 * - At least 4 distinct destinations x 2 samples in parallel (~4s timeout each).
 * - Distinguishes H2 fallback from hard timeout (testHttp3Domain concept).
 * - Sends real QUIC Initial packet per endpoint (testMasqueH3 / testMasqueH2 concept).
 * - 3-state output: OPEN (>=60%), PARTIAL (20%-60% or first <20% round), CLOSED (<20% in 2 consecutive rounds).
 * - Never persists a 6h mark; strictly returns in-memory evidence with short expiry (<=30m).
 */
object H3MultiSampleProbe {
    const val MIN_DESTINATIONS = 4
    const val SAMPLES_PER_DESTINATION = 2
    const val SAMPLE_TIMEOUT_MS = 4_000
    const val TOTAL_TIMEOUT_MS = 9_000L
    const val OPEN_THRESHOLD = 0.60
    const val CLOSED_THRESHOLD = 0.20
    const val PROBE_HYPOTHESIS_TTL_MS = 30L * 60L * 1000L // 30 minutes max

    data class TargetSpec(
        val host: String,
        val ip: String,
        val port: Int = 443
    )

    val DEFAULT_TARGETS: List<TargetSpec> = listOf(
        TargetSpec(host = "www.cloudflare.com", ip = "162.159.192.1", port = 443),
        TargetSpec(host = "one.one.one.one", ip = "1.1.1.1", port = 443),
        TargetSpec(host = "www.google.com", ip = "142.250.185.78", port = 443),
        TargetSpec(host = "speed.cloudflare.com", ip = "162.159.195.1", port = 443)
    )

    private val previousLowRoundByKey = ConcurrentHashMap<String, Long>()

    fun clearPreviousRound(operatorKey: String) {
        if (operatorKey.isNotBlank()) previousLowRoundByKey.remove(operatorKey)
    }

    internal fun clearAllPreviousRounds() {
        previousLowRoundByKey.clear()
    }

    /**
     * Pure classifier for unit tests and runtime evaluation.
     * CLOSED requires ratio < 20% in TWO consecutive rounds; a single < 20% round reports PARTIAL
     * so transient mobile network jitter never falsely locks H3.
     */
    fun classify(
        samples: List<H3EndpointSample>,
        previousRoundWasLow: Boolean
    ): H3MultiSampleReport {
        val total = samples.size
        val okCount = samples.count { it.outcome == H3EndpointOutcome.H3_OK }
        val h2FallbackCount = samples.count { it.outcome == H3EndpointOutcome.H2_FALLBACK }
        val timeoutCount = samples.count { it.outcome == H3EndpointOutcome.TIMEOUT }
        val ratio = if (total == 0) 0.0 else okCount.toDouble() / total.toDouble()
        val state = when {
            ratio >= OPEN_THRESHOLD -> H3ProbeState.OPEN
            ratio < CLOSED_THRESHOLD && previousRoundWasLow && total >= MIN_DESTINATIONS -> H3ProbeState.CLOSED
            else -> H3ProbeState.PARTIAL
        }
        val perEndpoint = samples.groupBy { it.target }.mapValues { (_, list) ->
            when {
                list.any { it.outcome == H3EndpointOutcome.H3_OK } -> H3EndpointOutcome.H3_OK
                list.any { it.outcome == H3EndpointOutcome.H2_FALLBACK } -> H3EndpointOutcome.H2_FALLBACK
                list.any { it.outcome == H3EndpointOutcome.TIMEOUT } -> H3EndpointOutcome.TIMEOUT
                else -> H3EndpointOutcome.ERROR
            }
        }
        return H3MultiSampleReport(
            okCount = okCount,
            totalCount = total,
            h2FallbackCount = h2FallbackCount,
            timeoutCount = timeoutCount,
            state = state,
            perEndpoint = perEndpoint,
            ratio = ratio,
            samples = samples
        )
    }

    fun classifyForKey(
        operatorKey: String,
        samples: List<H3EndpointSample>,
        nowMs: Long = System.currentTimeMillis()
    ): H3MultiSampleReport {
        val prevLowAt = if (operatorKey.isNotBlank()) previousLowRoundByKey[operatorKey] else null
        val prevWasLow = prevLowAt != null && (nowMs - prevLowAt) in 0L..PROBE_HYPOTHESIS_TTL_MS
        val report = classify(samples, prevWasLow)
        if (operatorKey.isNotBlank()) {
            if (report.ratio < CLOSED_THRESHOLD && report.totalCount >= MIN_DESTINATIONS) {
                previousLowRoundByKey[operatorKey] = nowMs
            } else {
                previousLowRoundByKey.remove(operatorKey)
            }
        }
        return report
    }

    // Adapted from mirarr-app/network-checker (GPL-3.0), lib/core/services/protocol_accessibility_service.dart
    // Distinguishes HTTP/3 success vs H2 fallback vs timeout per endpoint across >=4 destinations x 2 samples.
    suspend fun run(
        operatorKey: String,
        targets: List<TargetSpec> = DEFAULT_TARGETS,
        network: Network? = null,
        registry: MutableSet<Closeable> = mutableSetOf(),
        samplesPerDestination: Int = SAMPLES_PER_DESTINATION,
        timeoutMs: Int = SAMPLE_TIMEOUT_MS,
        nowMs: Long = System.currentTimeMillis()
    ): H3MultiSampleReport {
        val effectiveTargets = if (targets.size >= MIN_DESTINATIONS) targets else DEFAULT_TARGETS
        val effectiveSamples = samplesPerDestination.coerceAtLeast(SAMPLES_PER_DESTINATION)
        val collected = coroutineScope {
            val tasks = effectiveTargets.flatMap { target ->
                (0 until effectiveSamples).map { sampleIdx ->
                    async {
                        withTimeoutOrNull(timeoutMs.toLong() + 300L) {
                            probeEndpointOnce(target, sampleIdx, network, registry, timeoutMs)
                        } ?: H3EndpointSample(
                            target = "${target.host}:${target.port}",
                            sampleIndex = sampleIdx,
                            outcome = H3EndpointOutcome.TIMEOUT,
                            latencyMs = timeoutMs.toLong()
                        )
                    }
                }
            }
            withTimeoutOrNull(TOTAL_TIMEOUT_MS) {
                tasks.awaitAll()
            } ?: effectiveTargets.flatMap { target ->
                (0 until effectiveSamples).map { sampleIdx ->
                    H3EndpointSample(
                        target = "${target.host}:${target.port}",
                        sampleIndex = sampleIdx,
                        outcome = H3EndpointOutcome.TIMEOUT,
                        latencyMs = timeoutMs.toLong()
                    )
                }
            }
        }
        val report = classifyForKey(operatorKey, collected, nowMs)
        app.novavpn.core.net.diag.DiagnosticReportBuilder.recordProbeReport(report)
        LogRepository.i(NetworkProfiler.LOG_TAG, report.formatLogLine())
        return report
    }

    // Adapted from mirarr-app/network-checker (GPL-3.0), masque_scout_scanner.dart
    // Sends a real QUIC Initial packet to the endpoint; if UDP QUIC fails, tests TCP/TLS H2 fallback.
    private fun probeEndpointOnce(
        target: TargetSpec,
        sampleIndex: Int,
        network: Network?,
        registry: MutableSet<Closeable>,
        timeoutMs: Int
    ): H3EndpointSample {
        val label = "${target.host}:${target.port}"
        val t0 = System.nanoTime()
        val h3Ok = testMasqueH3(target.ip, target.port, network, registry, timeoutMs)
        val h3Ms = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        if (h3Ok) {
            return H3EndpointSample(label, sampleIndex, H3EndpointOutcome.H3_OK, h3Ms)
        }
        val h2FallbackOk = testMasqueH2(target.ip, target.host, target.port, network, registry, minOf(timeoutMs, 2_000))
        val totalMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
        val outcome = if (h2FallbackOk) H3EndpointOutcome.H2_FALLBACK else H3EndpointOutcome.TIMEOUT
        return H3EndpointSample(label, sampleIndex, outcome, totalMs)
    }

    private fun testMasqueH3(
        ip: String,
        port: Int,
        network: Network?,
        registry: MutableSet<Closeable>,
        timeoutMs: Int
    ): Boolean {
        val pkt = NetworkProfiler.buildQuicGreasePacket()
        var ds: DatagramSocket? = null
        return try {
            ds = DatagramSocket().also {
                it.soTimeout = timeoutMs
                network?.bindSocket(it)
                registry.add(it)
            }
            val addr = InetAddress.getByName(ip)
            ds.send(DatagramPacket(pkt, pkt.size, addr, port))
            val rxBuf = ByteArray(1500)
            val rxPacket = DatagramPacket(rxBuf, rxBuf.size)
            ds.receive(rxPacket)
            NetworkProfiler.isQuicVersionNegotiation(rxBuf, rxPacket.length)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            ds?.let {
                registry.remove(it)
                runCatching { it.close() }
            }
        }
    }

    private fun testMasqueH2(
        ip: String,
        sni: String,
        port: Int,
        network: Network?,
        registry: MutableSet<Closeable>,
        timeoutMs: Int
    ): Boolean {
        var raw: Socket? = null
        var ssl: SSLSocket? = null
        return try {
            raw = Socket().also {
                network?.bindSocket(it)
                registry.add(it)
                it.soTimeout = timeoutMs
            }
            raw.connect(InetSocketAddress(ip, port), timeoutMs)
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val wrapped = factory.createSocket(raw, sni, port, true) as SSLSocket
            ssl = wrapped
            registry.add(wrapped)
            wrapped.soTimeout = timeoutMs
            val params = wrapped.sslParameters
            params.serverNames = listOf(SNIHostName(sni))
            wrapped.sslParameters = params
            wrapped.startHandshake()
            true
        } catch (ce: CancellationException) {
            throw ce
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
}
