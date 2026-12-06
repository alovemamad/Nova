package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.core.reconnect.ReconnectStateMachine
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CarrierHint
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.NetworkCacheFailureState
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class CoreProbeOutcome {
    data class Ready(
        val route: RouteChain,
        val plan: BuiltLaunchPlan,
        val socksPort: Int,
        val httpPort: Int?,
        val auth: SessionProxyAuth?,
        val initialPingMs: Int?,
        val compiledGeoRules: GeoDatParser.CompiledProfileGeoRules = GeoDatParser.CompiledProfileGeoRules(),
        val carrierLabel: String = "",
        val usedSavedEndpoint: Boolean = false,
        val usedQuickCache: Boolean = false,
        val winningCandidate: String = route.name,
        val smartAutoDecisionReason: String? = null,
        val smartAutoScore: Double? = null,
        val cachedStatus: String = "skipped",
        val hedgeStatus: String = "no",
        val scanMs: Long = 0L,
        val validationMs: Long = 0L,
        val winnerLabel: String = winningCandidate,
        val resolvedPsiphonRegion: String? = null,
        val autoCountryWinner: CountryTestResult? = null
    ) : CoreProbeOutcome()

    data class Failure(
        val dropReason: DropReason,
        val errorMessage: String,
        val suggestedFix: SuggestedFixAction
    ) : CoreProbeOutcome()
}

/**
 * Shared route-selection, command-building, core launch, hedged Aether racing,
 * and HTTPS probing logic used by both NovaVpnService (VPN mode) and VpnController (Proxy-Only mode).
 */
