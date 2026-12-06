package app.novavpn.core.tun

import android.content.Context
import android.os.SystemClock
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.Locale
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

enum class CountryTestItemStatus {
    PENDING,
    TESTING,
    DONE,
    FAILED
}

data class CountryTestProgressItem(
    val code: String,
    val nameEn: String,
    val nameFa: String,
    val status: CountryTestItemStatus = CountryTestItemStatus.PENDING,
    val result: CountryTestResult? = null
)

data class AutoCountryTestUiState(
    val isTesting: Boolean = false,
    val completedCount: Int = 0,
    val totalCount: Int = 0,
    val etaSeconds: Int = 0,
    val items: List<CountryTestProgressItem> = emptyList()
)

sealed class AutoCountryTestOutcome {
    data class Winner(
        val result: CountryTestResult,
        val fromCache: Boolean
    ) : AutoCountryTestOutcome()

    data object Skipped : AutoCountryTestOutcome()
    data object Cancelled : AutoCountryTestOutcome()
    data object AllFailed : AutoCountryTestOutcome()
}

data class NetworkCountryCacheKey(
    val networkKey: String,
    val profileId: String
)

data class CachedCountryWinner(
    val winnerCode: String,
    val winnerResult: CountryTestResult,
    val measuredAtMs: Long,
    val results: List<CountryTestResult>
)

