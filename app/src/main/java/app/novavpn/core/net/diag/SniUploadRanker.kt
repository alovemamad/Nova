// Adapted from mirarr-app/network-checker (GPL-3.0), lib/core/services/masque_sni_scanner.dart
package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.MasquePresets
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.util.Locale
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result of a single measured SNI upload + Cloudflare trace probe.
 */
data class SniRankResult(
    val sni: String,
    val ok: Boolean,
    val isCloudflare: Boolean,
    val uploadKbps: Double,
    val rttMs: Long,
    val error: String? = null
)

/**
 * Cached ordering-only SNI rank entry (source = probe, TTL <= 24h).
 * Never creates a persistent mark or blocks any SNI permanently.
 */
data class SniRankRecord(
    val networkKey: String,
    val orderedSnis: List<String>,
    val results: List<SniRankResult>,
    val recordedAtMs: Long,
    val ttlMs: Long = SniUploadRanker.RANK_TTL_MS,
    val source: DiagnosticsPlaybook.EvidenceSource = DiagnosticsPlaybook.EvidenceSource.PROBE
) {
    fun isExpired(nowMs: Long): Boolean = nowMs - recordedAtMs >= ttlMs
}

interface SniUploadProbeClient {
    suspend fun testSni(
        gatewayHost: String,
        gatewayPort: Int,
        sni: String,
        uploadBytes: Int,
        minUploadKbps: Double,
        requireCloudflareTrace: Boolean,
        timeoutMs: Long
    ): SniRankResult
}

/**
 * E1: Evidence-based SNI ranker using real Cloudflare trace check + 1 MB upload measurement
 * via existing OkHttp with custom [Dns] pinned to the gateway IP.
 *
 * Triggered only when:
 * (a) SNI_THROTTLED or dead data-plane after connect, OR
 * (b) 2 consecutive failures with 2 distinct SNIs.
 *
 * Ordering-only (source=probe, TTL=24h). Never creates a persistent mark; real tunnel always wins.
 */
object SniUploadRanker {
    const val LOG_TAG = "SniRanker"
    const val MAX_CANDIDATES = 4
    const val MAX_CONCURRENCY = 2
    const val TOTAL_TIMEOUT_MS = 20_000L
    const val PER_SNI_TIMEOUT_MS = 8_000L
    const val UPLOAD_BYTES = 1024 * 1024 // 1 MB
    const val MIN_UPLOAD_KBPS = 50.0
    const val RANK_TTL_MS = 24L * 60L * 60L * 1_000L // 24h

    private val cachedRanks = ConcurrentHashMap<String, SniRankRecord>()

    private val defaultClient: SniUploadProbeClient by lazy { OkHttpSniUploadProbeClient() }

    /**
     * Trigger guard per E1: run only on explicit SNI throttle / dead data-plane or
     * >= 2 consecutive failures on >= 2 distinct SNIs.
     */
    fun shouldTrigger(
        sniThrottledOrDeadDataplane: Boolean,
        recentFailedSnis: List<String>
    ): Boolean {
        if (sniThrottledOrDeadDataplane) return true
        val distinctFailed = recentFailedSnis
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
        return recentFailedSnis.size >= 2 && distinctFailed.size >= 2
    }

    /**
     * Measures up to [MAX_CANDIDATES] SNIs (<= [MAX_CONCURRENCY] parallel, <= [TOTAL_TIMEOUT_MS])
     * and stores the resulting ordering-only rank in memory (TTL = 24h, source = probe).
     */
    suspend fun measureAndStore(
        networkKey: String,
        gatewayHost: String,
        gatewayPort: Int,
        candidates: List<String>,
        nowMs: Long = System.currentTimeMillis(),
        client: SniUploadProbeClient = defaultClient,
        uploadBytes: Int = UPLOAD_BYTES,
        minUploadKbps: Double = MIN_UPLOAD_KBPS,
        totalTimeoutMs: Long = TOTAL_TIMEOUT_MS
    ): SniRankRecord? {
        val normKey = networkKey.trim().lowercase(Locale.US)
        val cleanSnis = candidates
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_CANDIDATES)
        if (normKey.isEmpty() || gatewayHost.isBlank() || cleanSnis.isEmpty()) return null

