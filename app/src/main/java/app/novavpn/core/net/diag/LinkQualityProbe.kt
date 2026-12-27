// Adapted from mirarr-app/network-checker (GPL-3.0), packet-loss-analysis
package app.novavpn.core.net.diag

import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import kotlin.math.abs

/**
 * E2: Link quality measurement result (packet loss %, max consecutive loss, jitter).
 * Used strictly as a timeout multiplier (1.5x when unstable). Never creates a mark.
 */
data class LinkQualityResult(
    val totalSamples: Int,
    val failedSamples: Int,
    val lossPercent: Double,
    val maxConsecutiveLoss: Int,
    val jitterMs: Double,
    val medianRttMs: Long?
) {
    val isUnstable: Boolean
        get() = lossPercent > LinkQualityProbe.UNSTABLE_LOSS_PERCENT ||
            jitterMs >= LinkQualityProbe.UNSTABLE_JITTER_MS

    val timeoutMultiplier: Double
        get() = if (isUnstable) LinkQualityProbe.UNSTABLE_TIMEOUT_MULTIPLIER else 1.0

    val tag: String
        get() = if (isUnstable) LinkQualityProbe.LABEL_UNSTABLE else LinkQualityProbe.LABEL_STABLE
}

interface LinkSampleProber {
    suspend fun sampleRttMs(host: String, port: Int, timeoutMs: Int): Long?
}

/**
 * E2: Runs 10 short TCP/UDP RTT probes across 2 targets within <= 3 seconds.
 * Classifies `loss > 10%` or high jitter as `NETWORK_UNSTABLE` (timeout × 1.5, zero marks).
 */
object LinkQualityProbe {
    const val LOG_TAG = "LinkQuality"
    const val SAMPLES_PER_RUN = 10
    const val MAX_BUDGET_MS = 3_000L
    const val PER_SAMPLE_TIMEOUT_MS = 700
    const val UNSTABLE_LOSS_PERCENT = 10.0
    const val UNSTABLE_JITTER_MS = 150.0
    const val UNSTABLE_TIMEOUT_MULTIPLIER = 1.5
    const val LABEL_UNSTABLE = "NETWORK_UNSTABLE"
    const val LABEL_STABLE = "STABLE"

    val DEFAULT_TARGETS: List<Pair<String, Int>> = listOf(
        "1.1.1.1" to 443,
        "162.159.193.1" to 443
    )

    private val defaultProber: LinkSampleProber by lazy { TcpLinkSampleProber() }

    /**
     * Runs [sampleCount] short probes across up to 2 [targets], bounded to <= [MAX_BUDGET_MS].
     * Never writes to [NetworkKnowledgeStore] or creates any mark.
     */
    suspend fun measure(
        targets: List<Pair<String, Int>> = DEFAULT_TARGETS,
        sampleCount: Int = SAMPLES_PER_RUN,
        budgetMs: Long = MAX_BUDGET_MS,
        prober: LinkSampleProber = defaultProber
    ): LinkQualityResult {
        val activeTargets = targets.take(2).ifEmpty { DEFAULT_TARGETS }
        val total = sampleCount.coerceIn(2, SAMPLES_PER_RUN)
        val rawSamples: List<Long?> = withTimeoutOrNull(budgetMs.coerceAtMost(MAX_BUDGET_MS)) {
            coroutineScope {
                (0 until total).map { idx ->
                    val (host, port) = activeTargets[idx % activeTargets.size]
                    async {
                        currentCoroutineContext().ensureActive()
                        try {
                            prober.sampleRttMs(host, port, PER_SAMPLE_TIMEOUT_MS)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }.awaitAll()
            }
        } ?: List(total) { null }

        return summarize(rawSamples).also { res ->
            LogRepository.i(
                LOG_TAG,
                "LinkQuality samples=${res.totalSamples} loss=${"%.1f".format(Locale.US, res.lossPercent)}% " +
                    "maxConsec=${res.maxConsecutiveLoss} jitter=${"%.0f".format(Locale.US, res.jitterMs)}ms " +
                    "state=${res.tag} timeoutMult=${res.timeoutMultiplier} persisted=none"
            )
        }
    }

    /**
     * Pure analyzer computing loss%, max consecutive loss, RFC-style average RTT delta jitter,
     * and median RTT.
     */
    fun summarize(samples: List<Long?>): LinkQualityResult {
        if (samples.isEmpty()) {
            return LinkQualityResult(
                totalSamples = 0,
                failedSamples = 0,
                lossPercent = 0.0,
                maxConsecutiveLoss = 0,
                jitterMs = 0.0,
                medianRttMs = null
            )
        }
        var failed = 0
        var curConsec = 0
        var maxConsec = 0
        val okRtts = mutableListOf<Long>()
        for (s in samples) {
            if (s == null || s < 0L) {
                failed++
                curConsec++
                if (curConsec > maxConsec) maxConsec = curConsec
            } else {
                curConsec = 0
                okRtts += s
            }
        }
        val lossPct = (failed.toDouble() * 100.0) / samples.size.toDouble()
        val jitter = if (okRtts.size >= 2) {
            okRtts.zipWithNext { a, b -> abs(b - a).toDouble() }.average()
        } else {
            0.0
        }
        val median = if (okRtts.isNotEmpty()) {
            val sorted = okRtts.sorted()
            val mid = sorted.size / 2
            if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
        } else {
            null
        }
        return LinkQualityResult(
            totalSamples = samples.size,
            failedSamples = failed,
            lossPercent = lossPct,
            maxConsecutiveLoss = maxConsec,
            jitterMs = jitter,
            medianRttMs = median
        )
    }

    /** Convenience helper applying E2 timeout scaling (1.5x when unstable). */
    fun scaleTimeoutMs(baseTimeoutMs: Long, quality: LinkQualityResult?): Long {
        if (quality == null || !quality.isUnstable) return baseTimeoutMs
        return (baseTimeoutMs.toDouble() * UNSTABLE_TIMEOUT_MULTIPLIER).toLong().coerceAtLeast(baseTimeoutMs)
    }
}

private class TcpLinkSampleProber : LinkSampleProber {
    override suspend fun sampleRttMs(host: String, port: Int, timeoutMs: Int): Long? =
        withContext(Dispatchers.IO) {
            val t0 = System.nanoTime()
            var sock: Socket? = null
            try {
                sock = Socket()
                sock.tcpNoDelay = true
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { sock?.close() }
            }
        }
}