class AutoCountryTester(
    private val context: Context,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private val cache = ConcurrentHashMap<NetworkCountryCacheKey, CachedCountryWinner>()
    private val activeManagers = ConcurrentHashMap.newKeySet<CoreProcessManager>()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()

    @Volatile
    private var activeTestJob: Job? = null

    @Volatile
    private var skipRequested: Boolean = false

    @Volatile
    private var cancelRequested: Boolean = false

    private val _isTesting = MutableStateFlow(false)
    val isTesting: StateFlow<Boolean> = _isTesting.asStateFlow()

    private val _uiState = MutableStateFlow(AutoCountryTestUiState())
    val uiState: StateFlow<AutoCountryTestUiState> = _uiState.asStateFlow()

    private val _progressResults = MutableStateFlow<List<CountryTestResult>>(emptyList())
    val progressResults: StateFlow<List<CountryTestResult>> = _progressResults.asStateFlow()

    private val _completedCount = MutableStateFlow(0)
    val completedCount: StateFlow<Int> = _completedCount.asStateFlow()

    private val _lastCachedWinner = MutableStateFlow<CachedCountryWinner?>(null)
    val lastCachedWinner: StateFlow<CachedCountryWinner?> = _lastCachedWinner.asStateFlow()

    fun getCachedWinner(networkKey: String, profileId: String): CachedCountryWinner? {
        val key = NetworkCountryCacheKey(networkKey, profileId)
        val cached = cache[key] ?: return null
        val ageMs = nowMs() - cached.measuredAtMs
        if (ageMs > CACHE_TTL_MS) {
            cache.remove(key)
            if (_lastCachedWinner.value?.winnerCode == cached.winnerCode &&
                _lastCachedWinner.value?.measuredAtMs == cached.measuredAtMs
            ) {
                _lastCachedWinner.value = null
            }
            return null
        }
        _lastCachedWinner.value = cached
        return cached
    }

    internal fun putCacheForTesting(
        networkKey: String,
        profileId: String,
        winner: CountryTestResult,
        measuredAtMs: Long = nowMs(),
        results: List<CountryTestResult> = listOf(winner)
    ) {
        val entry = CachedCountryWinner(
            winnerCode = winner.code,
            winnerResult = winner,
            measuredAtMs = measuredAtMs,
            results = results
        )
        cache[NetworkCountryCacheKey(networkKey, profileId)] = entry
        _lastCachedWinner.value = entry
    }

    fun invalidateCache(networkKey: String, profileId: String) {
        cache.remove(NetworkCountryCacheKey(networkKey, profileId))
        _lastCachedWinner.value = null
    }

    fun invalidateAllCaches() {
        cache.clear()
        _lastCachedWinner.value = null
    }

    fun requestSkip() {
        skipRequested = true
        abortInFlightHelpers()
        activeTestJob?.cancel(CancellationException("Country test skipped by user"))
    }

    fun cancelTest() {
        cancelRequested = true
        abortInFlightHelpers()
        activeTestJob?.cancel(CancellationException("Country test cancelled"))
    }

    private fun abortInFlightHelpers() {
        activeCalls.toList().forEach { call ->
            runCatching { call.cancel() }
        }
        activeManagers.toList().forEach { mgr ->
            runCatching {
                mgr.markIntentionalStop()
                mgr.forceAbort()
            }
        }
    }

    suspend fun testCountries(
        profile: VpnProfile,
        networkKey: String,
        candidateCodes: List<String> = CANDIDATE_CODES,
        isExternalCancelled: () -> Boolean = { false },
        onProgress: (completed: Int, total: Int, currentResults: List<CountryTestResult>) -> Unit = { _, _, _ -> }
    ): AutoCountryTestOutcome = withContext(Dispatchers.IO) {
        val normalizedCodes = candidateCodes
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.isNotBlank() && it != "AUTO" }
            .distinct()
        if (normalizedCodes.isEmpty()) return@withContext AutoCountryTestOutcome.AllFailed

        skipRequested = false
        cancelRequested = false
        val startedAtMs = nowMs()
        val initialItems = normalizedCodes.map { code ->
            val info = PsiphonRegions.find(code)
            CountryTestProgressItem(
                code = code,
                nameEn = info.nameEn,
                nameFa = info.nameFa,
                status = CountryTestItemStatus.PENDING,
                result = null
            )
        }
        val itemsMap = ConcurrentHashMap<String, CountryTestProgressItem>().apply {
            initialItems.forEach { put(it.code, it) }
        }
        val resultsMap = ConcurrentHashMap<String, CountryTestResult>()
        val completedCountAtomic = AtomicInteger(0)
        val allocatedPorts = ConcurrentHashMap.newKeySet<Int>()
        val total = normalizedCodes.size

        fun publishState() {
            val done = completedCountAtomic.get()
            val orderedItems = normalizedCodes.mapNotNull { itemsMap[it] }
            val elapsedMs = (nowMs() - startedAtMs).coerceAtLeast(0L)
            val eta = estimateRemainingSeconds(
                completed = done,
                total = total,
                elapsedMs = elapsedMs
            )
            _completedCount.value = done
            val currentResList = orderedItems.mapNotNull { it.result }
            _progressResults.value = currentResList
            _uiState.value = AutoCountryTestUiState(
                isTesting = true,
                completedCount = done,
                totalCount = total,
                etaSeconds = eta,
                items = orderedItems
            )
        }

        _isTesting.value = true
        publishState()

        val parentContext = currentCoroutineContext()
        var cancelledOrAborted = false
        try {
            coroutineScope {
                activeTestJob = coroutineContext[Job]
                val chunks = normalizedCodes.chunked(2)
                for (chunk in chunks) {
                    ensureActive()
                    if (skipRequested || cancelRequested || isExternalCancelled()) {
                        cancelledOrAborted = true
                        break
                    }
                    val deferreds = chunk.map { code ->
                        async(Dispatchers.IO) {
                            ensureActive()
                            if (skipRequested || cancelRequested || isExternalCancelled()) {
                                return@async
                            }
                            val info = PsiphonRegions.find(code)
                            itemsMap[code] = CountryTestProgressItem(
                                code = code,
                                nameEn = info.nameEn,
                                nameFa = info.nameFa,
                                status = CountryTestItemStatus.TESTING,
                                result = null
                            )
                            publishState()

                            val res = try {
                                measureSingleCountry(
                                    scope = this,
                                    profile = profile,
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    allocatedPorts = allocatedPorts,
                                    shouldAbort = { skipRequested || cancelRequested || isExternalCancelled() }
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                CountryTestResult(
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    success = false,
                                    errorMessage = t.message ?: "test failed"
                                )
                            }

                            if (!skipRequested && !cancelRequested && !isExternalCancelled() && isActive) {
                                resultsMap[code] = res
                                itemsMap[code] = CountryTestProgressItem(
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    status = if (res.success) CountryTestItemStatus.DONE else CountryTestItemStatus.FAILED,
                                    result = res
                                )
                                val done = completedCountAtomic.incrementAndGet()
                                publishState()
                                onProgress(done, total, _progressResults.value)
                            }
                        }
                    }
                    deferreds.awaitAll()
                }
            }
        } catch (ce: CancellationException) {
            cancelledOrAborted = true
            if (parentContext.isActive && !cancelRequested && !skipRequested && !isExternalCancelled()) {
                throw ce
            }
        } finally {
            activeTestJob = null
            withContext(NonCancellable) {
                abortInFlightHelpers()
                activeManagers.toList().forEach { mgr ->
                    runCatching { mgr.stopAll(killOrphans = false) }
                    activeManagers.remove(mgr)
                }
                activeCalls.clear()
                cleanupTempDirs(normalizedCodes)
                _isTesting.value = false
                _uiState.value = AutoCountryTestUiState()
            }
        }

        if (cancelRequested || isExternalCancelled() || !parentContext.isActive) {
            LogRepository.i("CountryTest", "CountryTest cancelled; discarding partial results and cache")
            if (!parentContext.isActive) {
                throw CancellationException("Parent coroutine cancelled during country test")
            }
            return@withContext AutoCountryTestOutcome.Cancelled
        }

        if (skipRequested) {
            LogRepository.i("CountryTest", "CountryTest skipped by user; continuing with AUTO")
            return@withContext AutoCountryTestOutcome.Skipped
        }

        if (cancelledOrAborted) {
            return@withContext AutoCountryTestOutcome.Cancelled
        }

        val allResults = normalizedCodes.mapNotNull { resultsMap[it] }
        val winner = pickWinner(allResults)
        if (winner == null) {
            LogRepository.w("CountryTest", "All candidate countries failed speed test")
            return@withContext AutoCountryTestOutcome.AllFailed
        }

        val entry = CachedCountryWinner(
            winnerCode = winner.code,
            winnerResult = winner,
            measuredAtMs = nowMs(),
            results = allResults
        )
        cache[NetworkCountryCacheKey(networkKey, profile.id)] = entry
        _lastCachedWinner.value = entry
        LogRepository.i(
            "CountryTest",
            "CountryTest: winner=${winner.code} (score=${winner.score}, down=${String.format(Locale.US, "%.1f", winner.throughputMbps)}Mbps, rtt=${winner.rttMs}ms)"
        )
        AutoCountryTestOutcome.Winner(winner, fromCache = false)
    }

    private suspend fun measureSingleCountry(
        scope: CoroutineScope,
        profile: VpnProfile,
        code: String,
        nameEn: String,
        nameFa: String,
        allocatedPorts: MutableSet<Int>,
        shouldAbort: () -> Boolean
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
        activeManagers.add(coreManager)

        val testProfile = profile.copy(psiphonRegion = code)
        val socksPort = TunnelStartOrchestrator.allocateFreeLoopbackPort(
            bindHost = "127.0.0.1",
            exclude = allocatedPorts + setOf(24808, 24809),
            reserveInternalOffset20 = true
        )
        allocatedPorts.add(socksPort)
        allocatedPorts.add(socksPort + 20)

        try {
            if (shouldAbort()) throw CancellationException("Country test aborted")

            val planResult = AetherCommandBuilder.build(
                nativeDir = coreManager.nativeDir(),
                workDir = coreDir,
                profile = testProfile,
                settings = AppSettings(),
                resolvedRoute = testProfile.routeChain,
                useFreshScan = false,
                sessionAuth = null,
                nonVpnDnsServers = coreManager.nonVpnDnsServers(),
                psiphonSlot = (code.hashCode() and 0x7FFF) % 8,
                extraCompiledDirectRules = emptyList(),
                extraCompiledBlockRules = emptyList(),
                forceQuickReconnect = false,
                endpointOverride = null,
                scanLevelOverride = 1,
                readinessTimeoutOverrideMs = 15_000L,
                socksPortOverride = socksPort,
                workDirOverride = coreDir,
                validateSecsOverride = 12
            )

            if (planResult.isFailure) {
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = planResult.exceptionOrNull()?.message ?: "Plan build failed"
                )
            }

            val plan = planResult.getOrThrow()
            val startRes = withTimeoutOrNull(14_000L) {
                coreManager.startPlan(
                    plan = plan,
                    bindHost = "127.0.0.1",
                    cleanupOrphans = false,
                    debugConnections = false
                )
            }

            if (shouldAbort()) throw CancellationException("Country test aborted")

            if (startRes == null || startRes !is CoreStartResult.Ready) {
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = "Timeout or start failed"
                )
            }

            val readyMs = (nowMs() - startElapsed).coerceAtLeast(1L)
            val actualSocks = startRes.socksPort

            val client = SharedHttpClient.base.newBuilder()
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", actualSocks)))
                .connectTimeout(5_000L, TimeUnit.MILLISECONDS)
                .readTimeout(8_000L, TimeUnit.MILLISECONDS)
                .build()

            val rttStart = nowMs()
            val rttMs = executeCancellableRequest(client, Request.Builder().url("https://speed.cloudflare.com/meta").get().build()) { resp ->
                if (resp.isSuccessful) (nowMs() - rttStart).coerceAtLeast(1L) else 9999L
            } ?: 9999L

            if (shouldAbort()) throw CancellationException("Country test aborted")

            val dlStart = nowMs()
            val dlReq = Request.Builder()
                .url("https://speed.cloudflare.com/__down?bytes=524288")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .get()
                .build()
            val bytesDownloaded = executeCancellableRequest(client, dlReq) { resp ->
                if (resp.isSuccessful) {
                    resp.body?.bytes()?.size?.toLong() ?: 0L
                } else {
                    0L
                }
            } ?: 0L

            if (shouldAbort()) throw CancellationException("Country test aborted")

            val dlDurationMs = (nowMs() - dlStart).coerceAtLeast(1L)
            val throughputMbps = if (bytesDownloaded > 0L) {
                (bytesDownloaded * 8f) / (dlDurationMs.toFloat() / 1000f) / 1_000_000f
            } else {
                0f
            }

            if (bytesDownloaded <= 0L && rttMs >= 9999L) {
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    timeToReadyMs = readyMs,
                    errorMessage = "Connectivity check failed"
                )
            }

            val score = computeScore(throughputMbps, rttMs, readyMs)
            LogRepository.i(
                "CountryTest",
                "CountryTest: $code ready=${readyMs}ms rtt=${rttMs}ms down=${String.format(Locale.US, "%.1f", throughputMbps)}Mbps score=$score"
            )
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            CountryTestResult(
                code = code,
                nameEn = nameEn,
                nameFa = nameFa,
                success = false,
                errorMessage = t.message ?: "error"
            )
        } finally {
            withContext(NonCancellable) {
                allocatedPorts.remove(socksPort)
                allocatedPorts.remove(socksPort + 20)
                activeManagers.remove(coreManager)
                runCatching {
                    coreManager.markIntentionalStop()
                    coreManager.forceAbort()
                    coreManager.stopAll(killOrphans = false)
                }
                runCatching { coreDir.deleteRecursively() }
            }
        }
    }

    private suspend fun <T> executeCancellableRequest(
        client: OkHttpClient,
        request: Request,
        transform: (okhttp3.Response) -> T
    ): T? {
        val call = client.newCall(request)
        activeCalls.add(call)
        val job = currentCoroutineContext()[Job]
        val handle = job?.invokeOnCompletion { err ->
            if (err != null) {
                runCatching { call.cancel() }
            }
        }
        return try {
            runInterruptible(Dispatchers.IO) {
                call.execute().use(transform)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
            null
        } finally {
            handle?.dispose()
            activeCalls.remove(call)
        }
    }

    private fun cleanupTempDirs(codes: List<String>) {
        runCatching {
            codes.forEach { code ->
                File(context.filesDir, "autotest_$code").deleteRecursively()
            }
            context.filesDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("autotest_") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    companion object {
        const val CACHE_TTL_MS = 6L * 3600_000L
        val CANDIDATE_CODES: List<String> = listOf("DE", "NL", "GB", "FR", "CH", "SE", "FI", "US")

        fun computeScore(
            throughputMbps: Float,
            rttMs: Long,
            timeToReadyMs: Long
        ): Float = throughputMbps * 1000f - (rttMs * 0.5f) - (timeToReadyMs * 0.1f)

        fun pickWinner(results: List<CountryTestResult>): CountryTestResult? {
            return results
                .filter { it.success }
                .maxWithOrNull(
                    compareBy<CountryTestResult> { it.score }
                        .thenBy { it.throughputMbps }
                        .thenByDescending { it.rttMs }
                        .thenByDescending { it.timeToReadyMs }
                )
        }

        fun estimateRemainingSeconds(
            completed: Int,
            total: Int,
            elapsedMs: Long,
            defaultPerBatchMs: Long = 9_000L
        ): Int {
            val remaining = (total - completed).coerceAtLeast(0)
            if (remaining == 0 || total <= 0) return 0
            val avgPerItemMs = if (completed > 0 && elapsedMs > 0L) {
                (elapsedMs.toDouble() / completed.toDouble()).coerceIn(2_000.0, 20_000.0)
            } else {
                defaultPerBatchMs.toDouble() / 2.0
            }
            return ((remaining * avgPerItemMs) / 1000.0).toInt().coerceAtLeast(1)
        }
    }
}