        val semaphore = Semaphore(MAX_CONCURRENCY)
        val results = withTimeoutOrNull(totalTimeoutMs.coerceAtMost(TOTAL_TIMEOUT_MS)) {
            coroutineScope {
                cleanSnis.map { sni ->
                    async {
                        semaphore.withPermit {
                            currentCoroutineContext().ensureActive()
                            try {
                                client.testSni(
                                    gatewayHost = gatewayHost,
                                    gatewayPort = gatewayPort,
                                    sni = sni,
                                    uploadBytes = uploadBytes,
                                    minUploadKbps = minUploadKbps,
                                    requireCloudflareTrace = true,
                                    timeoutMs = PER_SNI_TIMEOUT_MS
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                SniRankResult(
                                    sni = sni,
                                    ok = false,
                                    isCloudflare = false,
                                    uploadKbps = 0.0,
                                    rttMs = Long.MAX_VALUE,
                                    error = t.message
                                )
                            }
                        }
                    }
                }.awaitAll()
            }
        } ?: return null

        val ranked = rankResults(results)
        if (!hasValidMeasurements(ranked)) {
            LogRepository.i(LOG_TAG, "SNI rank skipped reason=no_measurements")
            return null
        }
        val ordered = ranked.map { it.sni }
        val record = SniRankRecord(
            networkKey = normKey,
            orderedSnis = ordered,
            results = ranked,
            recordedAtMs = nowMs,
            ttlMs = RANK_TTL_MS,
            source = DiagnosticsPlaybook.EvidenceSource.PROBE
        )
        cachedRanks[normKey] = record
        LogRepository.i(
            LOG_TAG,
            "SNI rank updated key=$normKey source=probe ttl=24h order=${ordered.joinToString(",")} " +
                "kbps=${ranked.joinToString(",") { "%.0f".format(Locale.US, it.uploadKbps) }} persisted=order_only"
        )
        return record
    }

    fun hasValidMeasurements(results: List<SniRankResult>): Boolean =
        results.any { it.uploadKbps > 0.0 }

    /**
     * Pure deterministic ranking: passing Cloudflare + minUploadKbps first,
     * then highest measured upload KB/s, then lowest RTT.
     * Never drops any SNI from the returned list.
     */
    fun rankResults(results: List<SniRankResult>): List<SniRankResult> =
        results.sortedWith(
            compareByDescending<SniRankResult> { it.ok && it.isCloudflare }
                .thenByDescending { it.isCloudflare }
                .thenByDescending { it.uploadKbps }
                .thenBy { it.rttMs }
        )

    /**
     * Reorders [candidates] using the cached 24h probe ranking if still fresh.
     * Never removes candidates and never filters any SNI out.
     */
    fun applyRankOrder(
        networkKey: String,
        candidates: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): List<String> {
        val normKey = networkKey.trim().lowercase(Locale.US)
        val record = cachedRanks[normKey] ?: return candidates
        if (record.isExpired(nowMs)) {
            cachedRanks.remove(normKey)
            return candidates
        }
        val rankIndex = record.orderedSnis
            .mapIndexed { idx, sni -> sni.lowercase(Locale.US) to idx }
            .toMap()
        return candidates.sortedBy { sni ->
            rankIndex[sni.trim().lowercase(Locale.US)] ?: (Int.MAX_VALUE / 2)
        }
    }

    fun getRecord(networkKey: String, nowMs: Long = System.currentTimeMillis()): SniRankRecord? {
        val normKey = networkKey.trim().lowercase(Locale.US)
        val record = cachedRanks[normKey] ?: return null
        if (record.isExpired(nowMs)) {
            cachedRanks.remove(normKey)
            return null
        }
        return record
    }

