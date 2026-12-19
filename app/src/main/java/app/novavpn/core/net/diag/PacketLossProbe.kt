// Adapted from mirarr-app/network-checker (GPL-3.0), packet-loss and jitter diagnostics concept
package app.novavpn.core.net.diag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.math.abs
import kotlin.math.ceil

data class PacketLossTarget(
    val host: String,
    val port: Int = 443,
    val label: String = host
)

data class PacketLossTargetResult(
    val target: PacketLossTarget,
    val sent: Int,
    val received: Int,
    val lossPercent: Double,
    val p50Ms: Long?,
    val p90Ms: Long?,
    val jitterMs: Double?
)

data class PacketLossSummary(
    val targets: List<PacketLossTargetResult>,
    val overallLossPercent: Double,
    val overallP50Ms: Long?,
    val overallP90Ms: Long?,
    val overallJitterMs: Double?
)

fun interface TcpEchoProbe {
    suspend fun probeOnce(host: String, port: Int, timeoutMs: Int): Long?
}

/**
 * X2.1 Multi-destination packet-loss, p50/p90 latency, and jitter probe
 * using Android-allowed TCP connect probes.
 */
object PacketLossProbe {

    val DEFAULT_TARGETS: List<PacketLossTarget> = listOf(
        PacketLossTarget("1.1.1.1", 443, "Cloudflare DNS"),
        PacketLossTarget("8.8.8.8", 443, "Google DNS"),
        PacketLossTarget("9.9.9.9", 443, "Quad9 DNS"),
        PacketLossTarget("www.cloudflare.com", 443, "Cloudflare Trace"),
        PacketLossTarget("github.com", 443, "GitHub")
    )

    val defaultProbe = TcpEchoProbe { host, port, timeoutMs ->
        withContext(Dispatchers.IO) {
            var socket: Socket? = null
            val t0 = System.nanoTime()
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.soTimeout = timeoutMs
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { socket?.close() }
            }
        }
    }

    suspend fun run(
        targets: List<PacketLossTarget> = DEFAULT_TARGETS,
        samplesPerTarget: Int = 4,
        timeoutMs: Int = 1_500,
        probe: TcpEchoProbe = defaultProbe
    ): PacketLossSummary = coroutineScope {
        val count = samplesPerTarget.coerceIn(1, 10)
        val perTarget = targets.map { target ->
            async {
                val rtts = mutableListOf<Long>()
                repeat(count) {
                    val ms = probe.probeOnce(target.host, target.port, timeoutMs)
                    if (ms != null) rtts.add(ms)
                }
                val lost = count - rtts.size
                val lossPct = (lost.toDouble() / count.toDouble()) * 100.0
                PacketLossTargetResult(
                    target = target,
                    sent = count,
                    received = rtts.size,
                    lossPercent = lossPct,
                    p50Ms = percentile(rtts, 50),
                    p90Ms = percentile(rtts, 90),
                    jitterMs = computeJitter(rtts)
                )
            }
        }.awaitAll()

        val totalSent = perTarget.sumOf { it.sent }.coerceAtLeast(1)
        val totalReceived = perTarget.sumOf { it.received }
        val allRtts = perTarget.mapNotNull { it.p50Ms }
        val overallP90 = perTarget.mapNotNull { it.p90Ms }.maxOrNull()
        val overallJitter = perTarget.mapNotNull { it.jitterMs }.takeIf { it.isNotEmpty() }?.average()

        PacketLossSummary(
            targets = perTarget,
            overallLossPercent = ((totalSent - totalReceived).toDouble() / totalSent.toDouble()) * 100.0,
            overallP50Ms = percentile(allRtts, 50),
            overallP90Ms = overallP90,
            overallJitterMs = overallJitter
        )
    }

    internal fun percentile(samples: List<Long>, p: Int): Long? {
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val idx = (ceil((p.coerceIn(1, 100) / 100.0) * sorted.size).toInt() - 1)
            .coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    internal fun computeJitter(samples: List<Long>): Double? {
        if (samples.size < 2) return null
        var diffSum = 0.0
        for (i in 1 until samples.size) {
            diffSum += abs(samples[i] - samples[i - 1]).toDouble()
        }
        return diffSum / (samples.size - 1)
    }
}
