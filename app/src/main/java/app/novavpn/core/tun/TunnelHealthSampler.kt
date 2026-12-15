package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.NovaTrace
import app.novavpn.core.net.SharedHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownServiceException
import java.time.Instant
import java.util.concurrent.TimeUnit

data class TunnelHealthSample(
    val coreRxBytesPerSec: Long,
    val isCoreProxyRx: Boolean,
    val source: String // "singbox_traffic", "clash_connections", or "unavailable"
)

data class ClashFlowEntry(
    val id: String,
    val network: String,
    val uploadBytes: Long,
    val downloadBytes: Long,
    val startWallMs: Long?,
    val isProxy: Boolean
)

data class ClashConnectionsSnapshot(
    val downloadTotalBytes: Long,
    val uploadTotalBytes: Long,
    val flows: List<ClashFlowEntry>
)

class TunnelHealthSampler(
    baseClient: OkHttpClient = SharedHttpClient.base,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val loopbackClient: OkHttpClient = baseClient.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(1_500L, TimeUnit.MILLISECONDS)
        .readTimeout(1_500L, TimeUnit.MILLISECONDS)
        .writeTimeout(1_500L, TimeUnit.MILLISECONDS)
        .build()

    private val lock = Any()
    private val prevDownloadByConnId = LinkedHashMap<String, Long>()
    private var prevGlobalDownloadTotal: Long = -1L
    private var prevSampleAtMs: Long = 0L
    private var connCircuitBroken: Boolean = false
    private var connConsecutiveFailures: Int = 0
    private var lastPort: Int? = null
    private var lastSecret: String? = null

    fun reset() {
        synchronized(lock) {
            prevDownloadByConnId.clear()
            prevGlobalDownloadTotal = -1L
            prevSampleAtMs = 0L
            connCircuitBroken = false
            connConsecutiveFailures = 0
            lastPort = null
            lastSecret = null
        }
    }

    /**
     * Samples core-side RX throughput (bytes/sec). When direct `/traffic` stats are already
     * healthy (`preferDirectStatsAvailable && preferredDownBps != null`), skips polling `/connections`
     * to eliminate unnecessary 1Hz JSON/HTTP work.
     */
    fun sample(
        clashPort: Int?,
        clashSecret: String?,
        preferredDownBps: Long? = null,
        preferDirectStatsAvailable: Boolean = false
    ): TunnelHealthSample = NovaTrace.section("Nova:HealthSample") {
        if (preferDirectStatsAvailable && preferredDownBps != null) {
            return@section TunnelHealthSample(
                coreRxBytesPerSec = preferredDownBps.coerceAtLeast(0L),
                isCoreProxyRx = true,
                source = "singbox_traffic"
            )
        }
        if (clashPort != null && clashPort in 1..65535 && !clashSecret.isNullOrBlank()) {
            ensurePortState(clashPort, clashSecret)
            if (!synchronized(lock) { connCircuitBroken }) {
                val connSample = sampleConnections(clashPort, clashSecret)
                if (connSample != null) return@section connSample
            }
        }
        return@section TunnelHealthSample(
            coreRxBytesPerSec = (preferredDownBps ?: 0L).coerceAtLeast(0L),
            isCoreProxyRx = preferredDownBps != null && preferDirectStatsAvailable,
            source = if (preferredDownBps != null && preferDirectStatsAvailable) "singbox_traffic" else "unavailable"
        )
    }

    /**
     * Queries Clash `/connections` on-demand for dead-tunnel flow diagnostics (Signal B).
     * Never called on normal 1Hz telemetry ticks when `/traffic` is active.
     */
    fun sampleFlowSnapshot(clashPort: Int?, clashSecret: String?): ClashConnectionsSnapshot? {
        if (clashPort == null || clashPort !in 1..65535 || clashSecret.isNullOrBlank()) return null
        ensurePortState(clashPort, clashSecret)
        if (synchronized(lock) { connCircuitBroken }) return null
        return fetchConnectionsSnapshot(clashPort, clashSecret)
    }

    /**
     * Stage 0 recovery: closes all active Clash connections via `DELETE /connections`
     * without tearing down libbox or TUN.
     */
    fun closeAllConnections(clashPort: Int?, clashSecret: String?): Boolean {
        if (clashPort == null || clashPort !in 1..65535 || clashSecret.isNullOrBlank()) return false
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$clashPort/connections")
                .header("Authorization", "Bearer $clashSecret")
                .delete()
                .build()
            loopbackClient.newCall(req).execute().use { resp ->
                resp.isSuccessful || resp.code == 204
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun ensurePortState(clashPort: Int, clashSecret: String) {
        synchronized(lock) {
            if (lastPort != clashPort || lastSecret != clashSecret) {
                prevDownloadByConnId.clear()
                prevGlobalDownloadTotal = -1L
                prevSampleAtMs = 0L
                connCircuitBroken = false
                connConsecutiveFailures = 0
                lastPort = clashPort
                lastSecret = clashSecret
            }
        }
    }

    private fun fetchConnectionsSnapshot(port: Int, secret: String): ClashConnectionsSnapshot? {
        return try {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/connections")
                .header("Authorization", "Bearer $secret")
                .get()
                .build()
            loopbackClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    recordConnFailure(permanent = SingBoxTrafficReader.isPermanentHttpFailure(resp.code))
                    return null
                }
                val body = resp.body?.string() ?: return null
                synchronized(lock) { connConsecutiveFailures = 0 }
                parseConnectionsJson(body)
            }
        } catch (_: UnknownServiceException) {
            recordConnFailure(permanent = true)
            null
        } catch (_: ProtocolException) {
            recordConnFailure(permanent = true)
            null
        } catch (_: Throwable) {
            recordConnFailure(permanent = false)
            null
        }
    }

    private fun sampleConnections(port: Int, secret: String): TunnelHealthSample? {
        val snap = fetchConnectionsSnapshot(port, secret) ?: return null
        val now = nowMs()
        val rateBps = synchronized(lock) {
            val prevAt = prevSampleAtMs
            val elapsedMs = if (prevAt > 0L) (now - prevAt).coerceAtLeast(250L) else 0L
            var deltaBytes = 0L

            val nextMap = LinkedHashMap<String, Long>(snap.flows.size)
            for (flow in snap.flows) {
                if (!flow.isProxy) continue
                nextMap[flow.id] = flow.downloadBytes
                if (prevAt > 0L) {
                    val prevForId = prevDownloadByConnId[flow.id]
                    deltaBytes += if (prevForId != null) {
                        (flow.downloadBytes - prevForId).coerceAtLeast(0L)
                    } else {
                        flow.downloadBytes
                    }
                }
            }

            if (prevAt > 0L && deltaBytes == 0L && prevGlobalDownloadTotal >= 0L) {
                deltaBytes = (snap.downloadTotalBytes - prevGlobalDownloadTotal).coerceAtLeast(0L)
            }

            prevDownloadByConnId.clear()
            prevDownloadByConnId.putAll(nextMap)
            prevGlobalDownloadTotal = snap.downloadTotalBytes
            prevSampleAtMs = now

            if (prevAt <= 0L || elapsedMs <= 0L) {
                0L
            } else {
                ((deltaBytes * 1000L) / elapsedMs).coerceAtLeast(0L)
            }
        }

        return TunnelHealthSample(
            coreRxBytesPerSec = rateBps,
            isCoreProxyRx = true,
            source = "clash_connections"
        )
    }

    private fun recordConnFailure(permanent: Boolean) {
        synchronized(lock) {
            connConsecutiveFailures++
            if (permanent || connConsecutiveFailures >= 5) {
                connCircuitBroken = true
            }
        }
    }

    companion object {
        internal fun parseConnectionsJson(body: String): ClashConnectionsSnapshot? {
            return runCatching {
                val obj = Json.parseToJsonElement(body).jsonObject
                val globalDown = (obj["downloadTotal"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                val globalUp = (obj["uploadTotal"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                val connections = obj["connections"]?.jsonArray ?: return null

                val flows = ArrayList<ClashFlowEntry>(connections.size)
                for ((idx, c) in connections.withIndex()) {
                    val cObj = c.jsonObject
                    val outbound = cObj["outbound"]?.jsonPrimitive?.content.orEmpty()
                    val chains = cObj["chains"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                    val isProxy = outbound.contains("proxy", ignoreCase = true) ||
                        chains.any { it.contains("proxy", ignoreCase = true) } ||
                        (!outbound.contains("direct", ignoreCase = true) && !chains.any { it.contains("direct", ignoreCase = true) })
                    val downloaded = (cObj["download"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    val uploaded = (cObj["upload"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                    val metaObj = runCatching { cObj["metadata"]?.jsonObject }.getOrNull()
                    val network = metaObj?.get("network")?.jsonPrimitive?.content
                        ?: cObj["network"]?.jsonPrimitive?.content
                        ?: "tcp"
                    val startMs = cObj["start"]?.jsonPrimitive?.content?.let { parseStartTimestampMs(it) }
                    val id = cObj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "idx_$idx"
                    flows.add(
                        ClashFlowEntry(
                            id = id,
                            network = network.lowercase(),
                            uploadBytes = uploaded,
                            downloadBytes = downloaded,
                            startWallMs = startMs,
                            isProxy = isProxy
                        )
                    )
                }

                ClashConnectionsSnapshot(
                    downloadTotalBytes = globalDown,
                    uploadTotalBytes = globalUp,
                    flows = flows
                )
            }.getOrNull()
        }

        private fun parseStartTimestampMs(raw: String): Long? =
            runCatching { Instant.parse(raw.trim()).toEpochMilli() }.getOrNull()
    }
}