    fun clearForKey(networkKey: String) {
        if (networkKey.isNotBlank()) {
            cachedRanks.remove(networkKey.trim().lowercase(Locale.US))
        }
    }

    internal fun clearAllForTests() {
        cachedRanks.clear()
    }
}

/**
 * Default OkHttp implementation pinning DNS to [gatewayHost] so TLS SNI matches [sni]
 * while traffic routes directly to the target gateway IP.
 */
class OkHttpSniUploadProbeClient : SniUploadProbeClient {
    private val payload1Mb: ByteArray by lazy {
        val rng = Random(0x511A27L)
        ByteArray(SniUploadRanker.UPLOAD_BYTES).also { rng.nextBytes(it) }
    }

    override suspend fun testSni(
        gatewayHost: String,
        gatewayPort: Int,
        sni: String,
        uploadBytes: Int,
        minUploadKbps: Double,
        requireCloudflareTrace: Boolean,
        timeoutMs: Long
    ): SniRankResult = withContext(Dispatchers.IO) {
        val pinnedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByName(gatewayHost))
        }
        val perCallMs = timeoutMs.coerceIn(1_500L, SniUploadRanker.PER_SNI_TIMEOUT_MS)
        val client = OkHttpClient.Builder()
            .dns(pinnedDns)
            .connectTimeout(perCallMs, TimeUnit.MILLISECONDS)
            .readTimeout(perCallMs, TimeUnit.MILLISECONDS)
            .writeTimeout(perCallMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()

        val portPart = if (gatewayPort == 443) "" else ":$gatewayPort"
        val t0 = System.nanoTime()
        try {
            // Step 1: GET /cdn-cgi/trace (must contain Cloudflare markers when required)
            val traceReq = Request.Builder()
                .url("https://$sni$portPart/cdn-cgi/trace")
                .header("Host", sni)
                .header("User-Agent", "NovaSniRanker")
                .get()
                .build()
            val traceOk: Boolean
            val rttMs: Long
            client.newCall(traceReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                rttMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                val parsed = MasquePresets.parseCloudflareTrace(body)
                traceOk = MasquePresets.isCloudflareTrace(parsed)
            }
            if (requireCloudflareTrace && !traceOk) {
                return@withContext SniRankResult(
                    sni = sni,
                    ok = false,
                    isCloudflare = false,
                    uploadKbps = 0.0,
                    rttMs = rttMs,
                    error = "missing_cloudflare_trace"
                )
            }

            // Step 2: Upload 1 MB payload and measure KB/s
            currentCoroutineContext().ensureActive()
            val size = uploadBytes.coerceIn(64 * 1024, payload1Mb.size)
            val uploadBody = payload1Mb.toRequestBody(
                contentType = "application/octet-stream".toMediaType(),
                offset = 0,
                byteCount = size
            )
            val uploadReq = Request.Builder()
                .url("https://$sni$portPart/")
                .header("Host", sni)
                .header("User-Agent", "NovaSniRanker")
                .post(uploadBody)
                .build()
            val upStart = System.nanoTime()
            client.newCall(uploadReq).execute().use { _ ->
                val elapsedSec = ((System.nanoTime() - upStart) / 1_000_000_000.0).coerceAtLeast(0.001)
                val kbps = (size / 1024.0) / elapsedSec
                SniRankResult(
                    sni = sni,
                    ok = kbps >= minUploadKbps,
                    isCloudflare = traceOk,
                    uploadKbps = kbps,
                    rttMs = rttMs
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            SniRankResult(
                sni = sni,
                ok = false,
                isCloudflare = false,
                uploadKbps = 0.0,
                rttMs = Long.MAX_VALUE,
                error = t.message
            )
        } finally {
            client.connectionPool.evictAll()
        }
    }
}
