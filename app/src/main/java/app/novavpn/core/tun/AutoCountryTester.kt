package app.novavpn.core.tun

import android.content.Context
import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class CountryTestResult(
    val code: String,
    val nameEn: String,
    val nameFa: String,
    val success: Boolean,
    val timeToReadyMs: Long = 0L,
    val rttMs: Long = 9999L,
    val throughputMbps: Float = 0f,
    val score: Float = 0f,
    val errorMessage: String? = null
)

data class NetworkCountryCacheKey(
    val networkKey: String,
    val profileId: String
)

data class CachedCountryWinner(
    val winnerCode: String,
    val measuredAtMs: Long,
    val results: List<CountryTestResult>
)

class AutoCountryTester(
    private val context: Context,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val cache = ConcurrentHashMap<NetworkCountryCacheKey, CachedCountryWinner>()

    private val _isTesting = MutableStateFlow(false)
    val isTesting: StateFlow<Boolean> = _isTesting

    private val _progressResults = MutableStateFlow<List<CountryTestResult>>(emptyList())
    val progressResults: StateFlow<List<CountryTestResult>> = _progressResults

    private val _completedCount = MutableStateFlow(0)
    val completedCount: StateFlow<Int> = _completedCount

    val totalCount: Int = PsiphonRegions.ALL.map { it.code }.filter { it != "AUTO" }.size

    fun getCachedWinner(networkKey: String, profileId: String): CachedCountryWinner? {
        val key = NetworkCountryCacheKey(networkKey, profileId)
        val cached = cache[key] ?: return null
        val ageMs = nowMs() - cached.measuredAtMs
        if (ageMs > 6 * 3600_000L) {
            cache.remove(key)
            return null
        }
        return cached
    }

    fun invalidateCache(networkKey: String, profileId: String) {
        cache.remove(NetworkCountryCacheKey(networkKey, profileId))
    }

    suspend fun testCountries(
        scope: CoroutineScope,
        profile: VpnProfile,
        networkKey: String,
        onProgress: (completed: Int, total: Int, currentResults: List<CountryTestResult>) -> Unit
    ): String? = withContext(Dispatchers.IO) {
        val candidateCodes = PsiphonRegions.ALL.map { it.code }.filter { it != "AUTO" }
        if (candidateCodes.isEmpty()) return@withContext null

        _isTesting.value = true
        _completedCount.value = 0
        _progressResults.value = emptyList()

        val resultsMap = ConcurrentHashMap<String, CountryTestResult>()
        val completedCountAtomic = AtomicInteger(0)
        val total = candidateCodes.size

        try {
            // Run at most 2 countries in parallel
            val chunks = candidateCodes.chunked(2)
            for (chunk in chunks) {
                val deferreds = chunk.map { code ->
                    async(Dispatchers.IO) {
                        val regionObj = PsiphonRegions.ALL.firstOrNull { it.code == code }
                        val nameEn = regionObj?.nameEn ?: code
                        val nameFa = regionObj?.nameFa ?: code

                        val res = runCatching {
                            measureSingleCountry(scope, profile, code, nameEn, nameFa)
                        }.getOrElse { err ->
                            CountryTestResult(
                                code = code,
                                nameEn = nameEn,
                                nameFa = nameFa,
                                success = false,
                                errorMessage = err.message ?: "test failed"
                            )
                        }
                        resultsMap[code] = res
                        val done = completedCountAtomic.incrementAndGet()
                        _completedCount.value = done
                        _progressResults.value = resultsMap.values.toList()
                        onProgress(done, total, resultsMap.values.toList())
                        res
                    }
                }
                deferreds.awaitAll()
            }
        } finally {
            _isTesting.value = false
        }

        val allResults = resultsMap.values.toList()
        val successful = allResults.filter { it.success }
        if (successful.isEmpty()) {
            LogRepository.w("CountryTest", "All candidate countries failed speed test")
            return@withContext null
        }

        val winner = successful.maxWithOrNull(
            compareBy<CountryTestResult> { it.score }
                .thenByDescending { it.throughputMbps }
                .thenBy { it.rttMs }
                .thenBy { it.timeToReadyMs }
        )

        if (winner != null) {
            cache[NetworkCountryCacheKey(networkKey, profile.id)] = CachedCountryWinner(
                winnerCode = winner.code,
                measuredAtMs = nowMs(),
                results = allResults
            )
            LogRepository.i("CountryTest", "CountryTest: winner=${winner.code} (score=${winner.score}, down=${winner.throughputMbps}Mbps, rtt=${winner.rttMs}ms)")
            winner.code
        } else {
            null
        }
    }

    private suspend fun measureSingleCountry(
        scope: CoroutineScope,
        profile: VpnProfile,
        code: String,
        nameEn: String,
        nameFa: String
    ): CountryTestResult = withContext(Dispatchers.IO) {
        val startElapsed = nowMs()
        val coreDir = File(context.filesDir, "autotest_$code").apply { mkdirs() }
        val coreManager = CoreProcessManager(
            context = context,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            onFatalTunnelError = { _ -> },
            onFastWatchdogSignal = { _ -> }
        )

        val testProfile = profile.copy(psiphonRegion = code)
        val socksPort = 25000 + (code.hashCode() and 0x7FFF) % 15000

        try {
            val planResult = AetherCommandBuilder.build(
                nativeDir = coreManager.nativeDir(),
                workDir = coreManager.workDir(),
                profile = testProfile,
                settings = AppSettings(),
                resolvedRoute = testProfile.routeChain,
                useFreshScan = false,
                sessionAuth = null,
                nonVpnDnsServers = coreManager.nonVpnDnsServers(),
                psiphonSlot = coreManager.psiphonSlot,
                extraCompiledDirectRules = emptyList(),
                extraCompiledBlockRules = emptyList(),
                forceQuickReconnect = false,
                endpointOverride = null,
                scanLevelOverride = null,
                readinessTimeoutOverrideMs = null,
                validateSecsOverride = 15
            )

            if (planResult.isFailure) {
                coreManager.stopAll()
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = planResult.exceptionOrNull()?.message ?: "Plan build failed"
                )
            }

            val plan = planResult.getOrThrow()
            val startRes = withTimeoutOrNull(12_000L) {
                coreManager.startPlan(
                    plan = plan,
                    bindHost = "127.0.0.1",
                    cleanupOrphans = true,
                    debugConnections = false
                )
            }

            if (startRes == null || startRes !is CoreStartResult.Ready) {
                coreManager.stopAll()
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = "Timeout or start failed"
                )
            }

            val readyMs = (nowMs() - startElapsed).coerceAtLeast(1L)
            val auth = plan.sessionAuth
            val actualSocks = startRes.socksPort

            // Measure RTT & throughput via speed.cloudflare.com/__down?bytes=524288
            val client = SharedHttpClient.base.newBuilder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", actualSocks)))
                .connectTimeout(5_000L, TimeUnit.MILLISECONDS)
                .readTimeout(8_000L, TimeUnit.MILLISECONDS)
                .build()

            val rttStart = nowMs()
            val rttMs = runCatching {
                val pingReq = Request.Builder().url("https://speed.cloudflare.com/meta").get().build()
                client.newCall(pingReq).execute().use { resp ->
                    if (resp.isSuccessful) (nowMs() - rttStart).coerceAtLeast(1L) else 9999L
                }
            }.getOrDefault(9999L)

            val dlStart = nowMs()
            val bytesDownloaded = runCatching {
                val dlReq = Request.Builder()
                    .url("https://speed.cloudflare.com/__down?bytes=524288")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .get()
                    .build()
                client.newCall(dlReq).execute().use { resp ->
                    if (resp.isSuccessful) {
                        resp.body?.bytes()?.size?.toLong() ?: 0L
                    } else {
                        0L
                    }
                }
            }.getOrDefault(0L)

            val dlDurationMs = (nowMs() - dlStart).coerceAtLeast(1L)
            val throughputMbps = if (bytesDownloaded > 0L) {
                (bytesDownloaded * 8f) / (dlDurationMs.toFloat() / 1000f) / 1_000_000f
            } else {
                0.1f
            }

            // Score = throughput primarily, break ties with lower RTT, then lower time-to-ready
            val score = throughputMbps * 1000f - (rttMs * 0.5f) - (readyMs * 0.1f)

            coreManager.stopAll()

            LogRepository.i("CountryTest", "CountryTest: $code ready=${readyMs}ms rtt=${rttMs}ms down=${String.format(java.util.Locale.US, "%.1f", throughputMbps)}Mbps score=$score")
            CountryTestResult(
                code = code,
                nameEn = nameEn,
                nameFa = nameFa,
                success = true,
                timeToReadyMs = readyMs,
                rttMs = rttMs,
                throughputMbps = throughputMbps,
                score = score
            )
        } catch (t: Throwable) {
            runCatching { coreManager.stopAll() }
            CountryTestResult(
                code = code,
                nameEn = nameEn,
                nameFa = nameFa,
                success = false,
                errorMessage = t.message ?: "error"
            )
        } finally {
            runCatching { coreDir.deleteRecursively() }
        }
    }
}
