package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.net.SharedHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit

data class TunnelHealthSample(
    val coreRxBytesPerSec: Long,
    val isCoreProxyRx: Boolean,
    val source: String // "singbox_traffic", "clash_connections", or "unavailable"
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
     * Samples core-side RX throughput (bytes/sec) using Clash `/connections` true delta computation
     * rather than cumulative totals or loopback-polluted UID stats.
     */
    fun sample(
        clashPort: Int?,
        clashSecret: String?,
        preferredDownBps: Long? = null,
        preferDirectStatsAvailable: Boolean = false
    ): TunnelHealthSample {
        if (preferDirectStatsAvailable && preferredDownBps != null) {
            return TunnelHealthSample(
                coreRxBytesPerSec = preferredDownBps.coerceAtLeast(0L),
                isCoreProxyRx = true,
                source = "singbox_traffic"
            )
        }
        if (clashPort != null && clashPort in 1..65535 && !clashSecret.isNullOrBlank()) {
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
            if (!synchronized(lock) { connCircuitBroken }) {
                val connSample = sampleConnections(clashPort, clashSecret)
                if (connSample != null) return connSample
            }
        }
        return TunnelHealthSample(
            coreRxBytesPerSec = (preferredDownBps ?: 0L).coerceAtLeast(0L),
            isCoreProxyRx = preferredDownBps != null && preferDirectStatsAvailable,
            source = if (preferredDownBps != null && preferDirectStatsAvailable) "singbox_traffic" else "unavailable"
        )
    }

    private fun sampleConnections(port: Int, secret: String): TunnelHealthSample? {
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
                val obj = Json.parseToJsonElement(body).jsonObject
                val globalDown = obj["downloadTotal"]?.jsonPrimitive?.content?.toLongOrNull()
                val connections = obj["connections"]?.jsonArray ?: return null

                val now = nowMs()
                val rateBps = synchronized(lock) {
                    val prevAt = prevSampleAtMs
                    val elapsedMs = if (prevAt > 0L) (now - prevAt).coerceAtLeast(250L) else 0L
                    var deltaBytes = 0L

                    val nextMap = LinkedHashMap<String, Long>(connections.size)
                    for ((idx, c) in connections.withIndex()) {
                        val cObj = c.jsonObject
                        val outbound = cObj["outbound"]?.jsonPrimitive?.content.orEmpty()
                        val chains = cObj["chains"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                        val downloaded = (cObj["download"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L).coerceAtLeast(0L)
                        val isProxy = outbound.contains("proxy", ignoreCase = true) ||
                            chains.any { it.contains("proxy", ignoreCase = true) } ||
                            (!outbound.contains("direct", ignoreCase = true) && !chains.any { it.contains("direct", ignoreCase = true) })
                        if (!isProxy) continue

                        val id = cObj["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "idx_$idx"
                        nextMap[id] = downloaded
                        if (prevAt > 0L) {
                            val prevForId = prevDownloadByConnId[id]
                            deltaBytes += if (prevForId != null) {
                                (downloaded - prevForId).coerceAtLeast(0L)
                            } else {
                                downloaded
                            }
                        }
                    }

                    if (prevAt > 0L && deltaBytes == 0L && globalDown != null && prevGlobalDownloadTotal >= 0L) {
                        deltaBytes = (globalDown - prevGlobalDownloadTotal).coerceAtLeast(0L)
                    }

                    prevDownloadByConnId.clear()
                    prevDownloadByConnId.putAll(nextMap)
                    if (globalDown != null) prevGlobalDownloadTotal = globalDown
                    prevSampleAtMs = now
                    connConsecutiveFailures = 0

                    if (prevAt <= 0L || elapsedMs <= 0L) {
                        0L
                    } else {
                        ((deltaBytes * 1000L) / elapsedMs).coerceAtLeast(0L)
                    }
                }

                TunnelHealthSample(
                    coreRxBytesPerSec = rateBps,
                    isCoreProxyRx = true,
                    source = "clash_connections"
                )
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

    private fun recordConnFailure(permanent: Boolean) {
        synchronized(lock) {
            connConsecutiveFailures++
            if (permanent || connConsecutiveFailures >= 5) {
                connCircuitBroken = true
            }
        }
    }
}
