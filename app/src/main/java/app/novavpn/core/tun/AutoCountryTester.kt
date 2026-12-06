package app.novavpn.core.tun

import android.content.Context
import android.os.SystemClock
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.PsiphonRegions
import app.novavpn.domain.model.VpnMode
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class CountryTestResult(
    val code: String,
    val nameEn: String,
    val nameFa: String,
    val success: Boolean,
    val timeToReadyMs: Long = 0L,
    val rttMs: Long = 0L,
    val throughputMbps: Float = 0f,
    val score: Float = 0f,
    val errorMessage: String? = null,
    val measuredRttMs: Long? = rttMs.takeIf { it in 1L..9998L },
    val run1Mbps: Float? = null,
    val run2Mbps: Float? = null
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

        val startedAtMs = nowMs()
        val orderedCodes = normalizedCodes.shuffled(Random(startedAtMs xor System.nanoTime()))

        skipRequested = false
        cancelRequested = false

        val appSettings = runCatching {
            withTimeoutOrNull(1_500L) {
                SettingsRepository(context).getSettings()
            }
        }.getOrNull() ?: AppSettings()

        val savedEndpoint = appSettings.lastKnownGoodEndpoint
            .trim()
            .takeIf { ep ->
                ep.isNotBlank() &&
                    appSettings.lastKnownGoodEndpointProtocol == profile.aetherProtocol &&
                    (appSettings.lastKnownGoodEndpointNetworkKey.isBlank() ||
                        appSettings.lastKnownGoodEndpointNetworkKey == networkKey)
            }

        LogRepository.i(
            "CountryTest",
            "CountryTest: starting ${orderedCodes.size} countries order=${orderedCodes.joinToString(",")} savedEndpoint=${savedEndpoint ?: "none"}"
        )

        val initialItems = orderedCodes.map { code ->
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
        val firstPassFailures = ConcurrentHashMap<String, CountryTestResult>()
        val completedCountAtomic = AtomicInteger(0)
        val allocatedPorts = ConcurrentHashMap.newKeySet<Int>()
        val startSemaphore = Semaphore(MAX_PARALLEL_STARTS)
        val measureMutex = Mutex()
        val total = orderedCodes.size

        fun shouldAbort(): Boolean = skipRequested || cancelRequested || isExternalCancelled()
        fun isHardLimitReached(): Boolean = (nowMs() - startedAtMs) >= HARD_OVERALL_LIMIT_MS

        fun publishState() {
            val done = completedCountAtomic.get()
            val orderedItems = orderedCodes.mapNotNull { itemsMap[it] }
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

                // Pass 1: up to 2 parallel core starts, serialized measurement via measureMutex
                val pass1Jobs = orderedCodes.map { code ->
                    async(Dispatchers.IO) {
                        startSemaphore.withPermit {
                            ensureActive()
                            if (shouldAbort()) return@withPermit
                            val info = PsiphonRegions.find(code)
                            if (isHardLimitReached()) {
                                val limitRes = CountryTestResult(
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    success = false,
                                    errorMessage = "overall_time_limit"
                                )
                                resultsMap[code] = limitRes
                                itemsMap[code] = CountryTestProgressItem(
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    status = CountryTestItemStatus.FAILED,
                                    result = limitRes
                                )
                                val done = completedCountAtomic.incrementAndGet()
                                publishState()
                                onProgress(done, total, _progressResults.value)
                                return@withPermit
                            }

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
                                    appSettings = appSettings,
                                    savedEndpoint = savedEndpoint,
                                    code = code,
                                    nameEn = info.nameEn,
                                    nameFa = info.nameFa,
                                    attemptTag = "p1",
                                    throughputRuns = 2,
                                    allocatedPorts = allocatedPorts,
                                    measureMutex = measureMutex,
                                    shouldAbort = { shouldAbort() },
                                    isHardLimitReached = { isHardLimitReached() }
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

                            if (!shouldAbort() && isActive) {
                                if (res.success) {
                                    resultsMap[code] = res
                                    itemsMap[code] = CountryTestProgressItem(
                                        code = code,
                                        nameEn = info.nameEn,
                                        nameFa = info.nameFa,
                                        status = CountryTestItemStatus.DONE,
                                        result = res
                                    )
                                    val done = completedCountAtomic.incrementAndGet()
                                    publishState()
                                    onProgress(done, total, _progressResults.value)
                                } else {
                                    LogRepository.w(
                                        "CountryTest",
                                        "CountryTest: $code FAILED reason=${res.errorMessage ?: "unknown"}"
                                    )
                                    firstPassFailures[code] = res
                                    // Count country as done only after its final result (retry pass or hard limit)
                                    itemsMap[code] = CountryTestProgressItem(
                                        code = code,
                                        nameEn = info.nameEn,
                                        nameFa = info.nameFa,
                                        status = CountryTestItemStatus.PENDING,
                                        result = null
                                    )
                                    publishState()
                                }
                            }
                        }
                    }
                }
                pass1Jobs.awaitAll()

                // Pass 2: retry each failed country ONCE sequentially at the end unless cancelled/skipped or hard limit reached
                if (!shouldAbort() && firstPassFailures.isNotEmpty()) {
                    val retryCodes = orderedCodes.filter { firstPassFailures.containsKey(it) }
                    for (code in retryCodes) {
                        ensureActive()
                        if (shouldAbort()) break
                        val firstFail = firstPassFailures[code] ?: continue
                        val info = PsiphonRegions.find(code)
                        if (isHardLimitReached()) {
                            resultsMap[code] = firstFail
                            itemsMap[code] = CountryTestProgressItem(
                                code = code,
                                nameEn = info.nameEn,
                                nameFa = info.nameFa,
                                status = CountryTestItemStatus.FAILED,
                                result = firstFail
                            )
                            val done = completedCountAtomic.incrementAndGet()
                            publishState()
                            onProgress(done, total, _progressResults.value)
                            continue
                        }

                        itemsMap[code] = CountryTestProgressItem(
                            code = code,
                            nameEn = info.nameEn,
                            nameFa = info.nameFa,
                            status = CountryTestItemStatus.TESTING,
                            result = null
                        )
                        publishState()

                        val retryRes = try {
                            measureSingleCountry(
                                scope = this,
                                profile = profile,
                                appSettings = appSettings,
                                savedEndpoint = savedEndpoint,
                                code = code,
                                nameEn = info.nameEn,
                                nameFa = info.nameFa,
                                attemptTag = "retry",
                                throughputRuns = 2,
                                allocatedPorts = allocatedPorts,
                                measureMutex = measureMutex,
                                shouldAbort = { shouldAbort() },
                                isHardLimitReached = { isHardLimitReached() }
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            CountryTestResult(
                                code = code,
                                nameEn = info.nameEn,
                                nameFa = info.nameFa,
                                success = false,
                                errorMessage = t.message ?: "retry failed"
                            )
                        }

                        if (!shouldAbort() && isActive) {
                            if (!retryRes.success) {
                                LogRepository.w(
                                    "CountryTest",
                                    "CountryTest: $code FAILED reason=${retryRes.errorMessage ?: "retry_failed"}"
                                )
                            }
                            resultsMap[code] = retryRes
                            itemsMap[code] = CountryTestProgressItem(
                                code = code,
                                nameEn = info.nameEn,
                                nameFa = info.nameFa,
                                status = if (retryRes.success) CountryTestItemStatus.DONE else CountryTestItemStatus.FAILED,
                                result = retryRes
                            )
                            val done = completedCountAtomic.incrementAndGet()
                            publishState()
                            onProgress(done, total, _progressResults.value)
                        }
                    }
                }

                // Pass 3: Finalists rematch if top two successful countries are within 20% score
                val topTwo = resultsMap.values
                    .filter { it.success }
                    .sortedWith(WINNER_COMPARATOR.reversed())
                    .take(2)
                val remainingBudgetMs = HARD_OVERALL_LIMIT_MS - (nowMs() - startedAtMs)
                if (!shouldAbort() &&
                    topTwo.size == 2 &&
                    shouldRematchTopTwo(topTwo[0], topTwo[1]) &&
                    remainingBudgetMs > MIN_REMATCH_BUDGET_MS
                ) {
                    val first = topTwo[0]
                    val second = topTwo[1]
                    LogRepository.i(
                        "CountryTest",
                        "CountryTest: rematch ${first.code} vs ${second.code} " +
                            "(score=${first.score.toInt()} vs ${second.score.toInt()})"
                    )
                    for (finalist in listOf(first, second)) {
                        ensureActive()
                        if (shouldAbort() || isHardLimitReached()) break
                        itemsMap[finalist.code] = CountryTestProgressItem(
                            code = finalist.code,
                            nameEn = finalist.nameEn,
                            nameFa = finalist.nameFa,
                            status = CountryTestItemStatus.TESTING,
                            result = finalist
                        )
                        publishState()

                        val rematchSample = try {
                            measureSingleCountry(
                                scope = this,
                                profile = profile,
                                appSettings = appSettings,
                                savedEndpoint = savedEndpoint,
                                code = finalist.code,
                                nameEn = finalist.nameEn,
                                nameFa = finalist.nameFa,
                                attemptTag = "rematch",
                                throughputRuns = 1,
                                allocatedPorts = allocatedPorts,
                                measureMutex = measureMutex,
                                shouldAbort = { shouldAbort() },
                                isHardLimitReached = { isHardLimitReached() }
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            CountryTestResult(
                                code = finalist.code,
                                nameEn = finalist.nameEn,
                                nameFa = finalist.nameFa,
                                success = false,
                                errorMessage = t.message ?: "rematch failed"
                            )
                        }

                        if (!shouldAbort() && isActive) {
                            val updated = if (rematchSample.success) {
                                combineRematchResult(finalist, rematchSample)
                            } else {
                                LogRepository.w(
                                    "CountryTest",
                                    "CountryTest: rematch ${finalist.code} FAILED reason=${rematchSample.errorMessage ?: "unknown"}; keeping initial result"
                                )
                                finalist
                            }
                            resultsMap[finalist.code] = updated
                            itemsMap[finalist.code] = CountryTestProgressItem(
                                code = finalist.code,
                                nameEn = finalist.nameEn,
                                nameFa = finalist.nameFa,
                                status = CountryTestItemStatus.DONE,
                                result = updated
                            )
                            publishState()
                        }
                    }

                    val updatedFirst = resultsMap[first.code] ?: first
                    val updatedSecond = resultsMap[second.code] ?: second
                    LogRepository.i(
                        "CountryTest",
                        "CountryTest: rematch ${first.code} vs ${second.code} -> " +
                            "${updatedFirst.code}=${updatedFirst.score.toInt()} (${fmtMbps(updatedFirst.throughputMbps)}Mbps), " +
                            "${updatedSecond.code}=${updatedSecond.score.toInt()} (${fmtMbps(updatedSecond.throughputMbps)}Mbps)"
                    )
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
                cleanupTempDirs(orderedCodes)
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

        // Include any un-retried pass 1 failures if hard time limit interrupted retry pass
        for ((code, failRes) in firstPassFailures) {
            resultsMap.putIfAbsent(code, failRes)
        }

        val allResults = orderedCodes.mapNotNull { resultsMap[it] }
        val sortedSuccessful = allResults
            .filter { it.success }
            .sortedWith(WINNER_COMPARATOR.reversed())
        val winner = sortedSuccessful.firstOrNull()
        val runnerUp = sortedSuccessful.getOrNull(1)

        if (winner == null) {
            LogRepository.w("CountryTest", "CountryTest: All candidate countries failed speed test")
            return@withContext AutoCountryTestOutcome.AllFailed
        }

        if (isInconclusive(winner)) {
            LogRepository.w(
                "CountryTest",
                "CountryTest: inconclusive winner=${winner.code} score=${winner.score.toInt()} (<${MIN_CONCLUSIVE_SCORE.toInt()}); keeping AUTO"
            )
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
        val winnerRttLabel = winner.measuredRttMs?.let { "${it}ms" } ?: "unknown"
        val runnerUpDesc = runnerUp?.let { ru ->
            val ruRtt = ru.measuredRttMs?.let { "${it}ms" } ?: "unknown"
            "${ru.code}(score=${ru.score.toInt()}, down=${fmtMbps(ru.throughputMbps)}Mbps, rtt=$ruRtt)"
        } ?: "none"
        LogRepository.i(
            "CountryTest",
            "CountryTest: winner=${winner.code}(score=${winner.score.toInt()}, down=${fmtMbps(winner.throughputMbps)}Mbps, rtt=$winnerRttLabel) runnerUp=$runnerUpDesc"
        )
        AutoCountryTestOutcome.Winner(winner, fromCache = false)
    }

    private suspend fun measureSingleCountry(
        scope: CoroutineScope,
        profile: VpnProfile,
        appSettings: AppSettings,
        savedEndpoint: String?,
        code: String,
        nameEn: String,
        nameFa: String,
        attemptTag: String,
        throughputRuns: Int,
        allocatedPorts: MutableSet<Int>,
        measureMutex: Mutex,
        shouldAbort: () -> Boolean,
        isHardLimitReached: () -> Boolean
    ): CountryTestResult = withContext(Dispatchers.IO) {
        val startElapsed = nowMs()
        val coreDir = File(context.filesDir, "autotest_${code}_$attemptTag").apply { mkdirs() }
        val coreManager = CoreProcessManager(
            context = context,
            scope = scope,
            onUnexpectedExit = { _, _ -> },
            onFatalTunnelError = { _ -> },
            onFastWatchdogSignal = { _ -> }
        )
        activeManagers.add(coreManager)

        // Force VPN mode in builder for test core so only SOCKS5 loopback port is opened cleanly
        val testProfile = profile.copy(psiphonRegion = code)
        val testSettings = appSettings.copy(vpnMode = VpnMode.VPN)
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
                settings = testSettings,
                resolvedRoute = testProfile.routeChain,
                useFreshScan = false,
                sessionAuth = null,
                nonVpnDnsServers = coreManager.nonVpnDnsServers(),
                psiphonSlot = (code.hashCode() and 0x7FFF) % 8,
                extraCompiledDirectRules = emptyList(),
                extraCompiledBlockRules = emptyList(),
                forceQuickReconnect = false,
                endpointOverride = savedEndpoint,
                scanLevelOverride = 1,
                readinessTimeoutOverrideMs = CORE_READY_TIMEOUT_MS,
                socksPortOverride = socksPort,
                workDirOverride = coreDir,
                validateSecsOverride = 10
            )

            if (planResult.isFailure) {
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = planResult.exceptionOrNull()?.message ?: "plan_build_failed"
                )
            }

            val plan = planResult.getOrThrow()
            val startRes = withTimeoutOrNull(CORE_READY_TIMEOUT_MS) {
                coreManager.startPlan(
                    plan = plan,
                    bindHost = "127.0.0.1",
                    cleanupOrphans = false,
                    debugConnections = false
                )
            }

            if (shouldAbort()) throw CancellationException("Country test aborted")

            if (startRes == null || startRes !is CoreStartResult.Ready) {
                val failReason = when (startRes) {
                    is CoreStartResult.Failed -> startRes.reason.take(80)
                    null -> "start_timeout"
                    else -> "start_failed"
                }
                return@withContext CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = false,
                    errorMessage = failReason
                )
            }

            val readyMs = (nowMs() - startElapsed).coerceAtLeast(1L)
            val actualSocks = startRes.socksPort

            // Serialize ONLY measurement (latency + throughput) so no two countries download together
            measureMutex.withLock {
                if (shouldAbort()) throw CancellationException("Country test aborted")
                if (isHardLimitReached()) {
                    return@withLock CountryTestResult(
                        code = code,
                        nameEn = nameEn,
                        nameFa = nameFa,
                        success = false,
                        timeToReadyMs = readyMs,
                        errorMessage = "overall_time_limit"
                    )
                }

                // ONE OkHttp client (keep-alive) for warm-up + RTT + throughput downloads
                val client = SharedHttpClient.base.newBuilder()
                    .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", actualSocks)))
                    .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
                    .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
                    .readTimeout(5_000L, TimeUnit.MILLISECONDS)
                    .callTimeout(7_000L, TimeUnit.MILLISECONDS)
                    .build()

                val blockedHosts = HashSet<String>()

                // 1. Latency: 1 warm-up (discard) + 5 sequential tiny requests, median of last 4
                val rttMs = measureLatencyMedian(
                    client = client,
                    blockedHosts = blockedHosts,
                    shouldAbort = shouldAbort
                )

                if (shouldAbort()) throw CancellationException("Country test aborted")

                // 2. Throughput: streaming in 16 KB chunks, 6s budget per run, ignore first 500ms, 2 runs (or 1 on rematch)
                val runValues = mutableListOf<Float?>()
                var preferredDlUrl: String? = null
                var lastDlError: String? = null

                for (runIdx in 0 until throughputRuns) {
                    if (shouldAbort()) throw CancellationException("Country test aborted")
                    if (runIdx > 0 && isHardLimitReached()) break

                    val runOutcome = measureSingleDownloadRun(
                        client = client,
                        preferredUrl = preferredDlUrl,
                        blockedHosts = blockedHosts,
                        shouldAbort = shouldAbort
                    )
                    if (runOutcome.usedUrl != null) {
                        preferredDlUrl = runOutcome.usedUrl
                    }
                    if (runOutcome.error != null) {
                        lastDlError = runOutcome.error
                    }
                    runValues.add(runOutcome.mbps)
                }

                val validRuns = runValues.filterNotNull()
                if (validRuns.isEmpty()) {
                    return@withLock CountryTestResult(
                        code = code,
                        nameEn = nameEn,
                        nameFa = nameFa,
                        success = false,
                        timeToReadyMs = readyMs,
                        rttMs = rttMs ?: 0L,
                        measuredRttMs = rttMs,
                        errorMessage = lastDlError ?: "throughput_below_100kb"
                    )
                }

                val throughputMbps = validRuns.average().toFloat()
                val score = computeScore(throughputMbps, rttMs, readyMs)
                val r1 = runValues.getOrNull(0)
                val r2 = runValues.getOrNull(1)
                val rttLabel = rttMs?.let { "${it}ms" } ?: "unknown"
                val runsDetail = if (throughputRuns >= 2) {
                    val r1Str = r1?.let { fmtMbps(it) } ?: "fail"
                    val r2Str = r2?.let { fmtMbps(it) } ?: "fail"
                    "(r1=$r1Str,r2=$r2Str)"
                } else {
                    "(rematch=${fmtMbps(throughputMbps)})"
                }

                LogRepository.i(
                    "CountryTest",
                    "CountryTest: $code rtt=$rttLabel down=${fmtMbps(throughputMbps)}Mbps$runsDetail ready=${readyMs}ms score=${score.toInt()}"
                )

                CountryTestResult(
                    code = code,
                    nameEn = nameEn,
                    nameFa = nameFa,
                    success = true,
                    timeToReadyMs = readyMs,
                    rttMs = rttMs ?: 0L,
                    throughputMbps = throughputMbps,
                    score = score,
                    measuredRttMs = rttMs,
                    run1Mbps = r1,
                    run2Mbps = r2
                )
            }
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

    private suspend fun measureLatencyMedian(
        client: OkHttpClient,
        blockedHosts: MutableSet<String>,
        shouldAbort: () -> Boolean
    ): Long? {
        val probeClient = client.newBuilder()
            .connectTimeout(2_500L, TimeUnit.MILLISECONDS)
            .readTimeout(2_500L, TimeUnit.MILLISECONDS)
            .callTimeout(3_000L, TimeUnit.MILLISECONDS)
            .build()

        var workingUrl: String? = null

        suspend fun sendTinyProbe(): Long? {
            val orderedUrls = buildList {
                workingUrl?.let { add(it) }
                LATENCY_PROBE_URLS.forEach { url ->
                    if (url != workingUrl && extractHost(url) !in blockedHosts) add(url)
                }
            }
            for (url in orderedUrls) {
                if (shouldAbort()) throw CancellationException("Country test aborted")
                val host = extractHost(url)
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", TEST_USER_AGENT)
                    .get()
                    .build()
                val t0 = nowMs()
                var httpCode: Int? = null
                val ok = try {
                    executeCancellableRequest(probeClient, req) { resp ->
                        httpCode = resp.code
                        resp.body?.close()
                        resp.isSuccessful
                    } == true
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    false
                }
                if (ok) {
                    workingUrl = url
                    return (nowMs() - t0).coerceAtLeast(1L)
                }
                if (httpCode == 403 || httpCode == 429) {
                    blockedHosts.add(host)
                }
                if (workingUrl == url) workingUrl = null
            }
            return null
        }

        // 1 warm-up request (discard timing)
        sendTinyProbe()

        // 5 sequential tiny requests -> median of last 4
        val samples = mutableListOf<Long>()
        repeat(5) {
            if (shouldAbort()) throw CancellationException("Country test aborted")
            val sample = sendTinyProbe()
            if (sample != null) {
                samples.add(sample)
            }
        }
        return medianOfLatencies(samples)
    }

    private data class DownloadRunOutcome(
        val mbps: Float?,
        val usedUrl: String? = null,
        val error: String? = null
    )

    private suspend fun measureSingleDownloadRun(
        client: OkHttpClient,
        preferredUrl: String?,
        blockedHosts: MutableSet<String>,
        shouldAbort: () -> Boolean
    ): DownloadRunOutcome {
        val candidateUrls = buildList {
            preferredUrl?.let { url ->
                if (extractHost(url) !in blockedHosts) add(url)
            }
            DOWNLOAD_ENDPOINTS.forEach { url ->
                if (url != preferredUrl && extractHost(url) !in blockedHosts) add(url)
            }
        }
        if (candidateUrls.isEmpty()) {
            return DownloadRunOutcome(mbps = null, error = "all_download_hosts_blocked")
        }

        val dlClient = client.newBuilder()
            .connectTimeout(4_000L, TimeUnit.MILLISECONDS)
            .readTimeout(4_500L, TimeUnit.MILLISECONDS)
            .callTimeout(DOWNLOAD_RUN_BUDGET_MS + 1_200L, TimeUnit.MILLISECONDS)
            .build()

        var lastErr = "download_failed"
        for (url in candidateUrls) {
            if (shouldAbort()) throw CancellationException("Country test aborted")
            val host = extractHost(url)
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", TEST_USER_AGENT)
                .get()
            if (!url.contains("bytes=")) {
                reqBuilder.header("Range", "bytes=0-${DOWNLOAD_TARGET_BYTES - 1}")
            }

            var httpCode: Int? = null
            var totalBytes = 0L
            var bytesAtWarmup = 0L
            var warmupActualMs = 0L
            var totalElapsedMs = 0L
            var streamErr: String? = null

            val req = reqBuilder.build()
            val call = dlClient.newCall(req)
            activeCalls.add(call)
            val job = currentCoroutineContext()[Job]
            val handle = job?.invokeOnCompletion { err ->
                if (err != null) {
                    runCatching { call.cancel() }
                }
            }
            try {
                runInterruptible(Dispatchers.IO) {
                    call.execute().use { resp ->
                        httpCode = resp.code
                        if (!resp.isSuccessful) {
                            streamErr = "HTTP_${resp.code}"
                            return@use
                        }
                        val body = resp.body
                        if (body == null) {
                            streamErr = "empty_body"
                            return@use
                        }
                        val buf = ByteArray(STREAM_CHUNK_BYTES)
                        val streamStartMs = nowMs()
                        var warmupMarked = false
                        var lastDataMs = streamStartMs

                        try {
                            body.byteStream().use { inp ->
                                while (true) {
                                    if (shouldAbort()) {
                                        runCatching { call.cancel() }
                                        break
                                    }
                                    val read = inp.read(buf)
                                    if (read <= 0) break
                                    totalBytes += read
                                    val now = nowMs()
                                    lastDataMs = now
                                    val elNow = now - streamStartMs
                                    if (!warmupMarked && elNow >= WARMUP_IGNORE_MS) {
                                        warmupMarked = true
                                        bytesAtWarmup = totalBytes
                                        warmupActualMs = elNow
                                    }
                                    if (elNow >= DOWNLOAD_RUN_BUDGET_MS) {
                                        break
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            // If callTimeout/readTimeout interrupted after >=100KB downloaded, preserve steady measurement
                            if (shouldAbort()) throw CancellationException("Country test aborted")
                            if (totalBytes < MIN_VALID_BYTES) {
                                streamErr = t.message ?: "stream_error"
                            }
                        }
                        totalElapsedMs = (lastDataMs - streamStartMs).coerceAtLeast(1L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                if (totalBytes < MIN_VALID_BYTES) {
                    streamErr = t.message ?: "request_failed"
                }
            } finally {
                handle?.dispose()
                activeCalls.remove(call)
            }

            if (shouldAbort()) throw CancellationException("Country test aborted")

            if (httpCode == 403 || httpCode == 429) {
                blockedHosts.add(host)
                lastErr = "HTTP_$httpCode($host)"
                continue
            }

            val mbps = computeSteadyStateMbps(
                totalBytes = totalBytes,
                bytesAtWarmup = bytesAtWarmup,
                totalElapsedMs = totalElapsedMs,
                warmupElapsedMs = warmupActualMs
            )
            if (mbps != null) {
                return DownloadRunOutcome(mbps = mbps, usedUrl = url)
            }
            lastErr = streamErr ?: if (totalBytes < MIN_VALID_BYTES) "under_100kb(${totalBytes}B)" else "zero_mbps"
        }

        return DownloadRunOutcome(mbps = null, error = lastErr)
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

    private fun extractHost(url: String): String = runCatching {
        URI(url).host?.takeIf { it.isNotBlank() }
    }.getOrNull() ?: url

    private fun cleanupTempDirs(codes: List<String>) {
        runCatching {
            codes.forEach { code ->
                File(context.filesDir, "autotest_$code").deleteRecursively()
                File(context.filesDir, "autotest_${code}_p1").deleteRecursively()
                File(context.filesDir, "autotest_${code}_retry").deleteRecursively()
                File(context.filesDir, "autotest_${code}_rematch").deleteRecursively()
            }
            context.filesDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("autotest_") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    companion object {
        const val CACHE_TTL_MS = 6L * 3600_000L
        const val HARD_OVERALL_LIMIT_MS = 100_000L
        const val MIN_REMATCH_BUDGET_MS = 10_000L
        const val CORE_READY_TIMEOUT_MS = 12_000L
        const val DOWNLOAD_RUN_BUDGET_MS = 6_000L
        const val WARMUP_IGNORE_MS = 500L
        const val STREAM_CHUNK_BYTES = 16 * 1024
        const val DOWNLOAD_TARGET_BYTES = 4_000_000L
        const val MIN_VALID_BYTES = 100L * 1024L
        const val MAX_PARALLEL_STARTS = 2
        const val MIN_CONCLUSIVE_SCORE = 300f
        const val REMATCH_SCORE_GAP_RATIO = 0.20f

        const val TEST_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

        val LATENCY_PROBE_URLS: List<String> = listOf(
            "https://speed.cloudflare.com/__down?bytes=0"
        ) + DiagnosticsEngine.SPEED_PROBE_ENDPOINTS

        val DOWNLOAD_ENDPOINTS: List<String> = DiagnosticsEngine.SPEED_DOWNLOAD_ENDPOINTS

        val CANDIDATE_CODES: List<String> = listOf("DE", "NL", "GB", "FR", "CH", "SE", "FI", "US")

        internal val WINNER_COMPARATOR: Comparator<CountryTestResult> =
            compareBy<CountryTestResult> { it.score }
                .thenBy { it.throughputMbps }
                .thenByDescending { it.measuredRttMs ?: Long.MAX_VALUE }
                .thenByDescending { it.timeToReadyMs }

        fun medianOfLatencies(samples: List<Long>): Long? {
            val valid = samples.filter { it > 0L }
            if (valid.isEmpty()) return null
            val tail = if (valid.size > 4) valid.takeLast(4) else valid
            val sorted = tail.sorted()
            val n = sorted.size
            return if (n % 2 == 1) {
                sorted[n / 2]
            } else {
                (sorted[n / 2 - 1] + sorted[n / 2]) / 2L
            }
        }

        fun computeSteadyStateMbps(
            totalBytes: Long,
            bytesAtWarmup: Long,
            totalElapsedMs: Long,
            warmupElapsedMs: Long,
            minValidBytes: Long = MIN_VALID_BYTES
        ): Float? {
            if (totalBytes < minValidBytes || totalElapsedMs <= 0L) return null
            val steadyBytes = (totalBytes - bytesAtWarmup).coerceAtLeast(0L)
            val steadyMs = (totalElapsedMs - warmupElapsedMs).coerceAtLeast(0L)
            return if (warmupElapsedMs > 0L && steadyBytes > 0L && steadyMs >= 100L) {
                (steadyBytes * 8f) / (steadyMs.toFloat() / 1000f) / 1_000_000f
            } else {
                (totalBytes * 8f) / (totalElapsedMs.coerceAtLeast(1L).toFloat() / 1000f) / 1_000_000f
            }
        }

        fun computeScore(
            throughputMbps: Float,
            rttMs: Long?,
            timeToReadyMs: Long
        ): Float = throughputMbps * 1000f - ((rttMs ?: 0L) * 2f) - (timeToReadyMs * 0.02f)

        fun pickWinner(results: List<CountryTestResult>): CountryTestResult? {
            return results
                .filter { it.success }
                .maxWithOrNull(WINNER_COMPARATOR)
        }

        fun isInconclusive(winner: CountryTestResult?): Boolean {
            return winner == null || winner.score < MIN_CONCLUSIVE_SCORE
        }

        fun shouldRematchTopTwo(
            first: CountryTestResult,
            second: CountryTestResult,
            gapRatio: Float = REMATCH_SCORE_GAP_RATIO
        ): Boolean {
            if (!first.success || !second.success) return false
            val high = maxOf(first.score, second.score)
            val low = minOf(first.score, second.score)
            if (high <= 0f || low <= 0f) return false
            return (high - low) <= high * gapRatio
        }

        fun combineRematchResult(
            original: CountryTestResult,
            rematchSample: CountryTestResult
        ): CountryTestResult {
            val avgThroughput = (original.throughputMbps + rematchSample.throughputMbps) / 2f
            val avgRtt = when {
                original.measuredRttMs != null && rematchSample.measuredRttMs != null ->
                    (original.measuredRttMs + rematchSample.measuredRttMs) / 2L
                else -> original.measuredRttMs ?: rematchSample.measuredRttMs
            }
            val newScore = computeScore(avgThroughput, avgRtt, original.timeToReadyMs)
            return original.copy(
                rttMs = avgRtt ?: 0L,
                measuredRttMs = avgRtt,
                throughputMbps = avgThroughput,
                score = newScore
            )
        }

        fun estimateRemainingSeconds(
            completed: Int,
            total: Int,
            elapsedMs: Long,
            defaultPerCountryMs: Long = 10_500L
        ): Int {
            val remaining = (total - completed).coerceAtLeast(0)
            if (remaining == 0 || total <= 0) return 0
            val avgPerItemMs = if (completed > 0 && elapsedMs > 0L) {
                (elapsedMs.toDouble() / completed.toDouble()).coerceIn(3_000.0, 22_000.0)
            } else {
                defaultPerCountryMs.toDouble()
            }
            val rawSec = ((remaining * avgPerItemMs) / 1000.0).toInt().coerceAtLeast(1)
            val maxRemainingByHardLimit = ((HARD_OVERALL_LIMIT_MS - elapsedMs).coerceAtLeast(1_000L) / 1000L).toInt()
            return rawSec.coerceAtMost(maxRemainingByHardLimit.coerceAtLeast(1))
        }

        private fun fmtMbps(mbps: Float): String = String.format(Locale.US, "%.1f", mbps)
    }
}