class TunnelStartOrchestrator(
    private val settingsRepo: SettingsRepository,
    private val diagnostics: DiagnosticsEngine,
    private val geoRepo: GeoResourceRepository? = null,
    private val autoCountryTester: AutoCountryTester? = null,
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) {
    fun resolveCandidateRoutes(
        profile: VpnProfile,
        settings: AppSettings,
        networkKey: String,
        allowCrossRouteFallback: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet()
    ): List<RouteChain> {
        val ordered = if (profile.routeChain == RouteChain.SMART_AUTO || allowCrossRouteFallback) {
            val cached = settings.bestRoutePerNetwork[networkKey]
            buildList {
                if (cached != null) add(cached)
                if (profile.routeChain != RouteChain.SMART_AUTO) add(profile.routeChain)
                ReconnectStateMachine.SMART_AUTO_FALLBACK_ORDER.forEach { if (it !in this) add(it) }
            }
        } else {
            listOf(profile.routeChain)
        }
        if (excludedRoutesOnFailover.isEmpty()) return ordered
        val fresh = ordered.filterNot { it in excludedRoutesOnFailover }
        val excluded = ordered.filter { it in excludedRoutesOnFailover }
        return fresh + excluded
    }

    internal data class LaunchCandidate(
        val route: RouteChain,
        val profileOverride: VpnProfile,
        val forceQuickReconnect: Boolean,
        val endpointOverride: String? = null,
        val scanLevelOverride: Int? = null,
        val readinessTimeoutOverrideMs: Long? = null,
        val labelSuffix: String = ""
    )

    internal enum class HedgedAttemptKind { CACHED, HEDGE, SCAN }

    internal sealed class RaceAttemptResult {
        data class Ready(
            val kind: HedgedAttemptKind,
            val success: SmartCandidateResult.Success,
            val scanMs: Long,
            val validationMs: Long,
            val totalMs: Long
        ) : RaceAttemptResult()

        data class FailFast(
            val tag: String,
            val reason: String,
            val atMs: Long,
            val scanMs: Long,
            val validationMs: Long
        ) : RaceAttemptResult()

        data class Failed(
            val reason: String,
            val dropReason: DropReason = DropReason.CORE_EXITED,
            val suggestedFix: SuggestedFixAction = SuggestedFixAction.RUN_DIAGNOSTICS,
            val atMs: Long,
            val scanMs: Long,
            val validationMs: Long,
            val validationTimedOut: Boolean = false
        ) : RaceAttemptResult()

        data class MissingBinary(val binaryName: String, val expectedPath: String) : RaceAttemptResult()
        data class PortConflict(val port: Int) : RaceAttemptResult()
    }

    internal data class HedgedRaceSummary(
        val outcome: RaceAttemptResult,
        val cachedStatus: String,
        val hedgeStatus: String,
        val cachedFailed: Boolean,
        val validationTimedOut: Boolean,
        val scanMs: Long,
        val validationMs: Long,
        val winnerSource: String
    )

    internal interface AetherRaceDriver {
        suspend fun launchAndAwait(
            kind: HedgedAttemptKind,
            isTurboHedge: Boolean,
            validateSecs: Int,
            onValidationProgress: (Long) -> Unit,
            onTunnelValidated: (Long) -> Unit,
            onHandleCreated: (suspend () -> Unit) -> Unit
        ): RaceAttemptResult
    }

    internal sealed class SmartCandidateResult {
        data class Success(
            val candidate: SmartAutoCandidate,
            val route: RouteChain,
            val plan: BuiltLaunchPlan,
            val socksPort: Int,
            val httpPort: Int?,
            val auth: SessionProxyAuth?,
            val detectedEndpoint: String?,
            val connectElapsedMs: Long,
            val pingMs: Int?,
            val usedSavedEndpoint: Boolean,
            val usedQuickCache: Boolean,
            val resolvedPsiphonRegion: String? = null,
            val autoCountryWinner: CountryTestResult? = null
        ) : SmartCandidateResult()

        data class MissingBinary(val binaryName: String, val expectedPath: String) : SmartCandidateResult()
        data class PortConflict(val port: Int) : SmartCandidateResult()
        data class Failed(
            val candidate: SmartAutoCandidate,
            val reason: String,
            val dropReason: DropReason = DropReason.CORE_EXITED,
            val suggestedFix: SuggestedFixAction = SuggestedFixAction.RUN_DIAGNOSTICS
        ) : SmartCandidateResult()
    }

    internal interface SmartAutoBackend {
        val nativeDir: File
        val workDir: File
        fun hasPsiphonBinary(): Boolean
        fun hasTorBinary(): Boolean
        suspend fun stopAll(killOrphans: Boolean = true)
        suspend fun runCandidate(
            candidate: SmartAutoCandidate,
            profile: VpnProfile,
            useQuickCache: Boolean,
            endpointOverride: String?,
            scanLevelOverride: Int?,
            readinessTimeoutOverrideMs: Long?,
            verifyHttpsAfterCoreStart: Boolean
        ): SmartCandidateResult

        /**
         * Optional hedged fast-path driver; defaults to sequential [runCandidate] for legacy mocks.
         */
        suspend fun runHedgedFastPath(
            candidate: SmartAutoCandidate,
            profile: VpnProfile,
            canTryCached: Boolean,
            skipReasonTag: String,
            savedEndpoint: String?,
            adaptiveValidateSecs: Int,
            verifyHttpsAfterCoreStart: Boolean
        ): HedgedRaceSummary? = null
    }

    internal suspend fun executeHedgedAetherRace(
        driver: AetherRaceDriver,
        canTryCached: Boolean,
        skipReasonTag: String,
        adaptiveValidateSecs: Int,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit
    ): HedgedRaceSummary = coroutineScope {
        val raceStartMs = elapsedMsProvider()
        if (!canTryCached) {
            val scanRes = driver.launchAndAwait(
                kind = HedgedAttemptKind.SCAN,
                isTurboHedge = true,
                validateSecs = adaptiveValidateSecs,
                onValidationProgress = {},
                onTunnelValidated = {},
                onHandleCreated = {}
            )
            val (scanMs, valMs, valTimedOut) = when (scanRes) {
                is RaceAttemptResult.Ready -> Triple(scanRes.scanMs, scanRes.validationMs, false)
                is RaceAttemptResult.FailFast -> Triple(scanRes.scanMs, scanRes.validationMs, false)
                is RaceAttemptResult.Failed -> Triple(scanRes.scanMs, scanRes.validationMs, scanRes.validationTimedOut)
                else -> Triple(0L, 0L, false)
            }
            return@coroutineScope HedgedRaceSummary(
                outcome = scanRes,
                cachedStatus = skipReasonTag,
                hedgeStatus = "no",
                cachedFailed = false,
                validationTimedOut = valTimedOut,
                scanMs = scanMs,
                validationMs = valMs,
                winnerSource = if (skipReasonTag.contains("turbo")) "turbo" else "scan"
            )
        }

        val channel = Channel<Pair<HedgedAttemptKind, RaceAttemptResult>>(Channel.UNLIMITED)
        val hedgeStarted = AtomicBoolean(false)
        val cachedValidated = AtomicBoolean(false)
        val hedgeStartOffsetMs = AtomicLong(-1L)
        var cachedStopFn: (suspend () -> Unit)? = null
        var hedgeStopFn: (suspend () -> Unit)? = null
        var stallTimerJob: Job? = null
        var cachedJob: Job? = null
        var hedgeJob: Job? = null

        fun triggerHedge(reasonLabel: String) {
            if (!hedgeStarted.compareAndSet(false, true)) return
            val offset = (elapsedMsProvider() - raceStartMs).coerceAtLeast(0L)
            hedgeStartOffsetMs.set(offset)
            LogRepository.i("Hedge", "Starting parallel turbo hedge at ${offset}ms ($reasonLabel)")
            onProbeProgress("Racing turbo gateway…")
            hedgeJob = launch {
                val res = driver.launchAndAwait(
                    kind = HedgedAttemptKind.HEDGE,
                    isTurboHedge = true,
                    validateSecs = adaptiveValidateSecs,
                    onValidationProgress = {},
                    onTunnelValidated = {},
                    onHandleCreated = { stopFn -> hedgeStopFn = stopFn }
                )
                channel.trySend(HedgedAttemptKind.HEDGE to res)
            }
        }

        cachedJob = launch {
            val res = driver.launchAndAwait(
                kind = HedgedAttemptKind.CACHED,
                isTurboHedge = false,
                validateSecs = adaptiveValidateSecs,
                onValidationProgress = {
                    if (!cachedValidated.get() && !hedgeStarted.get() && stallTimerJob == null) {
                        stallTimerJob = launch {
                            delayFn(VALIDATION_STALL_HEDGE_MS)
                            if (!cachedValidated.get() && !isCancelled()) {
                                triggerHedge("validation_stall_${VALIDATION_STALL_HEDGE_MS}ms")
                            }
                        }
                    }
                },
                onTunnelValidated = {
                    cachedValidated.set(true)
                    stallTimerJob?.cancel()
                },
                onHandleCreated = { stopFn -> cachedStopFn = stopFn }
            )
            channel.trySend(HedgedAttemptKind.CACHED to res)
        }

        var cachedSummary = "running"
        var cachedFailed = false
        var cachedTimedOut = false
        var latestHedgeError: RaceAttemptResult? = null
        var latestCachedError: RaceAttemptResult? = null

        try {
            while (true) {
                if (isCancelled()) {
                    stallTimerJob?.cancel()
                    cachedJob?.cancel()
                    hedgeJob?.cancel()
                    withContext(NonCancellable) {
                        runCatching { cachedStopFn?.invoke() }
                        runCatching { hedgeStopFn?.invoke() }
                    }
                    return@coroutineScope HedgedRaceSummary(
                        outcome = RaceAttemptResult.Failed(
                            reason = "Connection cancelled",
                            dropReason = DropReason.USER_DISCONNECTED,
                            suggestedFix = SuggestedFixAction.NONE,
                            atMs = elapsedMsProvider(),
                            scanMs = 0L,
                            validationMs = 0L
                        ),
                        cachedStatus = cachedSummary,
                        hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                        cachedFailed = cachedFailed,
                        validationTimedOut = cachedTimedOut,
                        scanMs = 0L,
                        validationMs = 0L,
                        winnerSource = "cancelled"
                    )
                }

                val (kind, res) = channel.receive()
                when (res) {
                    is RaceAttemptResult.Ready -> {
                        stallTimerJob?.cancel()
                        withContext(NonCancellable) {
                            if (kind == HedgedAttemptKind.CACHED) {
                                hedgeJob?.cancel()
                                runCatching { hedgeStopFn?.invoke() }
                            } else {
                                cachedJob?.cancel()
                                runCatching { cachedStopFn?.invoke() }
                            }
                        }
                        val hedgeLabel = formatHedgeStatus(hedgeStartOffsetMs.get())
                        val finalCachedStatus = if (kind == HedgedAttemptKind.CACHED) {
                            "${res.totalMs}ms"
                        } else if (cachedSummary == "running") {
                            "raced-out"
                        } else {
                            cachedSummary
                        }
                        val winnerSrc = if (kind == HedgedAttemptKind.CACHED) "cached" else "hedge"
                        return@coroutineScope HedgedRaceSummary(
                            outcome = res,
                            cachedStatus = finalCachedStatus,
                            hedgeStatus = hedgeLabel,
                            cachedFailed = kind != HedgedAttemptKind.CACHED || cachedFailed,
                            validationTimedOut = cachedTimedOut,
                            scanMs = res.scanMs,
                            validationMs = res.validationMs,
                            winnerSource = winnerSrc
                        )
                    }

                    is RaceAttemptResult.MissingBinary, is RaceAttemptResult.PortConflict -> {
                        stallTimerJob?.cancel()
                        cachedJob?.cancel()
                        hedgeJob?.cancel()
                        withContext(NonCancellable) {
                            runCatching { cachedStopFn?.invoke() }
                            runCatching { hedgeStopFn?.invoke() }
                        }
                        return@coroutineScope HedgedRaceSummary(
                            outcome = res,
                            cachedStatus = cachedSummary,
                            hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                            cachedFailed = cachedFailed,
                            validationTimedOut = cachedTimedOut,
                            scanMs = 0L,
                            validationMs = 0L,
                            winnerSource = "error"
                        )
                    }

                    is RaceAttemptResult.FailFast -> {
                        if (kind == HedgedAttemptKind.CACHED) {
                            stallTimerJob?.cancel()
                            cachedSummary = "failed-fast(${res.tag})"
                            cachedFailed = true
                            latestCachedError = res
                            triggerHedge("fail-fast:${res.tag}")
                            if (hedgeJob == null) {
                                return@coroutineScope HedgedRaceSummary(
                                    outcome = res,
                                    cachedStatus = cachedSummary,
                                    hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                                    cachedFailed = true,
                                    validationTimedOut = false,
                                    scanMs = res.scanMs,
                                    validationMs = res.validationMs,
                                    winnerSource = "failed"
                                )
                            }
                        } else {
                            latestHedgeError = res
                            if (latestCachedError != null) {
                                return@coroutineScope HedgedRaceSummary(
                                    outcome = res,
                                    cachedStatus = cachedSummary,
                                    hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                                    cachedFailed = true,
                                    validationTimedOut = cachedTimedOut,
                                    scanMs = res.scanMs,
                                    validationMs = res.validationMs,
                                    winnerSource = "failed"
                                )
                            }
                        }
                    }

                    is RaceAttemptResult.Failed -> {
                        if (kind == HedgedAttemptKind.CACHED) {
                            stallTimerJob?.cancel()
                            val failMs = (res.atMs - raceStartMs).coerceAtLeast(0L)
                            cachedSummary = "failed(${failMs}ms)"
                            cachedFailed = true
                            if (res.validationTimedOut) cachedTimedOut = true
                            latestCachedError = res
                            if (!hedgeStarted.get()) {
                                triggerHedge("cached_failed")
                            } else if (latestHedgeError != null) {
                                return@coroutineScope HedgedRaceSummary(
                                    outcome = latestHedgeError,
                                    cachedStatus = cachedSummary,
                                    hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                                    cachedFailed = true,
                                    validationTimedOut = cachedTimedOut || (latestHedgeError as? RaceAttemptResult.Failed)?.validationTimedOut == true,
                                    scanMs = res.scanMs,
                                    validationMs = res.validationMs,
                                    winnerSource = "failed"
                                )
                            }
                        } else {
                            latestHedgeError = res
                            if (latestCachedError != null || !cachedJob.isActive) {
                                return@coroutineScope HedgedRaceSummary(
                                    outcome = res,
                                    cachedStatus = cachedSummary,
                                    hedgeStatus = formatHedgeStatus(hedgeStartOffsetMs.get()),
                                    cachedFailed = cachedFailed,
                                    validationTimedOut = cachedTimedOut || res.validationTimedOut,
                                    scanMs = res.scanMs,
                                    validationMs = res.validationMs,
                                    winnerSource = "failed"
                                )
                            }
                        }
                    }
                }
            }
            error("Unreachable race termination")
        } catch (ce: CancellationException) {
            stallTimerJob?.cancel()
            cachedJob?.cancel()
            hedgeJob?.cancel()
            withContext(NonCancellable) {
                runCatching { cachedStopFn?.invoke() }
                runCatching { hedgeStopFn?.invoke() }
            }
            throw ce
        }
    }

    private fun buildRealAetherDriver(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        candidate: SmartAutoCandidate,
        profile: VpnProfile,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        endpointOverride: String?,
        verifyHttpsAfterCoreStart: Boolean,
        isCancelled: () -> Boolean
    ): AetherRaceDriver {
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val mainWorkDir = coreManager.workDir()
        val sessionGenFuture = AtomicLong(-1L)

        return object : AetherRaceDriver {
            override suspend fun launchAndAwait(
                kind: HedgedAttemptKind,
                isTurboHedge: Boolean,
                validateSecs: Int,
                onValidationProgress: (Long) -> Unit,
                onTunnelValidated: (Long) -> Unit,
                onHandleCreated: (suspend () -> Unit) -> Unit
            ): RaceAttemptResult {
                if (isCancelled()) {
                    return RaceAttemptResult.Failed(
                        reason = "Connection cancelled",
                        dropReason = DropReason.USER_DISCONNECTED,
                        suggestedFix = SuggestedFixAction.NONE,
                        atMs = elapsedMsProvider(),
                        scanMs = 0L,
                        validationMs = 0L
                    )
                }

                val candidateProfile = profile.copy(
                    aetherProtocol = candidate.protocol,
                    masqueOverH2 = candidate.masqueOverH2,
                    tlsFragment = candidate.tlsFragment
                )
                val effectiveWorkDir = if (kind == HedgedAttemptKind.HEDGE) {
                    File(mainWorkDir, "hedge").apply { mkdirs() }
                } else {
                    mainWorkDir
                }
                val isChainSlow = candidate.route in setOf(
                    RouteChain.PSIPHON_ONLY,
                    RouteChain.AETHER_PSIPHON,
                    RouteChain.TOR_ONLY,
                    RouteChain.AETHER_TOR
                )
                val socksPortOverride = if (kind == HedgedAttemptKind.HEDGE) {
                    allocateFreeLoopbackPort(
                        bindHost = bindHost,
                        exclude = setOf(settings.localSocksPort, settings.localHttpPort),
                        reserveInternalOffset20 = isChainSlow
                    )
                } else null
                val httpPortOverride = if (kind == HedgedAttemptKind.HEDGE && settings.vpnMode == VpnMode.PROXY_ONLY) {
                    allocateFreeLoopbackPort(
                        bindHost = bindHost,
                        exclude = setOfNotNull(settings.localSocksPort, settings.localHttpPort, socksPortOverride),
                        reserveInternalOffset20 = false
                    )
                } else null

                val useCachedParams = kind == HedgedAttemptKind.CACHED
                val planResult = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = mainWorkDir,
                    profile = candidateProfile,
                    settings = settings,
                    resolvedRoute = candidate.route,
                    useFreshScan = !useCachedParams,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = if (kind == HedgedAttemptKind.HEDGE) (coreManager.psiphonSlot + 1) % 8 else coreManager.psiphonSlot,
                    extraCompiledDirectRules = compiledGeo.directRules,
                    extraCompiledBlockRules = compiledGeo.blockRules,
                    forceQuickReconnect = if (useCachedParams && endpointOverride == null) true else false,
                    endpointOverride = if (useCachedParams) endpointOverride else null,
                    scanLevelOverride = 1,
                    readinessTimeoutOverrideMs = if (useCachedParams) {
                        if (isChainSlow) 30_000L else AetherCommandBuilder.FAST_CACHE_READINESS_MS
                    } else null,
                    socksPortOverride = socksPortOverride,
                    httpPortOverride = httpPortOverride,
                    workDirOverride = effectiveWorkDir,
                    validateSecsOverride = validateSecs
                )
                if (planResult.isFailure) {
                    return RaceAttemptResult.Failed(
                        reason = planResult.exceptionOrNull()?.message ?: "Invalid configuration",
                        dropReason = DropReason.INVALID_CONFIG,
                        suggestedFix = SuggestedFixAction.APPLY_SAFE_FIX,
                        atMs = elapsedMsProvider(),
                        scanMs = 0L,
                        validationMs = 0L
                    )
                }
                val plan = planResult.getOrThrow()

                val gen = if (kind == HedgedAttemptKind.HEDGE) {
                    sessionGenFuture.get().takeIf { it > 0L } ?: coreManager.beginHedgedSession(cleanupOrphans = false)
                } else {
                    coreManager.beginHedgedSession(cleanupOrphans = true).also { sessionGenFuture.set(it) }
                }

                val attemptStartMs = elapsedMsProvider()
                val launched = coreManager.launchAttempt(
                    plan = plan,
                    bindHost = bindHost,
                    debugConnections = settings.debugConnections,
                    sessionGen = gen,
                    onValidationProgress = { _, at -> onValidationProgress(at) },
                    onTunnelValidated = { _, at -> onTunnelValidated(at) }
                )
                if (launched.isFailure) {
                    val ex = launched.exceptionOrNull()
                    return when (ex) {
                        is CoreProcessManager.MissingBinaryException -> RaceAttemptResult.MissingBinary(ex.binaryName, ex.expectedPath)
                        is CoreProcessManager.PortConflictException -> RaceAttemptResult.PortConflict(ex.port)
                        else -> RaceAttemptResult.Failed(
                            reason = ex?.message ?: "Failed to launch",
                            atMs = elapsedMsProvider(),
                            scanMs = 0L,
                            validationMs = 0L
                        )
                    }
                }
                val attempt = launched.getOrThrow()
                onHandleCreated { coreManager.stopAttempt(attempt, waitTimeoutMs = CoreProcessManager.GRACEFUL_STOP_WAIT_MS) }

                val stage = plan.stages.first()
                var deadlineMs = attemptStartMs + stage.readinessTimeoutMs
                val hardCapMs = attemptStartMs + stage.readinessTimeoutMs + stage.progressExtensionMs
                var rawRes: CoreStartResult? = null
                while (rawRes == null) {
                    val rem = deadlineMs - elapsedMsProvider()
                    if (rem <= 0L) break
                    if (attempt.validationStartedAtMs.get() > 0L && stage.progressExtensionMs > 0L) {
                        deadlineMs = minOf(hardCapMs, maxOf(deadlineMs, attempt.validationStartedAtMs.get() + stage.progressExtensionMs))
                    }
                    rawRes = kotlinx.coroutines.withTimeoutOrNull(minOf(rem, 400L)) { attempt.readyDeferred.await() }
                }

                val nowDoneMs = elapsedMsProvider()
                val valStart = attempt.validationStartedAtMs.get()
                val valEnd = attempt.validatedAtMs.get().takeIf { it > 0L } ?: nowDoneMs
                val scanMs = if (valStart > 0L) (valStart - attemptStartMs).coerceAtLeast(0L) else (nowDoneMs - attemptStartMs).coerceAtLeast(0L)
                val valMs = if (valStart > 0L) (valEnd - valStart).coerceAtLeast(0L) else 0L

                if (rawRes == null) {
                    coreManager.stopAttempt(attempt)
                    val timedOutDuringVal = valStart > 0L && attempt.validatedAtMs.get() == 0L
                    return RaceAttemptResult.Failed(
                        reason = "${stage.adapter.id} timed out waiting for readiness",
                        atMs = nowDoneMs,
                        scanMs = scanMs,
                        validationMs = valMs,
                        validationTimedOut = timedOutDuringVal
                    )
                }

                return when (rawRes) {
                    is CoreStartResult.Ready -> {
                        val coreElapsed = (nowDoneMs - attemptStartMs).coerceAtLeast(1L)
                        var pingMs: Int? = null
                        if (verifyHttpsAfterCoreStart) {
                            val probeTimeoutMs = if (isChainSlow) 20_000L else 6_500L
                            val check = diagnostics.verifyRealHttpsConnectivity(rawRes.socksPort, plan.sessionAuth, probeTimeoutMs)
                            if (check.isFailure) {
                                coreManager.stopAttempt(attempt)
                                return RaceAttemptResult.Failed(
                                    reason = check.exceptionOrNull()?.message ?: "HTTPS verification failed for ${candidate.label}",
                                    atMs = elapsedMsProvider(),
                                    scanMs = scanMs,
                                    validationMs = valMs
                                )
                            }
                            pingMs = check.getOrNull()
                        }
                        RaceAttemptResult.Ready(
                            kind = kind,
                            success = SmartCandidateResult.Success(
                                candidate = candidate,
                                route = candidate.route,
                                plan = plan,
                                socksPort = rawRes.socksPort,
                                httpPort = rawRes.httpPort,
                                auth = plan.sessionAuth,
                                detectedEndpoint = if (useCachedParams) (endpointOverride ?: rawRes.detectedEndpoint) else rawRes.detectedEndpoint,
                                connectElapsedMs = coreElapsed,
                                pingMs = pingMs,
                                usedSavedEndpoint = useCachedParams && endpointOverride != null,
                                usedQuickCache = useCachedParams && endpointOverride == null
                            ),
                            scanMs = scanMs,
                            validationMs = valMs,
                            totalMs = coreElapsed
                        )
                    }
                    is CoreStartResult.FailFast -> {
                        coreManager.stopAttempt(attempt, waitTimeoutMs = 400L)
                        RaceAttemptResult.FailFast(
                            tag = rawRes.shortTag,
                            reason = rawRes.reason,
                            atMs = nowDoneMs,
                            scanMs = scanMs,
                            validationMs = valMs
                        )
                    }
                    is CoreStartResult.MissingBinary -> RaceAttemptResult.MissingBinary(rawRes.binaryName, rawRes.expectedPath)
                    is CoreStartResult.PortConflict -> RaceAttemptResult.PortConflict(rawRes.port)
                    is CoreStartResult.Failed -> {
                        coreManager.stopAttempt(attempt, waitTimeoutMs = 500L)
                        RaceAttemptResult.Failed(
                            reason = rawRes.reason,
                            atMs = nowDoneMs,
                            scanMs = scanMs,
                            validationMs = valMs
                        )
                    }
                }
            }
        }
    }

    private fun buildLaunchCandidates(
        profile: VpnProfile,
        settings: AppSettings,
        networkKey: String,
        useFreshScan: Boolean,
        allowCrossRouteFallback: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet()
    ): List<LaunchCandidate> {
        val routes = resolveCandidateRoutes(
            profile = profile,
            settings = settings,
            networkKey = networkKey,
            allowCrossRouteFallback = allowCrossRouteFallback,
            excludedRoutesOnFailover = excludedRoutesOnFailover
        )
        val supportsMasqueCarrier = profile.aetherProtocol in setOf(
            AetherProtocol.MASQUE,
            AetherProtocol.WARP_IN_MASQUE,
            AetherProtocol.MASQUE_IN_MASQUE
        )
        val isMasqueFamily = supportsMasqueCarrier

        val carrierKey = "$networkKey:${profile.aetherProtocol.name}"
        val cachedCarrier = settings.bestCarrierPerNetwork[carrierKey]
        val preferredProfile = if (supportsMasqueCarrier &&
            profile.customEndpoint.isBlank() &&
            cachedCarrier != null
        ) {
            profile.copy(
                masqueOverH2 = cachedCarrier.masqueOverH2,
                tlsFragment = cachedCarrier.tlsFragment
            )
        } else {
            profile
        }

        val turboTimeoutMs = if (isMasqueFamily) 35_000L else 28_000L
        val out = mutableListOf<LaunchCandidate>()

        for ((idx, route) in routes.withIndex()) {
            val usesAether = route != RouteChain.PSIPHON_ONLY && route != RouteChain.TOR_ONLY
            val isChainSlow = route in setOf(
                RouteChain.PSIPHON_ONLY,
                RouteChain.AETHER_PSIPHON,
                RouteChain.TOR_ONLY,
                RouteChain.AETHER_TOR
            )

            if (idx == 0 && usesAether && profile.customEndpoint.isBlank()) {
                // Primary slot handled by executeHedgedAetherRace; keep deep-scan fallback here if scanLevel > 1
                if (profile.scanLevel > 1) {
                    out.add(
                        LaunchCandidate(
                            route = route,
                            profileOverride = preferredProfile,
                            forceQuickReconnect = false,
                            scanLevelOverride = profile.scanLevel,
                            labelSuffix = if (profile.scanLevel >= 3) " (Thorough)" else " (Balanced)"
                        )
                    )
                }
            } else {
                out.add(
                    LaunchCandidate(
                        route = route,
                        profileOverride = preferredProfile,
                        forceQuickReconnect = false,
                        scanLevelOverride = if (usesAether) 1 else null
                    )
                )
            }

            if (usesAether && supportsMasqueCarrier && (profile.routeChain == RouteChain.SMART_AUTO || routes.size == 1)) {
                val alt = if (!preferredProfile.masqueOverH2) {
                    preferredProfile.copy(masqueOverH2 = true, tlsFragment = true)
                } else {
                    preferredProfile.copy(masqueOverH2 = false, tlsFragment = false)
                }
                val suffix = if (alt.masqueOverH2) " (H2+Frag)" else " (H3)"
                out.add(
                    LaunchCandidate(
                        route = route,
                        profileOverride = alt,
                        forceQuickReconnect = false,
                        scanLevelOverride = 1,
                        readinessTimeoutOverrideMs = if (isChainSlow) null else turboTimeoutMs,
                        labelSuffix = suffix
                    )
                )
            }
        }
        return out
    }

    private sealed class PsiphonRegionResolution {
        data class Fixed(
            val profile: VpnProfile,
            val winner: CountryTestResult? = null
        ) : PsiphonRegionResolution()

        data object Cancelled : PsiphonRegionResolution()
    }

    private suspend fun resolvePsiphonAutoRegionIfNeeded(
        route: RouteChain,
        profile: VpnProfile,
        networkKey: String,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit
    ): PsiphonRegionResolution {
        val tester = autoCountryTester ?: return PsiphonRegionResolution.Fixed(profile)
        val usesPsiphon = route == RouteChain.AETHER_PSIPHON || route == RouteChain.PSIPHON_ONLY
        if (!usesPsiphon || !profile.psiphonRegion.trim().equals("AUTO", ignoreCase = true)) {
            return PsiphonRegionResolution.Fixed(profile)
        }
        if (isCancelled()) return PsiphonRegionResolution.Cancelled

        val cached = tester.getCachedWinner(networkKey, profile.id)
        if (cached != null) {
            LogRepository.i("CountryTest", "Reusing cached country winner=${cached.winnerCode} (<6h)")
            return PsiphonRegionResolution.Fixed(
                profile = profile.copy(psiphonRegion = cached.winnerCode),
                winner = cached.winnerResult
            )
        }

        onProbeProgress("Testing exit countries for best speed...")
        return when (
            val outcome = tester.testCountries(
                profile = profile,
                networkKey = networkKey,
                isExternalCancelled = isCancelled,
                onProgress = { done, total, _ ->
                    onProbeProgress("Testing country speed ($done/$total)...")
                }
            )
        ) {
            is AutoCountryTestOutcome.Winner -> {
                PsiphonRegionResolution.Fixed(
                    profile = profile.copy(psiphonRegion = outcome.result.code),
                    winner = outcome.result
                )
            }
            AutoCountryTestOutcome.Skipped,
            AutoCountryTestOutcome.AllFailed -> {
                PsiphonRegionResolution.Fixed(
                    profile = profile.copy(psiphonRegion = "AUTO"),
                    winner = null
                )
            }
            AutoCountryTestOutcome.Cancelled -> PsiphonRegionResolution.Cancelled
        }
    }

    suspend fun startCoreAndProbe(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean = true,
        allowCrossRouteFallback: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet()
    ): CoreProbeOutcome {
        val startOverallMs = elapsedMsProvider()

        val resolution = resolvePsiphonAutoRegionIfNeeded(
            route = profile.routeChain,
            profile = profile,
            networkKey = networkKey,
            isCancelled = isCancelled,
            onProbeProgress = onProbeProgress
        )
        if (resolution is PsiphonRegionResolution.Cancelled) {
            return CoreProbeOutcome.Failure(
                dropReason = DropReason.USER_DISCONNECTED,
                errorMessage = "Connection cancelled",
                suggestedFix = SuggestedFixAction.NONE
            )
        }
        val fixedResolution = resolution as PsiphonRegionResolution.Fixed
        val resolvedProfile = fixedResolution.profile
        val upfrontWinner = fixedResolution.winner

        val compiledGeo = geoRepo?.compileRulesForProfile(
            profile = resolvedProfile,
            settings = settings,
            effectiveRoute = resolvedProfile.routeChain,
            connectInProgress = true
        ) ?: GeoDatParser.CompiledProfileGeoRules()
        if (compiledGeo.directRules.isNotEmpty() || compiledGeo.blockRules.isNotEmpty()) {
            LogRepository.i(
                "GeoResources",
                "Compiled geo rules: direct=${compiledGeo.directRules.size}, block=${compiledGeo.blockRules.size}"
            )
        }

        if (resolvedProfile.routeChain == RouteChain.SMART_AUTO) {
            val backend = createRealSmartAutoBackend(
                coreManager = coreManager,
                settings = settings,
                compiledGeo = compiledGeo,
                useFreshScan = useFreshScan,
                networkKey = networkKey,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress
            )
            return executeSmartAuto(
                backend = backend,
                settings = settings,
                profile = resolvedProfile,
                networkKey = networkKey,
                useFreshScan = useFreshScan,
                compiledGeo = compiledGeo,
                startOverallMs = startOverallMs,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
                excludedRoutesOnFailover = excludedRoutesOnFailover
            )
        }

        return executeSequentialSingleRoute(
            coreManager = coreManager,
            settings = settings,
            profile = resolvedProfile,
            networkKey = networkKey,
            useFreshScan = useFreshScan,
            compiledGeo = compiledGeo,
            startOverallMs = startOverallMs,
            isCancelled = isCancelled,
            onProbeProgress = onProbeProgress,
            verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
            allowCrossRouteFallback = allowCrossRouteFallback,
            excludedRoutesOnFailover = excludedRoutesOnFailover,
            upfrontAutoWinner = upfrontWinner
        )
    }

    private fun createRealSmartAutoBackend(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        useFreshScan: Boolean,
        networkKey: String,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit
    ): SmartAutoBackend {
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val mainWorkDir = coreManager.workDir()
        val cacheState = settings.networkCacheFailureStates[networkKey]

        return object : SmartAutoBackend {
            override val nativeDir: File = nativeDir
            override val workDir: File = mainWorkDir

            override fun hasPsiphonBinary(): Boolean = File(nativeDir, "libpsiphon.so").canExecute()
            override fun hasTorBinary(): Boolean = File(nativeDir, "liblyrebird.so").canExecute()

            override suspend fun stopAll(killOrphans: Boolean) {
                coreManager.stopAll(killOrphans = killOrphans)
            }

            override suspend fun runHedgedFastPath(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                canTryCached: Boolean,
                skipReasonTag: String,
                savedEndpoint: String?,
                adaptiveValidateSecs: Int,
                verifyHttpsAfterCoreStart: Boolean
            ): HedgedRaceSummary? {
                val usesAether = candidate.route == RouteChain.AETHER ||
                    candidate.route == RouteChain.AETHER_PSIPHON ||
                    candidate.route == RouteChain.AETHER_TOR
                if (!usesAether) return null

                val regionRes = resolvePsiphonAutoRegionIfNeeded(
                    route = candidate.route,
                    profile = profile,
                    networkKey = networkKey,
                    isCancelled = isCancelled,
                    onProbeProgress = onProbeProgress
                )
                if (regionRes is PsiphonRegionResolution.Cancelled) {
                    return HedgedRaceSummary(
                        outcome = RaceAttemptResult.Failed(
                            reason = "Connection cancelled",
                            dropReason = DropReason.USER_DISCONNECTED,
                            suggestedFix = SuggestedFixAction.NONE,
                            atMs = elapsedMsProvider(),
                            scanMs = 0L,
                            validationMs = 0L
                        ),
                        cachedStatus = skipReasonTag,
                        hedgeStatus = "no",
                        cachedFailed = false,
                        validationTimedOut = false,
                        scanMs = 0L,
                        validationMs = 0L,
                        winnerSource = "cancelled"
                    )
                }
                val fixedRegion = regionRes as PsiphonRegionResolution.Fixed
                val effectiveProfile = fixedRegion.profile
                val candidateProfile = effectiveProfile.copy(
                    aetherProtocol = candidate.protocol,
                    masqueOverH2 = candidate.masqueOverH2,
                    tlsFragment = candidate.tlsFragment
                )
                val candidateGeo = if (candidate.route == effectiveProfile.routeChain) {
                    compiledGeo
                } else {
                    geoRepo?.compileRulesForProfile(
                        profile = candidateProfile,
                        settings = settings,
                        effectiveRoute = candidate.route,
                        connectInProgress = true
                    ) ?: compiledGeo
                }
                val driver = buildRealAetherDriver(
                    coreManager = coreManager,
                    settings = settings,
                    candidate = candidate,
                    profile = effectiveProfile,
                    compiledGeo = candidateGeo,
                    endpointOverride = savedEndpoint,
                    verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
                    isCancelled = isCancelled
                )
                val summary = executeHedgedAetherRace(
                    driver = driver,
                    canTryCached = canTryCached,
                    skipReasonTag = skipReasonTag,
                    adaptiveValidateSecs = adaptiveValidateSecs,
                    isCancelled = isCancelled,
                    onProbeProgress = onProbeProgress
                )
                val out = summary.outcome
                return if (out is RaceAttemptResult.Ready && (fixedRegion.winner != null || candidate.route == RouteChain.AETHER_PSIPHON)) {
                    summary.copy(
                        outcome = out.copy(
                            success = out.success.copy(
                                resolvedPsiphonRegion = effectiveProfile.psiphonRegion.takeIf { it.isNotBlank() },
                                autoCountryWinner = fixedRegion.winner
                            )
                        )
                    )
                } else {
                    summary
                }
            }

            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                endpointOverride: String?,
                scanLevelOverride: Int?,
                readinessTimeoutOverrideMs: Long?,
                verifyHttpsAfterCoreStart: Boolean
            ): SmartCandidateResult {
                if (isCancelled()) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED)
                }

                val regionRes = resolvePsiphonAutoRegionIfNeeded(
                    route = candidate.route,
                    profile = profile,
                    networkKey = networkKey,
                    isCancelled = isCancelled,
                    onProbeProgress = onProbeProgress
                )
                if (regionRes is PsiphonRegionResolution.Cancelled) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED)
                }
                val fixedRegion = regionRes as PsiphonRegionResolution.Fixed
                val effectiveProfile = fixedRegion.profile

                val candidateProfile = effectiveProfile.copy(
                    aetherProtocol = candidate.protocol,
                    masqueOverH2 = candidate.masqueOverH2,
                    tlsFragment = candidate.tlsFragment
                )

                val candidateGeo = if (candidate.route == effectiveProfile.routeChain) {
                    compiledGeo
                } else {
                    geoRepo?.compileRulesForProfile(
                        profile = candidateProfile,
                        settings = settings,
                        effectiveRoute = candidate.route,
                        connectInProgress = true
                    ) ?: compiledGeo
                }

                val adaptiveValidateSecs = computeAdaptiveValidateSecs(cacheState, candidateProfile.validateSecs)
                val planResult = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = mainWorkDir,
                    profile = candidateProfile,
                    settings = settings,
                    resolvedRoute = candidate.route,
                    useFreshScan = useFreshScan && !useQuickCache,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = coreManager.psiphonSlot,
                    extraCompiledDirectRules = candidateGeo.directRules,
                    extraCompiledBlockRules = candidateGeo.blockRules,
                    forceQuickReconnect = if (endpointOverride != null) false else useQuickCache,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride,
                    readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                    validateSecsOverride = adaptiveValidateSecs
                )
                if (planResult.isFailure) {
                    return SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = planResult.exceptionOrNull()?.message ?: "Invalid configuration",
                        dropReason = DropReason.INVALID_CONFIG,
                        suggestedFix = SuggestedFixAction.APPLY_SAFE_FIX
                    )
                }

                val plan = planResult.getOrThrow()
                val startMs = elapsedMsProvider()
                val isSlowRoute = candidate.route in setOf(
                    RouteChain.PSIPHON_ONLY,
                    RouteChain.AETHER_PSIPHON,
                    RouteChain.TOR_ONLY,
                    RouteChain.AETHER_TOR
                )
                val probeTimeoutMs = if (isSlowRoute) 20_000L else 6_500L

                return when (
                    val res = coreManager.startPlan(
                        plan = plan,
                        bindHost = bindHost,
                        cleanupOrphans = true,
                        debugConnections = settings.debugConnections
                    )
                ) {
                    is CoreStartResult.Ready -> {
                        val coreElapsed = (elapsedMsProvider() - startMs).coerceAtLeast(1L)
                        LogRepository.i("Timing", "Core ready (${candidate.label}) in ${coreElapsed}ms")
                        var pingMs: Int? = null
                        if (verifyHttpsAfterCoreStart) {
                            val check = diagnostics.verifyRealHttpsConnectivity(res.socksPort, plan.sessionAuth, probeTimeoutMs)
                            if (check.isFailure) {
                                val msg = check.exceptionOrNull()?.message ?: "HTTPS verification failed for ${candidate.label}"
                                runCatching { coreManager.stopAll(killOrphans = true) }
                                return SmartCandidateResult.Failed(candidate, msg)
                            }
                            pingMs = check.getOrNull()
                        }
                        SmartCandidateResult.Success(
                            candidate = candidate,
                            route = candidate.route,
                            plan = plan,
                            socksPort = res.socksPort,
                            httpPort = res.httpPort,
                            auth = plan.sessionAuth,
                            detectedEndpoint = endpointOverride ?: res.detectedEndpoint,
                            connectElapsedMs = coreElapsed,
                            pingMs = pingMs,
                            usedSavedEndpoint = endpointOverride != null,
                            usedQuickCache = useQuickCache,
                            resolvedPsiphonRegion = effectiveProfile.psiphonRegion.takeIf { it.isNotBlank() },
                            autoCountryWinner = fixedRegion.winner
                        )
                    }
                    is CoreStartResult.FailFast -> {
                        SmartCandidateResult.Failed(candidate, res.reason)
                    }
                    is CoreStartResult.MissingBinary -> SmartCandidateResult.MissingBinary(res.binaryName, res.expectedPath)
                    is CoreStartResult.PortConflict -> SmartCandidateResult.PortConflict(res.port)
                    is CoreStartResult.Failed -> SmartCandidateResult.Failed(candidate, res.reason)
                }
            }
        }
    }

    internal suspend fun executeSmartAuto(
        backend: SmartAutoBackend,
        settings: AppSettings,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        startOverallMs: Long,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean = true,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet()
    ): CoreProbeOutcome {
        val nowMs = nowMsProvider()
        val hasPsiphon = backend.hasPsiphonBinary()
        val hasTor = backend.hasTorBinary()
        val pool = SmartAutoScorer.buildCandidatePool(profile, hasPsiphon = hasPsiphon, hasTor = hasTor)
        var networkScores = settings.smartAutoScores[networkKey].orEmpty()
        val rankedRaw = SmartAutoScorer.rankCandidates(pool, networkScores, nowMs)
        val ranked = if (excludedRoutesOnFailover.isEmpty()) {
            rankedRaw
        } else {
            rankedRaw.filterNot { it.route in excludedRoutesOnFailover } +
                rankedRaw.filter { it.route in excludedRoutesOnFailover }
        }

        val cacheState = settings.networkCacheFailureStates[networkKey] ?: NetworkCacheFailureState()
        val inTurboFirstWindow = cacheState.consecutiveFailures >= 2 && nowMs < cacheState.turboFirstUntilMs
        val adaptiveValidateSecs = computeAdaptiveValidateSecs(cacheState, profile.validateSecs)

        val canTrustQuickCache = !useFreshScan &&
            !inTurboFirstWindow &&
            excludedRoutesOnFailover.isEmpty() &&
            profile.customEndpoint.isBlank() &&
            settings.preferLastGoodGateway &&
            !settings.lastConnectFailed &&
            settings.lastSuccessfulNetworkKey == networkKey

        val bestFast = SmartAutoScorer.selectBestNonDemotedFastCandidate(ranked, networkScores, nowMs)
            ?.takeIf { it.route !in excludedRoutesOnFailover }
            ?: if (!useFreshScan && excludedRoutesOnFailover.isEmpty() && profile.customEndpoint.isBlank()) {
                ranked.firstOrNull {
                    it.route != RouteChain.TOR_ONLY &&
                        it.route != RouteChain.AETHER_TOR &&
                        it.route !in excludedRoutesOnFailover
                }
            } else null

        val alternativesTried = mutableListOf<String>()
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
        var updatedCacheState = cacheState

        // 1. Hedged fast path for the primary SmartAuto candidate when backed by Aether (or legacy single-step mock).
        if (bestFast != null && (canTrustQuickCache || inTurboFirstWindow)) {
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }
            onProbeProgress(
                if (inTurboFirstWindow) "Turbo-first: ${bestFast.label}…"
                else "Fast path: ${bestFast.label}…"
            )
            val stored = networkScores.firstOrNull { bestFast.matches(it) }
            val usableSavedEndpoint = canTrustQuickCache &&
                settings.lastKnownGoodEndpoint.isNotBlank() &&
                settings.lastKnownGoodEndpointProtocol == bestFast.protocol &&
                settings.lastKnownGoodEndpointNetworkKey == networkKey
            val skipTag = when {
                inTurboFirstWindow -> "skipped(turbo-20m)"
                useFreshScan -> "skipped(fresh)"
                else -> "skipped"
            }

            val hedgedRace = backend.runHedgedFastPath(
                candidate = bestFast,
                profile = profile,
                canTryCached = canTrustQuickCache,
                skipReasonTag = skipTag,
                savedEndpoint = settings.lastKnownGoodEndpoint.takeIf { usableSavedEndpoint },
                adaptiveValidateSecs = adaptiveValidateSecs,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
            )

            if (hedgedRace != null) {
                when (val out = hedgedRace.outcome) {
                    is RaceAttemptResult.Ready -> {
                        val elapsedSec = String.format(Locale.US, "%.1f", out.success.connectElapsedMs / 1000.0)
                        updatedCacheState = nextNetworkCacheFailureState(
                            previous = cacheState,
                            cachedSucceededWithoutHedge = out.kind == HedgedAttemptKind.CACHED,
                            cachedFailed = hedgedRace.cachedFailed,
                            validationDurationMs = hedgedRace.validationMs,
                            validationTimedOut = hedgedRace.validationTimedOut,
                            nowMs = nowMs
                        )
                        networkScores = SmartAutoScorer.recordSuccess(
                            existing = networkScores,
                            candidate = bestFast,
                            connectTimeMs = out.success.connectElapsedMs,
                            probeLatencyMs = out.success.pingMs ?: 120,
                            nowMs = nowMs
                        )
                        val scoreVal = SmartAutoScorer.computeScore(
                            networkScores.firstOrNull { bestFast.matches(it) },
                            nowMs
                        )
                        val why = SmartAutoScorer.formatDecisionReason(
                            winner = bestFast,
                            modeLabel = "${hedgedRace.winnerSource} ${elapsedSec}s",
                            score = scoreVal,
                            alternativesTried = alternativesTried
                        )
                        return finalizeSuccess(
                            result = out.success,
                            profile = profile,
                            networkKey = networkKey,
                            updatedNetworkScores = networkScores,
                            updatedCacheState = updatedCacheState,
                            compiledGeo = compiledGeo,
                            smartAutoDecisionReason = why,
                            smartAutoScore = scoreVal,
                            startOverallMs = startOverallMs,
                            cachedStatus = hedgedRace.cachedStatus,
                            hedgeStatus = hedgedRace.hedgeStatus,
                            scanMs = hedgedRace.scanMs,
                            validationMs = hedgedRace.validationMs,
                            winnerSource = hedgedRace.winnerSource
                        )
                    }
                    is RaceAttemptResult.MissingBinary -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.MISSING_BINARY,
                            errorMessage = "Native binary missing: ${out.binaryName} (${out.expectedPath}). Build native libs with scripts/build-native.sh.",
                            suggestedFix = SuggestedFixAction.NONE
                        )
                    }
                    is RaceAttemptResult.PortConflict -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.PORT_CONFLICT,
                            errorMessage = "Local port ${out.port} is already bound by another app.",
                            suggestedFix = SuggestedFixAction.RESET_PORTS
                        )
                    }
                    is RaceAttemptResult.FailFast -> {
                        lastError = out.reason
                        updatedCacheState = nextNetworkCacheFailureState(
                            previous = cacheState,
                            cachedSucceededWithoutHedge = false,
                            cachedFailed = true,
                            validationDurationMs = hedgedRace.validationMs,
                            validationTimedOut = false,
                            nowMs = nowMs
                        )
                        alternativesTried += "${bestFast.label} (${hedgedRace.cachedStatus})"
                        networkScores = SmartAutoScorer.recordFailure(networkScores, bestFast, nowMs)
                        backend.stopAll(killOrphans = true)
                    }
                    is RaceAttemptResult.Failed -> {
                        lastError = out.reason
                        lastDropReason = out.dropReason
                        lastSuggestedFix = out.suggestedFix
                        updatedCacheState = nextNetworkCacheFailureState(
                            previous = cacheState,
                            cachedSucceededWithoutHedge = false,
                            cachedFailed = hedgedRace.cachedFailed || canTrustQuickCache,
                            validationDurationMs = hedgedRace.validationMs,
                            validationTimedOut = hedgedRace.validationTimedOut,
                            nowMs = nowMs
                        )
                        alternativesTried += "${bestFast.label} (${hedgedRace.cachedStatus})"
                        networkScores = SmartAutoScorer.recordFailure(networkScores, bestFast, nowMs)
                        backend.stopAll(killOrphans = true)
                    }
                }
            } else {
                val fastTimeout = if (bestFast.route in setOf(RouteChain.PSIPHON_ONLY, RouteChain.AETHER_PSIPHON)) {
                    30_000L
                } else {
                    AetherCommandBuilder.FAST_CACHE_READINESS_MS
                }
                val fastScanLevel = if (bestFast.route == RouteChain.AETHER || bestFast.route == RouteChain.AETHER_PSIPHON) 1 else null

                when (
                    val fastRes = backend.runCandidate(
                        candidate = bestFast,
                        profile = profile,
                        useQuickCache = !usableSavedEndpoint,
                        endpointOverride = settings.lastKnownGoodEndpoint.takeIf { usableSavedEndpoint },
                        scanLevelOverride = fastScanLevel,
                        readinessTimeoutOverrideMs = fastTimeout,
                        verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
                    )
                ) {
                    is SmartCandidateResult.Success -> {
                        val elapsedSec = String.format(Locale.US, "%.1f", fastRes.connectElapsedMs / 1000.0)
                        if (SmartAutoScorer.isDegraded(fastRes.pingMs, stored, nowMs)) {
                            LogRepository.i(
                                "SmartAuto",
                                "Fast path ${bestFast.label} succeeded with higher latency (${fastRes.pingMs}ms); keeping active tunnel"
                            )
                        }
                        networkScores = SmartAutoScorer.recordSuccess(
                            existing = networkScores,
                            candidate = bestFast,
                            connectTimeMs = fastRes.connectElapsedMs,
                            probeLatencyMs = fastRes.pingMs ?: 120,
                            nowMs = nowMs
                        )
                        val scoreVal = SmartAutoScorer.computeScore(
                            networkScores.firstOrNull { bestFast.matches(it) },
                            nowMs
                        )
                        val why = SmartAutoScorer.formatDecisionReason(
                            winner = bestFast,
                            modeLabel = "cached ${elapsedSec}s",
                            score = scoreVal,
                            alternativesTried = alternativesTried
                        )
                        return finalizeSuccess(
                            result = fastRes,
                            profile = profile,
                            networkKey = networkKey,
                            updatedNetworkScores = networkScores,
                            updatedCacheState = cacheState.copy(consecutiveFailures = 0, turboFirstUntilMs = 0L),
                            compiledGeo = compiledGeo,
                            smartAutoDecisionReason = why,
                            smartAutoScore = scoreVal,
                            startOverallMs = startOverallMs,
                            cachedStatus = "${fastRes.connectElapsedMs}ms",
                            hedgeStatus = "no",
                            scanMs = fastRes.connectElapsedMs,
                            validationMs = 0L,
                            winnerSource = "cached"
                        )
                    }
                    is SmartCandidateResult.MissingBinary -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.MISSING_BINARY,
                            errorMessage = "Native binary missing: ${fastRes.binaryName} (${fastRes.expectedPath}). Build native libs with scripts/build-native.sh.",
                            suggestedFix = SuggestedFixAction.NONE
                        )
                    }
                    is SmartCandidateResult.PortConflict -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.PORT_CONFLICT,
                            errorMessage = "Local port ${fastRes.port} is already bound by another app.",
                            suggestedFix = SuggestedFixAction.RESET_PORTS
                        )
                    }
                    is SmartCandidateResult.Failed -> {
                        lastError = fastRes.reason
                        lastDropReason = fastRes.dropReason
                        lastSuggestedFix = fastRes.suggestedFix
                        alternativesTried += "${bestFast.label} (cached failed)"
                        networkScores = SmartAutoScorer.recordFailure(networkScores, bestFast, nowMs)
                        backend.stopAll(killOrphans = true)
                        LogRepository.w("SmartAuto", "Fast path ${bestFast.label} failed (${fastRes.reason}); trying sequential fallbacks")
                    }
                }
            }
        }

        // 2. Sequential fallback in ranked order (non-Tor first, Tor last resort).
        val nonTorCandidates = ranked.filter {
            it.route != RouteChain.TOR_ONLY && it.route != RouteChain.AETHER_TOR
        }
        val torFallbacks = SmartAutoScorer.selectTorFallbacks(ranked)
        val sequentialQueue = nonTorCandidates + torFallbacks

        for (candidate in sequentialQueue) {
            val isTor = candidate.route == RouteChain.TOR_ONLY || candidate.route == RouteChain.AETHER_TOR
            val usesAether = candidate.route == RouteChain.AETHER || candidate.route == RouteChain.AETHER_PSIPHON
            val scanLevelsToTry: List<Int?> = if (usesAether && profile.scanLevel > 1) {
                listOf(1, profile.scanLevel)
            } else if (usesAether) {
                listOf(1)
            } else {
                listOf(null)
            }

            var candidateFailed = false
            for (scanLvl in scanLevelsToTry) {
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                }
                val progressLabel = when {
                    isTor -> "Fallback: ${candidate.label}…"
                    scanLvl != null && scanLvl > 1 -> "Deep scan ($scanLvl): ${candidate.label}…"
                    else -> "Testing: ${candidate.label}…"
                }
                onProbeProgress(progressLabel)

                when (
                    val seqRes = backend.runCandidate(
                        candidate = candidate,
                        profile = profile,
                        useQuickCache = false,
                        endpointOverride = null,
                        scanLevelOverride = scanLvl,
                        readinessTimeoutOverrideMs = null,
                        verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
                    )
                ) {
                    is SmartCandidateResult.Success -> {
                        val elapsedSec = String.format(Locale.US, "%.1f", seqRes.connectElapsedMs / 1000.0)
                        networkScores = SmartAutoScorer.recordSuccess(
                            existing = networkScores,
                            candidate = candidate,
                            connectTimeMs = seqRes.connectElapsedMs,
                            probeLatencyMs = seqRes.pingMs ?: 200,
                            nowMs = nowMs
                        )
                        val scoreVal = SmartAutoScorer.computeScore(
                            networkScores.firstOrNull { candidate.matches(it) },
                            nowMs
                        )
                        val modeTag = if (isTor) "fallback ${elapsedSec}s" else "sequential ${elapsedSec}s"
                        val why = SmartAutoScorer.formatDecisionReason(
                            winner = candidate,
                            modeLabel = modeTag,
                            score = scoreVal,
                            alternativesTried = alternativesTried
                        )
                        return finalizeSuccess(
                            result = seqRes,
                            profile = profile,
                            networkKey = networkKey,
                            updatedNetworkScores = networkScores,
                            updatedCacheState = updatedCacheState,
                            compiledGeo = compiledGeo,
                            smartAutoDecisionReason = why,
                            smartAutoScore = scoreVal,
                            startOverallMs = startOverallMs,
                            cachedStatus = if (alternativesTried.isNotEmpty()) "failed" else "skipped",
                            hedgeStatus = "no",
                            scanMs = seqRes.connectElapsedMs,
                            validationMs = 0L,
                            winnerSource = if (isTor) "fallback" else "scan"
                        )
                    }
                    is SmartCandidateResult.MissingBinary -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.MISSING_BINARY,
                            errorMessage = "Native binary missing: ${seqRes.binaryName} (${seqRes.expectedPath}). Build native libs with scripts/build-native.sh.",
                            suggestedFix = SuggestedFixAction.NONE
                        )
                    }
                    is SmartCandidateResult.PortConflict -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.PORT_CONFLICT,
                            errorMessage = "Local port ${seqRes.port} is already bound by another app.",
                            suggestedFix = SuggestedFixAction.RESET_PORTS
                        )
                    }
                    is SmartCandidateResult.Failed -> {
                        lastError = seqRes.reason
                        lastDropReason = seqRes.dropReason
                        lastSuggestedFix = seqRes.suggestedFix
                        candidateFailed = true
                        backend.stopAll(killOrphans = true)
                    }
                }
            }
            if (candidateFailed) {
                alternativesTried += "${candidate.label} (failed)"
                networkScores = SmartAutoScorer.recordFailure(networkScores, candidate, nowMs)
            }
        }

        val redactedError = InputValidators.redactSensitiveForLog(lastError)
        runCatching {
            settingsRepo.updateSettings { s ->
                s.copy(
                    lastConnectFailed = true,
                    lastKnownGoodEndpoint = "",
                    lastKnownGoodEndpointSavedAtMs = 0L,
                    lastConnectError = redactedError,
                    smartAutoScores = s.smartAutoScores + (networkKey to networkScores),
                    networkCacheFailureStates = s.networkCacheFailureStates + (networkKey to updatedCacheState)
                )
            }
        }
        return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
    }

    private suspend fun finalizeSuccess(
        result: SmartCandidateResult.Success,
        profile: VpnProfile,
        networkKey: String,
        updatedNetworkScores: List<SmartAutoRouteScore>,
        updatedCacheState: NetworkCacheFailureState,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        smartAutoDecisionReason: String,
        smartAutoScore: Double,
        startOverallMs: Long,
        cachedStatus: String,
        hedgeStatus: String,
        scanMs: Long,
        validationMs: Long,
        winnerSource: String
    ): CoreProbeOutcome.Ready {
        val totalCorePhaseMs = (elapsedMsProvider() - startOverallMs).coerceAtLeast(0L)
        LogRepository.i("SmartAuto", smartAutoDecisionReason)
        LogRepository.i("Timing", "Total core+probe phase completed in ${totalCorePhaseMs}ms")

        val nowEpochMs = nowMsProvider()
        val candidateProfile = profile.copy(
            aetherProtocol = result.candidate.protocol,
            masqueOverH2 = result.candidate.masqueOverH2,
            tlsFragment = result.candidate.tlsFragment
        )
        val carrierKey = "$networkKey:${candidateProfile.aetherProtocol.name}"
        val activeEp = result.detectedEndpoint
        val carrierDesc = describeCarrier(result.route, candidateProfile)

        var latestSettings = AppSettings()
        settingsRepo.updateSettings { s ->
            s.copy(
                bestRoutePerNetwork = s.bestRoutePerNetwork + (networkKey to result.route),
                bestCarrierPerNetwork = s.bestCarrierPerNetwork + (
                    carrierKey to CarrierHint(
                        masqueOverH2 = candidateProfile.masqueOverH2,
                        tlsFragment = candidateProfile.tlsFragment
                    )
                ),
                smartAutoScores = s.smartAutoScores + (networkKey to updatedNetworkScores),
                networkCacheFailureStates = s.networkCacheFailureStates + (networkKey to updatedCacheState),
                lastSmartAutoDecisionReason = smartAutoDecisionReason,
                lastKnownGoodEndpoint = activeEp ?: s.lastKnownGoodEndpoint,
                lastKnownGoodEndpointProtocol = if (activeEp != null) candidateProfile.aetherProtocol else s.lastKnownGoodEndpointProtocol,
                lastKnownGoodEndpointNetworkKey = if (activeEp != null) networkKey else s.lastKnownGoodEndpointNetworkKey,
                lastKnownGoodEndpointSavedAtMs = if (activeEp != null) nowEpochMs else s.lastKnownGoodEndpointSavedAtMs,
                lastSuccessfulNetworkKey = networkKey,
                lastConnectFailed = false,
                lastConnectError = "",
                lastCoreReadyMs = result.connectElapsedMs
            ).also { latestSettings = it }
        }

        val winningCompiledGeo = if (result.route == profile.routeChain) {
            compiledGeo
        } else {
            geoRepo?.compileRulesForProfile(
                profile = candidateProfile,
                settings = latestSettings,
                effectiveRoute = result.route,
                connectInProgress = true
            ) ?: compiledGeo
        }

        return CoreProbeOutcome.Ready(
            route = result.route,
            plan = result.plan,
            socksPort = result.socksPort,
            httpPort = result.httpPort,
            auth = result.auth,
            initialPingMs = result.pingMs,
            compiledGeoRules = winningCompiledGeo,
            carrierLabel = carrierDesc,
            usedSavedEndpoint = result.usedSavedEndpoint,
            usedQuickCache = result.usedQuickCache,
            winningCandidate = result.candidate.label,
            smartAutoDecisionReason = smartAutoDecisionReason,
            smartAutoScore = smartAutoScore,
            cachedStatus = cachedStatus,
            hedgeStatus = hedgeStatus,
            scanMs = scanMs,
            validationMs = validationMs,
            winnerLabel = "${result.route.name}/$carrierDesc/$winnerSource",
            resolvedPsiphonRegion = result.resolvedPsiphonRegion ?: profile.psiphonRegion.takeIf { it.isNotBlank() },
            autoCountryWinner = result.autoCountryWinner
        )
    }

    private suspend fun executeSequentialSingleRoute(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        startOverallMs: Long,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean,
        allowCrossRouteFallback: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet(),
        upfrontAutoWinner: CountryTestResult? = null
    ): CoreProbeOutcome {
        val routes = resolveCandidateRoutes(
            profile = profile,
            settings = settings,
            networkKey = networkKey,
            allowCrossRouteFallback = allowCrossRouteFallback,
            excludedRoutesOnFailover = excludedRoutesOnFailover
        )
        val nowMs = nowMsProvider()
        val primaryRoute = routes.first()
        val primaryUsesAether = primaryRoute != RouteChain.PSIPHON_ONLY && primaryRoute != RouteChain.TOR_ONLY
        val cacheState = settings.networkCacheFailureStates[networkKey] ?: NetworkCacheFailureState()
        val inTurboFirstWindow = cacheState.consecutiveFailures >= 2 && nowMs < cacheState.turboFirstUntilMs
        val adaptiveValidateSecs = computeAdaptiveValidateSecs(cacheState, profile.validateSecs)

        val canTrustQuickCache = !useFreshScan &&
            !inTurboFirstWindow &&
            excludedRoutesOnFailover.isEmpty() &&
            profile.customEndpoint.isBlank() &&
            settings.preferLastGoodGateway &&
            !settings.lastConnectFailed &&
            settings.lastSuccessfulNetworkKey == networkKey

        var updatedCacheState = cacheState
        var lastError = "Failed to establish tunnel core"
        var dropReason = DropReason.CORE_EXITED
        var suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
        var primaryCachedStatus = "skipped"
        var primaryHedgeStatus = "no"

        // 1. Primary hedged Aether execution for AETHER, AETHER_PSIPHON, and AETHER_TOR.
        if (primaryUsesAether) {
            val carrierKey = "$networkKey:${profile.aetherProtocol.name}"
            val cachedCarrier = settings.bestCarrierPerNetwork[carrierKey]
            val supportsMasqueCarrier = profile.aetherProtocol in setOf(
                AetherProtocol.MASQUE,
                AetherProtocol.WARP_IN_MASQUE,
                AetherProtocol.MASQUE_IN_MASQUE
            )
            val preferredProfile = if (supportsMasqueCarrier && profile.customEndpoint.isBlank() && cachedCarrier != null) {
                profile.copy(
                    masqueOverH2 = cachedCarrier.masqueOverH2,
                    tlsFragment = cachedCarrier.tlsFragment
                )
            } else profile

            val primaryCandidate = SmartAutoCandidate(
                route = primaryRoute,
                protocol = preferredProfile.aetherProtocol,
                masqueOverH2 = preferredProfile.masqueOverH2,
                tlsFragment = preferredProfile.tlsFragment
            )
            val usableSavedEndpoint = canTrustQuickCache &&
                settings.lastKnownGoodEndpoint.isNotBlank() &&
                settings.lastKnownGoodEndpointProtocol == preferredProfile.aetherProtocol &&
                settings.lastKnownGoodEndpointNetworkKey == networkKey

            val skipTag = when {
                useFreshScan -> "skipped(fresh)"
                inTurboFirstWindow -> "skipped(turbo-20m)"
                profile.customEndpoint.isNotBlank() -> "skipped(custom)"
                else -> "skipped"
            }

            val routeCompiledGeo = if (primaryRoute == profile.routeChain) {
                compiledGeo
            } else {
                geoRepo?.compileRulesForProfile(
                    profile = preferredProfile,
                    settings = settings,
                    effectiveRoute = primaryRoute,
                    connectInProgress = true
                ) ?: compiledGeo
            }

            val driver = buildRealAetherDriver(
                coreManager = coreManager,
                settings = settings,
                candidate = primaryCandidate,
                profile = preferredProfile,
                compiledGeo = routeCompiledGeo,
                endpointOverride = settings.lastKnownGoodEndpoint.takeIf { usableSavedEndpoint },
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
                isCancelled = isCancelled
            )

            val raceSummary = executeHedgedAetherRace(
                driver = driver,
                canTryCached = canTrustQuickCache,
                skipReasonTag = skipTag,
                adaptiveValidateSecs = adaptiveValidateSecs,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress
            )
            primaryCachedStatus = raceSummary.cachedStatus
            primaryHedgeStatus = raceSummary.hedgeStatus

            when (val res = raceSummary.outcome) {
                is RaceAttemptResult.Ready -> {
                    updatedCacheState = nextNetworkCacheFailureState(
                        previous = cacheState,
                        cachedSucceededWithoutHedge = res.kind == HedgedAttemptKind.CACHED,
                        cachedFailed = raceSummary.cachedFailed,
                        validationDurationMs = raceSummary.validationMs,
                        validationTimedOut = raceSummary.validationTimedOut,
                        nowMs = nowMs
                    )
                    val s = res.success
                    val activeEp = s.detectedEndpoint
                    val carrierDesc = describeCarrier(primaryRoute, preferredProfile)
                    val nowEpochMs = nowMsProvider()
                    settingsRepo.updateSettings { st ->
                        st.copy(
                            bestCarrierPerNetwork = st.bestCarrierPerNetwork + (
                                carrierKey to CarrierHint(
                                    masqueOverH2 = preferredProfile.masqueOverH2,
                                    tlsFragment = preferredProfile.tlsFragment
                                )
                            ),
                            networkCacheFailureStates = st.networkCacheFailureStates + (networkKey to updatedCacheState),
                            lastKnownGoodEndpoint = activeEp ?: st.lastKnownGoodEndpoint,
                            lastKnownGoodEndpointProtocol = if (activeEp != null) preferredProfile.aetherProtocol else st.lastKnownGoodEndpointProtocol,
                            lastKnownGoodEndpointNetworkKey = if (activeEp != null) networkKey else st.lastKnownGoodEndpointNetworkKey,
                            lastKnownGoodEndpointSavedAtMs = if (activeEp != null) nowEpochMs else st.lastKnownGoodEndpointSavedAtMs,
                            lastSuccessfulNetworkKey = networkKey,
                            lastConnectFailed = false,
                            lastConnectError = "",
                            lastCoreReadyMs = s.connectElapsedMs
                        )
                    }
                    return CoreProbeOutcome.Ready(
                        route = primaryRoute,
                        plan = s.plan,
                        socksPort = s.socksPort,
                        httpPort = s.httpPort,
                        auth = s.auth,
                        initialPingMs = s.pingMs,
                        compiledGeoRules = routeCompiledGeo,
                        carrierLabel = carrierDesc,
                        usedSavedEndpoint = s.usedSavedEndpoint,
                        usedQuickCache = s.usedQuickCache,
                        winningCandidate = "${primaryRoute.name} (${raceSummary.winnerSource})",
                        cachedStatus = raceSummary.cachedStatus,
                        hedgeStatus = raceSummary.hedgeStatus,
                        scanMs = raceSummary.scanMs,
                        validationMs = raceSummary.validationMs,
                        winnerLabel = "${primaryRoute.name}/$carrierDesc/${raceSummary.winnerSource}",
                        resolvedPsiphonRegion = preferredProfile.psiphonRegion.takeIf { it.isNotBlank() },
                        autoCountryWinner = upfrontAutoWinner
                    )
                }
                is RaceAttemptResult.MissingBinary -> {
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.MISSING_BINARY,
                        errorMessage = "Native binary missing: ${res.binaryName} (${res.expectedPath}). Build native libs with scripts/build-native.sh.",
                        suggestedFix = SuggestedFixAction.NONE
                    )
                }
                is RaceAttemptResult.PortConflict -> {
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.PORT_CONFLICT,
                        errorMessage = "Local port ${res.port} is already bound by another app.",
                        suggestedFix = SuggestedFixAction.RESET_PORTS
                    )
                }
                is RaceAttemptResult.FailFast -> {
                    lastError = res.reason
                    updatedCacheState = nextNetworkCacheFailureState(
                        previous = cacheState,
                        cachedSucceededWithoutHedge = false,
                        cachedFailed = true,
                        validationDurationMs = raceSummary.validationMs,
                        validationTimedOut = false,
                        nowMs = nowMs
                    )
                }
                is RaceAttemptResult.Failed -> {
                    lastError = res.reason
                    dropReason = res.dropReason
                    suggestedFix = res.suggestedFix
                    updatedCacheState = nextNetworkCacheFailureState(
                        previous = cacheState,
                        cachedSucceededWithoutHedge = false,
                        cachedFailed = raceSummary.cachedFailed || canTrustQuickCache,
                        validationDurationMs = raceSummary.validationMs,
                        validationTimedOut = raceSummary.validationTimedOut,
                        nowMs = nowMs
                    )
                }
            }
            coreManager.stopAll(killOrphans = true)
        }

        // 2. Remaining fallback candidates (deep scan / alt H2-H3 carrier / PSIPHON_ONLY / TOR_ONLY / cross-route).
        val candidates = buildLaunchCandidates(
            profile = profile,
            settings = settings,
            networkKey = networkKey,
            useFreshScan = useFreshScan,
            allowCrossRouteFallback = allowCrossRouteFallback,
            excludedRoutesOnFailover = excludedRoutesOnFailover
        )
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val auth: SessionProxyAuth? = null
        val nonVpnDns = coreManager.nonVpnDnsServers()

        for (candidate in candidates) {
            val route = candidate.route
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(
                    DropReason.USER_DISCONNECTED,
                    "Connection cancelled",
                    SuggestedFixAction.NONE
                )
            }
            if (candidate.labelSuffix.isNotEmpty()) {
                onProbeProgress("Testing route: ${route.name}${candidate.labelSuffix}…")
            }

            val routeCompiledGeo = if (route == profile.routeChain) {
                compiledGeo
            } else {
                geoRepo?.compileRulesForProfile(
                    profile = candidate.profileOverride,
                    settings = settings,
                    effectiveRoute = route,
                    connectInProgress = true
                ) ?: compiledGeo
            }

            val planResult = AetherCommandBuilder.build(
                nativeDir = coreManager.nativeDir(),
                workDir = coreManager.workDir(),
                profile = candidate.profileOverride,
                settings = settings,
                resolvedRoute = route,
                useFreshScan = true,
                sessionAuth = auth,
                nonVpnDnsServers = nonVpnDns,
                psiphonSlot = coreManager.psiphonSlot,
                extraCompiledDirectRules = routeCompiledGeo.directRules,
                extraCompiledBlockRules = routeCompiledGeo.blockRules,
                forceQuickReconnect = false,
                endpointOverride = candidate.endpointOverride,
                scanLevelOverride = candidate.scanLevelOverride,
                readinessTimeoutOverrideMs = candidate.readinessTimeoutOverrideMs,
                validateSecsOverride = adaptiveValidateSecs
            )
            if (planResult.isFailure) {
                lastError = planResult.exceptionOrNull()?.message ?: "Invalid configuration"
                dropReason = DropReason.INVALID_CONFIG
                suggestedFix = SuggestedFixAction.APPLY_SAFE_FIX
                continue
            }

            val isSlowRoute = route in setOf(
                RouteChain.PSIPHON_ONLY,
                RouteChain.AETHER_PSIPHON,
                RouteChain.TOR_ONLY,
                RouteChain.AETHER_TOR
            )
            val probeTimeoutMs = if (isSlowRoute) 20_000L else 6_500L

            val plan = planResult.getOrThrow()
            val candidateStartMs = elapsedMsProvider()
            when (
                val coreRes = coreManager.startPlan(
                    plan = plan,
                    bindHost = bindHost,
                    cleanupOrphans = true,
                    debugConnections = settings.debugConnections
                )
            ) {
                is CoreStartResult.Ready -> {
                    val coreElapsed = elapsedMsProvider() - candidateStartMs
                    LogRepository.i("Timing", "Core ready (${route.name}${candidate.labelSuffix}) in ${coreElapsed}ms")

                    var pingMs: Int? = null
                    if (verifyHttpsAfterCoreStart) {
                        val probeStartMs = elapsedMsProvider()
                        val check = diagnostics.verifyRealHttpsConnectivity(coreRes.socksPort, plan.sessionAuth, probeTimeoutMs)
                        val probeElapsed = elapsedMsProvider() - probeStartMs
                        LogRepository.i("Timing", "HTTPS probe finished in ${probeElapsed}ms (ok=${check.isSuccess})")
                        if (check.isFailure && candidates.size > 1) {
                            lastError = check.exceptionOrNull()?.message ?: "Route $route failed HTTPS verification"
                            coreManager.stopAll()
                            continue
                        }
                        pingMs = check.getOrNull()
                    }

                    val activeEp = candidate.endpointOverride ?: coreRes.detectedEndpoint
                    val carrierKey = "$networkKey:${candidate.profileOverride.aetherProtocol.name}"
                    val totalCorePhaseMs = elapsedMsProvider() - startOverallMs
                    LogRepository.i("Timing", "Total core+probe phase completed in ${totalCorePhaseMs}ms")

                    val nowEpochMs = nowMsProvider()
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            bestCarrierPerNetwork = s.bestCarrierPerNetwork + (
                                carrierKey to CarrierHint(
                                    masqueOverH2 = candidate.profileOverride.masqueOverH2,
                                    tlsFragment = candidate.profileOverride.tlsFragment
                                )
                            ),
                            networkCacheFailureStates = s.networkCacheFailureStates + (networkKey to updatedCacheState),
                            lastKnownGoodEndpoint = activeEp ?: s.lastKnownGoodEndpoint,
                            lastKnownGoodEndpointProtocol = if (activeEp != null) candidate.profileOverride.aetherProtocol else s.lastKnownGoodEndpointProtocol,
                            lastKnownGoodEndpointNetworkKey = if (activeEp != null) networkKey else s.lastKnownGoodEndpointNetworkKey,
                            lastKnownGoodEndpointSavedAtMs = if (activeEp != null) nowEpochMs else s.lastKnownGoodEndpointSavedAtMs,
                            lastSuccessfulNetworkKey = networkKey,
                            lastConnectFailed = false,
                            lastConnectError = "",
                            lastCoreReadyMs = coreElapsed
                        )
                    }

                    val carrierDesc = describeCarrier(route, candidate.profileOverride)
                    return CoreProbeOutcome.Ready(
                        route = route,
                        plan = plan,
                        socksPort = coreRes.socksPort,
                        httpPort = coreRes.httpPort,
                        auth = plan.sessionAuth,
                        initialPingMs = pingMs,
                        compiledGeoRules = compiledGeo,
                        carrierLabel = carrierDesc,
                        usedSavedEndpoint = candidate.endpointOverride != null,
                        usedQuickCache = false,
                        winningCandidate = "${route.name}${candidate.labelSuffix}".ifBlank { route.name },
                        cachedStatus = primaryCachedStatus,
                        hedgeStatus = primaryHedgeStatus,
                        scanMs = coreElapsed,
                        validationMs = 0L,
                        winnerLabel = "${route.name}/$carrierDesc/fallback",
                        resolvedPsiphonRegion = candidate.profileOverride.psiphonRegion.takeIf { it.isNotBlank() },
                        autoCountryWinner = upfrontAutoWinner
                    )
                }
                is CoreStartResult.FailFast -> {
                    lastError = coreRes.reason
                    dropReason = DropReason.CORE_EXITED
                    suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                }
                is CoreStartResult.MissingBinary -> {
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.MISSING_BINARY,
                        errorMessage = "Native binary missing: ${coreRes.binaryName} (${coreRes.expectedPath}). Build native libs with scripts/build-native.sh.",
                        suggestedFix = SuggestedFixAction.NONE
                    )
                }
                is CoreStartResult.PortConflict -> {
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.PORT_CONFLICT,
                        errorMessage = "Local port ${coreRes.port} is already bound by another app.",
                        suggestedFix = SuggestedFixAction.RESET_PORTS
                    )
                }
                is CoreStartResult.Failed -> {
                    lastError = coreRes.reason
                    dropReason = DropReason.CORE_EXITED
                    suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                }
            }
        }

        val redactedError = InputValidators.redactSensitiveForLog(lastError)
        runCatching {
            settingsRepo.updateSettings { s ->
                s.copy(
                    lastConnectFailed = true,
                    lastKnownGoodEndpoint = "",
                    lastKnownGoodEndpointSavedAtMs = 0L,
                    lastConnectError = redactedError,
                    networkCacheFailureStates = s.networkCacheFailureStates + (networkKey to updatedCacheState)
                )
            }
        }

        return CoreProbeOutcome.Failure(dropReason, lastError, suggestedFix)
    }

    companion object {
        const val VALIDATION_STALL_HEDGE_MS = 3_500L
        const val TURBO_FIRST_COOLDOWN_MS = 20L * 60_000L

        internal fun computeAdaptiveValidateSecs(
            cacheState: NetworkCacheFailureState?,
            profileValidateSecs: Int
        ): Int {
            val base = profileValidateSecs.coerceIn(2, 30)
            val adapted = cacheState?.adaptiveValidateSecs ?: VpnProfile.DEFAULT_VALIDATE_SECS
            return maxOf(base, adapted).coerceAtMost(15)
        }

        internal fun nextAdaptiveValidateSecs(
            currentSecs: Int,
            validationDurationMs: Long,
            timedOut: Boolean
        ): Int {
            val clamped = currentSecs.coerceIn(8, 15)
            return when {
                timedOut || validationDurationMs >= 7_000L -> when {
                    clamped < 12 -> 12
                    clamped < 15 -> 15
                    else -> 15
                }
                validationDurationMs in 1L..3_999L -> when {
                    clamped > 12 -> 12
                    else -> 8
                }
                else -> clamped
            }
        }

        internal fun nextNetworkCacheFailureState(
            previous: NetworkCacheFailureState,
            cachedSucceededWithoutHedge: Boolean,
            cachedFailed: Boolean,
            validationDurationMs: Long,
            validationTimedOut: Boolean,
            nowMs: Long
        ): NetworkCacheFailureState {
            val nextSecs = nextAdaptiveValidateSecs(
                currentSecs = previous.adaptiveValidateSecs,
                validationDurationMs = validationDurationMs,
                timedOut = validationTimedOut
            )
            return if (cachedSucceededWithoutHedge) {
                previous.copy(
                    consecutiveFailures = 0,
                    turboFirstUntilMs = 0L,
                    adaptiveValidateSecs = nextSecs
                )
            } else if (cachedFailed) {
                val fails = previous.consecutiveFailures + 1
                val until = if (fails >= 2) nowMs + TURBO_FIRST_COOLDOWN_MS else previous.turboFirstUntilMs
                previous.copy(
                    consecutiveFailures = fails,
                    turboFirstUntilMs = until,
                    adaptiveValidateSecs = nextSecs
                )
            } else {
                previous.copy(adaptiveValidateSecs = nextSecs)
            }
        }

        internal fun formatHedgeStatus(offsetMs: Long): String =
            if (offsetMs >= 0L) "started at ${offsetMs}ms" else "no"

        internal fun allocateFreeLoopbackPort(
            bindHost: String,
            exclude: Set<Int>,
            reserveInternalOffset20: Boolean
        ): Int {
            val addr = InetAddress.getByName(if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost)
            repeat(24) {
                val candidatePort = runCatching {
                    ServerSocket(0, 1, addr).use { it.localPort }
                }.getOrDefault(0)
                if (candidatePort in 1025..65000 && candidatePort !in exclude) {
                    if (!reserveInternalOffset20) return candidatePort
                    val offsetPort = candidatePort + 20
                    if (offsetPort !in exclude) {
                        val offsetOk = runCatching {
                            ServerSocket(offsetPort, 1, addr).use { }
                            true
                        }.getOrDefault(false)
                        if (offsetOk) return candidatePort
                    }
                }
            }
            return 25100
        }

        internal fun describeCarrier(route: RouteChain, profile: VpnProfile): String {
            if (route == RouteChain.PSIPHON_ONLY) return "PSIPHON"
            if (route == RouteChain.TOR_ONLY) return "TOR"
            val proto = profile.aetherProtocol
            val isMasqueFamily = proto == AetherProtocol.MASQUE ||
                proto == AetherProtocol.WARP_IN_MASQUE ||
                proto == AetherProtocol.MASQUE_IN_MASQUE
            return if (isMasqueFamily) {
                val transport = if (profile.masqueOverH2) "H2" else "H3"
                val frag = if (profile.tlsFragment) "+Frag" else ""
                "${proto.name}/$transport$frag"
            } else {
                proto.name
            }
        }

        fun formatConnectSummary(
            route: RouteChain,
            carrier: String,
            usedSavedEndpoint: Boolean,
            usedQuickCache: Boolean,
            winningCandidate: String,
            timeToConnectedMs: Long
        ): String = "route=${route.name}, carrier=$carrier, savedEndpoint=$usedSavedEndpoint, " +
            "quickCache=$usedQuickCache, winner=$winningCandidate, timeMs=$timeToConnectedMs"

        fun formatConnectBreakdownLine(
            probeMeta: CoreProbeOutcome.Ready?,
            route: RouteChain,
            carrier: String,
            totalMs: Long,
            engineTag: String,
            engineStartMs: Long,
            extraSuffix: String = ""
        ): String {
            val cached = probeMeta?.cachedStatus ?: "skipped"
            val hedge = probeMeta?.hedgeStatus ?: "no"
            val scan = probeMeta?.scanMs ?: 0L
            val validation = probeMeta?.validationMs ?: 0L
            val winner = probeMeta?.winnerLabel ?: "${route.name}/$carrier/scan"
            return "ConnectBreakdown: cached=$cached, hedge=$hedge, scan=${scan}ms, validation=${validation}ms, " +
                "winner=$winner, total=${totalMs}ms, engine=$engineTag, engineStartMs=${engineStartMs}ms$extraSuffix"
        }
    }
}
