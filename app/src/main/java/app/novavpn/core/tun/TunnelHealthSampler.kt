package app.novavpn.core.tun

import app.novavpn.core.net.SharedHttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

data class TunnelHealthSample(
    val coreRxBytesPerSec: Long,
    val isCoreProxyRx: Boolean,
    val source: String // "clash_connections", "clash_traffic", or "fallback_uid_low_credibility"
)

class TunnelHealthSampler(
    private val client: OkHttpClient = SharedHttpClient.base
) {
    fun sample(clashPort: Int?, clashSecret: String?, fallbackRx: Long): TunnelHealthSample {
        if (clashPort != null && clashPort in 1..65535 && !clashSecret.isNullOrBlank()) {
            val connSample = sampleConnections(clashPort, clashSecret)
            if (connSample != null) return connSample

            val trafficSample = sampleTraffic(clashPort, clashSecret)
            if (trafficSample != null) return trafficSample
        }
        return TunnelHealthSample(
            coreRxBytesPerSec = fallbackRx,
            isCoreProxyRx = false,
            source = "fallback_uid_low_credibility"
        )
    }

    private fun sampleConnections(port: Int, secret: String): TunnelHealthSample? {
        return runCatching {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/connections")
                .header("Authorization", "Bearer $secret")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body?.string() ?: return@runCatching null
                val obj = Json.parseToJsonElement(body).jsonObject
                val connections = obj["connections"]?.jsonArray ?: return@runCatching null
                var proxyRxSum = 0L
                for (c in connections) {
                    val cObj = c.jsonObject
                    val outbound = cObj["outbound"]?.jsonPrimitive?.content.orEmpty()
                    val chains = cObj["chains"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
                    val downloaded = cObj["download"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                    val isProxy = outbound.contains("proxy", ignoreCase = true) ||
                        chains.any { it.contains("proxy", ignoreCase = true) } ||
                        (!outbound.contains("direct", ignoreCase = true) && !chains.any { it.contains("direct", ignoreCase = true) })
                    if (isProxy) {
                        proxyRxSum += downloaded
                    }
                }
                TunnelHealthSample(
                    coreRxBytesPerSec = proxyRxSum.coerceAtLeast(0L),
                    isCoreProxyRx = true,
                    source = "clash_connections"
                )
            }
        }.getOrNull()
    }

    private fun sampleTraffic(port: Int, secret: String): TunnelHealthSample? {
        return runCatching {
            val req = Request.Builder()
                .url("http://127.0.0.1:$port/traffic")
                .header("Authorization", "Bearer $secret")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val source = resp.body?.source() ?: return@runCatching null
                val line = source.readUtf8Line() ?: return@runCatching null
                val parsed = SingBoxTrafficReader.parseTrafficLine(line) ?: return@runCatching null
                TunnelHealthSample(
                    coreRxBytesPerSec = parsed.second,
                    isCoreProxyRx = true,
                    source = "clash_traffic"
                )
            }
        }.getOrNull()
    }
}
