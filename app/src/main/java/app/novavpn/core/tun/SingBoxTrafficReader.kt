package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class SingBoxTrafficSnapshot(
    val upBps: Long,
    val downBps: Long,
    val totalUp: Long,
    val totalDown: Long
)

/**
 * Reads app-level TUN throughput from sing-box's loopback Clash API (`/traffic`),
 * streaming one JSON object (`{"up":<bytes>,"down":<bytes>}`) per second.
 *
 * Avoids counting intra-app `127.0.0.1` loopback hops between sing-box, Aether, and Psiphon
 * that inflate `TrafficStats.getUidRxBytes/TxBytes`.
 */
class SingBoxTrafficReader(
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val baseClient: OkHttpClient = SharedHttpClient.base
) {
    private val stateLock = Any()

    private var totalUpBytes: Long = 0L
    private var totalDownBytes: Long = 0L
    private var latestUpBps: Long = 0L
    private var latestDownBps: Long = 0L
    private var lastSampleAtMs: Long = 0L
    private var sampleCount: Long = 0L
    private var running: Boolean = false

    @Volatile
    private var streamJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    private val streamClient: OkHttpClient by lazy {
        baseClient.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .writeTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(0L, TimeUnit.MILLISECONDS)
            .build()
    }

    fun resetSession() {
        synchronized(stateLock) {
            totalUpBytes = 0L
            totalDownBytes = 0L
            latestUpBps = 0L
            latestDownBps = 0L
            lastSampleAtMs = 0L
            sampleCount = 0L
        }
    }

    fun start(
        scope: CoroutineScope,
        port: Int,
        secret: String,
        resetTotals: Boolean = false
    ) {
        stop()
        if (port !in 1..65535 || secret.isBlank()) return
        synchronized(stateLock) {
            if (resetTotals) {
                totalUpBytes = 0L
                totalDownBytes = 0L
                latestUpBps = 0L
                latestDownBps = 0L
                lastSampleAtMs = 0L
                sampleCount = 0L
            }
            running = true
        }
        val request = Request.Builder()
            .url("http://127.0.0.1:$port/traffic")
            .header("Authorization", "Bearer $secret")
            .get()
            .build()

        streamJob = scope.launch(Dispatchers.IO) {
            var retryDelayMs = INITIAL_RETRY_DELAY_MS
            while (isActive && isRunningInternal()) {
                val receivedAnyLine = runStreamOnce(request)
                if (!isActive || !isRunningInternal()) break
                if (receivedAnyLine) {
                    retryDelayMs = INITIAL_RETRY_DELAY_MS
                } else {
                    retryDelayMs = (retryDelayMs * 2L).coerceAtMost(MAX_RETRY_DELAY_MS)
                }
                val delayMs = if (receivedAnyLine) INITIAL_RETRY_DELAY_MS else retryDelayMs
                delay(delayMs)
            }
        }
    }

    private fun runStreamOnce(request: Request): Boolean {
        var gotValidSample = false
        val call = streamClient.newCall(request)
        activeCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    LogRepository.d("SingBoxTraffic", "Clash /traffic HTTP ${response.code}")
                    return false
                }
                val source = response.body?.source() ?: return false
                while (isRunningInternal()) {
                    val line = source.readUtf8Line() ?: break
                    val parsed = parseTrafficLine(line) ?: continue
                    val (up, down) = parsed
                    gotValidSample = true
                    val now = nowMs()
                    synchronized(stateLock) {
                        if (!running) return gotValidSample
                        if (sampleCount == 0L) {
                            LogRepository.i("SingBoxTraffic", "stream ok (first sample)")
                        }
                        latestUpBps = up
                        latestDownBps = down
                        totalUpBytes += up
                        totalDownBytes += down
                        lastSampleAtMs = now
                        sampleCount += 1L
                    }
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            if (isRunningInternal()) {
                LogRepository.d("SingBoxTraffic", "Clash /traffic stream closed: ${t::class.java.simpleName}")
            }
        } finally {
            if (activeCall === call) {
                activeCall = null
            }
            runCatching { call.cancel() }
        }
        return gotValidSample
    }

    fun stop() {
        synchronized(stateLock) {
            running = false
            latestUpBps = 0L
            latestDownBps = 0L
        }
        runCatching { activeCall?.cancel() }
        activeCall = null
        streamJob?.cancel()
        streamJob = null
    }

    fun isAvailable(): Boolean {
        val now = nowMs()
        return synchronized(stateLock) {
            running && lastSampleAtMs > 0L && (now - lastSampleAtMs) <= UNAVAILABLE_STALE_MS
        }
    }

    fun snapshotIfAvailable(): SingBoxTrafficSnapshot? {
        val now = nowMs()
        return synchronized(stateLock) {
            if (!running || lastSampleAtMs <= 0L || (now - lastSampleAtMs) > UNAVAILABLE_STALE_MS) {
                null
            } else {
                SingBoxTrafficSnapshot(
                    upBps = latestUpBps,
                    downBps = latestDownBps,
                    totalUp = totalUpBytes,
                    totalDown = totalDownBytes
                )
            }
        }
    }

    fun hasSamples(): Boolean = synchronized(stateLock) { sampleCount > 0L }

    fun sessionTotals(): Pair<Long, Long> = synchronized(stateLock) { totalDownBytes to totalUpBytes }

    private fun isRunningInternal(): Boolean = synchronized(stateLock) { running }

    companion object {
        const val INITIAL_RETRY_DELAY_MS = 2_000L
        const val MAX_RETRY_DELAY_MS = 16_000L
        const val UNAVAILABLE_STALE_MS = 3_000L
        private const val CONNECT_TIMEOUT_MS = 2_000L

        internal fun parseTrafficLine(line: String): Pair<Long, Long>? {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || !trimmed.startsWith("{")) return null
            return runCatching {
                val obj = Json.parseToJsonElement(trimmed).jsonObject
                val upEl = obj["up"]?.jsonPrimitive?.content ?: return null
                val downEl = obj["down"]?.jsonPrimitive?.content ?: return null
                val up = (upEl.toLongOrNull() ?: upEl.toDoubleOrNull()?.toLong() ?: return null).coerceAtLeast(0L)
                val down = (downEl.toLongOrNull() ?: downEl.toDoubleOrNull()?.toLong() ?: return null).coerceAtLeast(0L)
                up to down
            }.getOrNull()
        }
    }
}
