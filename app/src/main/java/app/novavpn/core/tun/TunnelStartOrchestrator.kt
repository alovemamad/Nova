package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CarrierHint
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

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
        val winnerLabel: String = winningCandidate
    ) : CoreProbeOutcome()

    data class Failure(
        val dropReason: DropReason,
        val errorMessage: String,
        val suggestedFix: SuggestedFixAction
    ) : CoreProbeOutcome()
}

/**
 * 8VPN-aligned single-core tunnel orchestrator:
 * - Non-Smart-Auto routes run ONE core at a time (300s / 420s / 720s readiness budgets),
 *   3 attempts x 1s pause -> "No luck. Dropping everything and starting over with a fresh scan" ->
 *   3 fresh-scan attempts -> fail on initial connect or keep trying every 20s if the link had been up.
 * - Smart Auto runs a sequential list (MASQUE-H2, MASQUE-H3, WireGuard, Aether+Psiphon, Psiphon only, Tor),
 *   one core at a time, capped at 90s per candidate, remembering the working candidate first next time.
 * - No parallel hedged core and no pre-CONNECTED HTTPS gate.
 */
class TunnelStartOrchestrator(
    private val settingsRepo: SettingsRepository,
    private val diagnostics: DiagnosticsEngine,
    private val geoRepo: GeoResourceRepository? = null,
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) }
) {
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
            val usedQuickCache: Boolean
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
            readinessTimeoutOverrideMs: Long?
        ): SmartCandidateResult
    }

    internal interface SingleRouteBackend {
        suspend fun stopAll(killOrphans: Boolean = true)
        suspend fun runAttempt(useFreshScan: Boolean): SmartCandidateResult
    }

    suspend fun startCoreAndProbe(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        hadBeenConnectedOnce: Boolean = false,
        isNetworkOnline: () -> Boolean = { true },
        waitForOnline: suspend () -> Unit = {},
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean = false,
        allowCrossRouteFallback: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet()
    ): CoreProbeOutcome {
        val startOverallMs = elapsedMsProvider()

        val compiledGeo = geoRepo?.compileRulesForProfile(
            profile = profile,
            settings = settings,
            effectiveRoute = profile.routeChain,
            connectInProgress = true
        ) ?: GeoDatParser.CompiledProfileGeoRules()
        if (compiledGeo.directRules.isNotEmpty() || compiledGeo.blockRules.isNotEmpty()) {
            LogRepository.i(
                "GeoResources",
                "Compiled geo rules: direct=${compiledGeo.directRules.size}, block=${compiledGeo.blockRules.size}"
            )
        }

        if (profile.routeChain == RouteChain.SMART_AUTO) {
            val backend = createRealSmartAutoBackend(
                coreManager = coreManager,
                settings = settings,
                compiledGeo = compiledGeo,
                isCancelled = isCancelled
            )
            return executeSmartAuto(
                backend = backend,
                settings = settings,
                profile = profile,
                networkKey = networkKey,
                useFreshScan = useFreshScan,
                hadBeenConnectedOnce = hadBeenConnectedOnce,
                isNetworkOnline = isNetworkOnline,
                waitForOnline = waitForOnline,
                compiledGeo = compiledGeo,
                startOverallMs = startOverallMs,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress,
                excludedRoutesOnFailover = excludedRoutesOnFailover
            )
        }

        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val workDir = coreManager.workDir()

        val singleBackend = object : SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {
                coreManager.stopAll(killOrphans = killOrphans)
            }

            override suspend fun runAttempt(useFreshScan: Boolean): SmartCandidateResult {
                val candidate = SmartAutoCandidate(
                    route = profile.routeChain,
                    protocol = profile.aetherProtocol,
                    masqueOverH2 = profile.masqueOverH2,
                    tlsFragment = profile.tlsFragment
                )
                if (isCancelled()) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED, SuggestedFixAction.NONE)
                }
                val forceQuick = !useFreshScan && settings.preferLastGoodGateway && profile.customEndpoint.isBlank()
                val planResult = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    settings = settings,
                    resolvedRoute = profile.routeChain,
                    useFreshScan = useFreshScan,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = coreManager.psiphonSlot,
                    extraCompiledDirectRules = compiledGeo.directRules,
                    extraCompiledBlockRules = compiledGeo.blockRules,
                    forceQuickReconnect = forceQuick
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
                val attemptStart = elapsedMsProvider()
                return when (
                    val res = coreManager.startPlan(
                        plan = plan,
                        bindHost = bindHost,
                        cleanupOrphans = true,
                        debugConnections = settings.debugConnections
                    )
                ) {
                    is CoreStartResult.Ready -> {
                        val elapsed = (elapsedMsProvider() - attemptStart).coerceAtLeast(1L)
                        LogRepository.i("Timing", "Core ready (${profile.routeChain.name}) in ${elapsed}ms")
                        SmartCandidateResult.Success(
                            candidate = candidate,
                            route = profile.routeChain,
                            plan = plan,
                            socksPort = res.socksPort,
                            httpPort = res.httpPort,
                            auth = plan.sessionAuth,
                            detectedEndpoint = res.detectedEndpoint,
                            connectElapsedMs = elapsed,
                            pingMs = null,
                            usedSavedEndpoint = false,
                            usedQuickCache = forceQuick
                        )
                    }
                    is CoreStartResult.MissingBinary -> SmartCandidateResult.MissingBinary(res.binaryName, res.expectedPath)
                    is CoreStartResult.PortConflict -> SmartCandidateResult.PortConflict(res.port)
                    is CoreStartResult.TimedOut -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT
                    )
                    is CoreStartResult.Failed -> SmartCandidateResult.Failed(candidate, res.reason)
                }
            }
        }

        return executeSingleRouteRetry(
            backend = singleBackend,
            profile = profile,
            networkKey = networkKey,
            useFreshScan = useFreshScan,
            hadBeenConnectedOnce = hadBeenConnectedOnce,
            compiledGeo = compiledGeo,
            startOverallMs = startOverallMs,
            isNetworkOnline = isNetworkOnline,
            waitForOnline = waitForOnline,
            isCancelled = isCancelled,
            onProbeProgress = onProbeProgress
        )
    }

    internal suspend fun executeSingleRouteRetry(
        backend: SingleRouteBackend,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        hadBeenConnectedOnce: Boolean,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        startOverallMs: Long,
        isNetworkOnline: () -> Boolean = { true },
        waitForOnline: suspend () -> Unit = {},
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit
    ): CoreProbeOutcome {
        var cycleIndex = 0
        var cycleFreshScan = useFreshScan
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS

        while (true) {
            for (attempt in 1..ATTEMPTS_PER_CYCLE) {
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(
                        DropReason.USER_DISCONNECTED,
                        "Connection cancelled",
                        SuggestedFixAction.NONE
                    )
                }
                if (!isNetworkOnline()) {
                    onProbeProgress("Waiting for network…")
                    waitForOnline()
                    if (isCancelled()) {
                        return CoreProbeOutcome.Failure(
                            DropReason.USER_DISCONNECTED,
                            "Connection cancelled",
                            SuggestedFixAction.NONE
                        )
                    }
                }

                val modeLabel = if (cycleFreshScan) "fresh scan" else "quick reconnect"
                LogRepository.i(
                    "TunnelStart",
                    "Starting core, attempt $attempt of $ATTEMPTS_PER_CYCLE ($modeLabel)"
                )
                onProbeProgress("${profile.routeChain.name} ($attempt/$ATTEMPTS_PER_CYCLE)…")

                when (val res = backend.runAttempt(useFreshScan = cycleFreshScan)) {
                    is SmartCandidateResult.Success -> {
                        val carrierDesc = describeCarrier(res.route, profile)
                        val totalPhaseMs = (elapsedMsProvider() - startOverallMs).coerceAtLeast(0L)
                        LogRepository.i("Timing", "Total core phase completed in ${totalPhaseMs}ms")
                        val activeEp = res.detectedEndpoint
                        val nowEpochMs = nowMsProvider()
                        runCatching {
                            settingsRepo.updateSettings { s ->
                                s.copy(
                                    lastKnownGoodEndpoint = activeEp ?: s.lastKnownGoodEndpoint,
                                    lastKnownGoodEndpointProtocol = if (activeEp != null) profile.aetherProtocol else s.lastKnownGoodEndpointProtocol,
                                    lastKnownGoodEndpointNetworkKey = if (activeEp != null) networkKey else s.lastKnownGoodEndpointNetworkKey,
                                    lastKnownGoodEndpointSavedAtMs = if (activeEp != null) nowEpochMs else s.lastKnownGoodEndpointSavedAtMs,
                                    lastSuccessfulNetworkKey = networkKey,
                                    lastConnectFailed = false,
                                    lastConnectError = "",
                                    lastCoreReadyMs = res.connectElapsedMs
                                )
                            }
                        }
                        return CoreProbeOutcome.Ready(
                            route = res.route,
                            plan = res.plan,
                            socksPort = res.socksPort,
                            httpPort = res.httpPort,
                            auth = res.auth,
                            initialPingMs = null,
                            compiledGeoRules = compiledGeo,
                            carrierLabel = carrierDesc,
                            usedSavedEndpoint = false,
                            usedQuickCache = res.usedQuickCache,
                            winningCandidate = "${res.route.name} ($modeLabel)",
                            cachedStatus = if (res.usedQuickCache) "used" else "skipped",
                            hedgeStatus = "no",
                            scanMs = res.connectElapsedMs,
                            validationMs = 0L,
                            winnerLabel = "${res.route.name}/$carrierDesc/$modeLabel"
                        )
                    }
                    is SmartCandidateResult.MissingBinary -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.MISSING_BINARY,
                            errorMessage = "Native binary missing: ${res.binaryName} (${res.expectedPath}).",
                            suggestedFix = SuggestedFixAction.NONE
                        )
                    }
                    is SmartCandidateResult.PortConflict -> {
                        return CoreProbeOutcome.Failure(
                            dropReason = DropReason.PORT_CONFLICT,
                            errorMessage = "Local port ${res.port} is already in use by another process.",
                            suggestedFix = SuggestedFixAction.RESET_PORTS
                        )
                    }
                    is SmartCandidateResult.Failed -> {
                        lastError = res.reason
                        lastDropReason = res.dropReason
                        lastSuggestedFix = res.suggestedFix
                        if (res.dropReason == DropReason.INVALID_CONFIG) {
                            return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
                        }
                        if (attempt < ATTEMPTS_PER_CYCLE && !isCancelled()) {
                            delayFn(RETRY_PAUSE_MS)
                        }
                    }
                }
            }

            if (isCancelled()) {
                return CoreProbeOutcome.Failure(
                    DropReason.USER_DISCONNECTED,
                    "Connection cancelled",
                    SuggestedFixAction.NONE
                )
            }

            LogRepository.w(
                "TunnelStart",
                "No luck. Dropping everything and starting over with a fresh scan"
            )
            backend.stopAll(killOrphans = true)

            if (cycleIndex == 0) {
                cycleIndex++
                cycleFreshScan = true
                onProbeProgress("Fresh scan…")
                continue
            }

            if (!hadBeenConnectedOnce) {
                val redacted = InputValidators.redactSensitiveForLog(lastError)
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            lastConnectFailed = true,
                            lastKnownGoodEndpoint = "",
                            lastKnownGoodEndpointSavedAtMs = 0L,
                            lastConnectError = redacted
                        )
                    }
                }
                return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
            }

            onProbeProgress("Retrying in 20s…")
            delayFn(KEEP_TRYING_WAIT_MS)
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(
                    DropReason.USER_DISCONNECTED,
                    "Connection cancelled",
                    SuggestedFixAction.NONE
                )
            }
            cycleIndex++
            cycleFreshScan = true
        }
    }

    private fun createRealSmartAutoBackend(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        isCancelled: () -> Boolean
    ): SmartAutoBackend {
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val mainWorkDir = coreManager.workDir()

        return object : SmartAutoBackend {
            override val nativeDir: File = nativeDir
            override val workDir: File = mainWorkDir

            override fun hasPsiphonBinary(): Boolean = File(nativeDir, "libpsiphon.so").canExecute()
            override fun hasTorBinary(): Boolean = File(nativeDir, "liblyrebird.so").canExecute()

            override suspend fun stopAll(killOrphans: Boolean) {
                coreManager.stopAll(killOrphans = killOrphans)
            }

            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): SmartCandidateResult {
                if (isCancelled()) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED)
                }

                val candidateProfile = profile.copy(
                    aetherProtocol = candidate.protocol,
                    masqueOverH2 = candidate.masqueOverH2,
                    tlsFragment = candidate.tlsFragment
                )

                val candidateGeo = if (candidate.route == profile.routeChain) {
                    compiledGeo
                } else {
                    geoRepo?.compileRulesForProfile(
                        profile = candidateProfile,
                        settings = settings,
                        effectiveRoute = candidate.route,
                        connectInProgress = true
                    ) ?: compiledGeo
                }

                val planResult = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = mainWorkDir,
                    profile = candidateProfile,
                    settings = settings,
                    resolvedRoute = candidate.route,
                    useFreshScan = !useQuickCache,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = coreManager.psiphonSlot,
                    extraCompiledDirectRules = candidateGeo.directRules,
                    extraCompiledBlockRules = candidateGeo.blockRules,
                    forceQuickReconnect = useQuickCache && profile.customEndpoint.isBlank(),
                    readinessTimeoutOverrideMs = readinessTimeoutOverrideMs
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
                        SmartCandidateResult.Success(
                            candidate = candidate,
                            route = candidate.route,
                            plan = plan,
                            socksPort = res.socksPort,
                            httpPort = res.httpPort,
                            auth = plan.sessionAuth,
                            detectedEndpoint = res.detectedEndpoint,
                            connectElapsedMs = coreElapsed,
                            pingMs = null,
                            usedSavedEndpoint = false,
                            usedQuickCache = useQuickCache
                        )
                    }
                    is CoreStartResult.TimedOut -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT
                    )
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
        hadBeenConnectedOnce: Boolean = false,
        isNetworkOnline: () -> Boolean = { true },
        waitForOnline: suspend () -> Unit = {},
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        startOverallMs: Long,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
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

        val rememberedWinner = SmartAutoScorer.selectBestNonDemotedFastCandidate(ranked, networkScores, nowMs)
        var forceFreshAll = useFreshScan
        val alternativesTried = mutableListOf<String>()
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS

        while (true) {
            for (candidate in ranked) {
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                }
                if (!isNetworkOnline()) {
                    onProbeProgress("Waiting for network…")
                    waitForOnline()
                    if (isCancelled()) {
                        return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                    }
                }

                val candidateCapMs = minOf(
                    AetherCommandBuilder.readinessTimeoutForRoute(candidate.route),
                    SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS
                )
                val tryQuickFirst = !forceFreshAll &&
                    candidate == rememberedWinner &&
                    profile.customEndpoint.isBlank() &&
                    settings.preferLastGoodGateway

                val quickFlagsToTry = if (tryQuickFirst) listOf(true, false) else listOf(false)
                var candidateFailed = false

                for (useQuick in quickFlagsToTry) {
                    if (isCancelled()) {
                        return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                    }
                    val modeTag = if (useQuick) "quick reconnect" else "fresh scan"
                    LogRepository.i("SmartAuto", "Starting ${candidate.label} ($modeTag, timeout=${candidateCapMs / 1000}s)")
                    onProbeProgress("Trying: ${candidate.label}…")

                    when (
                        val res = backend.runCandidate(
                            candidate = candidate,
                            profile = profile,
                            useQuickCache = useQuick,
                            readinessTimeoutOverrideMs = candidateCapMs
                        )
                    ) {
                        is SmartCandidateResult.Success -> {
                            val elapsedSec = String.format(Locale.US, "%.1f", res.connectElapsedMs / 1000.0)
                            networkScores = SmartAutoScorer.recordSuccess(
                                existing = networkScores,
                                candidate = candidate,
                                connectTimeMs = res.connectElapsedMs,
                                probeLatencyMs = res.pingMs ?: 120,
                                nowMs = nowMs
                            )
                            val scoreVal = SmartAutoScorer.computeScore(
                                networkScores.firstOrNull { candidate.matches(it) },
                                nowMs
                            )
                            val why = SmartAutoScorer.formatDecisionReason(
                                winner = candidate,
                                modeLabel = if (useQuick) "cached ${elapsedSec}s" else "sequential ${elapsedSec}s",
                                score = scoreVal,
                                alternativesTried = alternativesTried
                            )
                            return finalizeSuccess(
                                result = res,
                                profile = profile,
                                networkKey = networkKey,
                                updatedNetworkScores = networkScores,
                                compiledGeo = compiledGeo,
                                smartAutoDecisionReason = why,
                                smartAutoScore = scoreVal,
                                startOverallMs = startOverallMs,
                                winnerSource = if (useQuick) "cached" else "scan"
                            )
                        }
                        is SmartCandidateResult.MissingBinary -> {
                            return CoreProbeOutcome.Failure(
                                dropReason = DropReason.MISSING_BINARY,
                                errorMessage = "Native binary missing: ${res.binaryName} (${res.expectedPath}).",
                                suggestedFix = SuggestedFixAction.NONE
                            )
                        }
                        is SmartCandidateResult.PortConflict -> {
                            return CoreProbeOutcome.Failure(
                                dropReason = DropReason.PORT_CONFLICT,
                                errorMessage = "Local port ${res.port} is already in use by another process.",
                                suggestedFix = SuggestedFixAction.RESET_PORTS
                            )
                        }
                        is SmartCandidateResult.Failed -> {
                            lastError = res.reason
                            lastDropReason = res.dropReason
                            lastSuggestedFix = res.suggestedFix
                            candidateFailed = true
                            backend.stopAll(killOrphans = true)
                        }
                    }
                }

                if (candidateFailed) {
                    alternativesTried += "${candidate.label} (failed)"
                    networkScores = SmartAutoScorer.recordFailure(networkScores, candidate, nowMs)
                    if (!isCancelled()) {
                        delayFn(RETRY_PAUSE_MS)
                    }
                }
            }

            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }

            if (!hadBeenConnectedOnce) {
                val redactedError = InputValidators.redactSensitiveForLog(lastError)
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            lastConnectFailed = true,
                            lastKnownGoodEndpoint = "",
                            lastKnownGoodEndpointSavedAtMs = 0L,
                            lastConnectError = redactedError,
                            smartAutoScores = s.smartAutoScores + (networkKey to networkScores)
                        )
                    }
                }
                return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
            }

            LogRepository.w("SmartAuto", "All Smart Auto candidates failed; retrying in 20s")
            backend.stopAll(killOrphans = true)
            onProbeProgress("Retrying in 20s…")
            delayFn(KEEP_TRYING_WAIT_MS)
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }
            forceFreshAll = true
        }
    }

    private suspend fun finalizeSuccess(
        result: SmartCandidateResult.Success,
        profile: VpnProfile,
        networkKey: String,
        updatedNetworkScores: List<SmartAutoRouteScore>,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        smartAutoDecisionReason: String,
        smartAutoScore: Double,
        startOverallMs: Long,
        winnerSource: String
    ): CoreProbeOutcome.Ready {
        val totalCorePhaseMs = (elapsedMsProvider() - startOverallMs).coerceAtLeast(0L)
        LogRepository.i("SmartAuto", smartAutoDecisionReason)
        LogRepository.i("Timing", "Total core phase completed in ${totalCorePhaseMs}ms")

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
        runCatching {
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
            initialPingMs = null,
            compiledGeoRules = winningCompiledGeo,
            carrierLabel = carrierDesc,
            usedSavedEndpoint = false,
            usedQuickCache = result.usedQuickCache,
            winningCandidate = result.candidate.label,
            smartAutoDecisionReason = smartAutoDecisionReason,
            smartAutoScore = smartAutoScore,
            cachedStatus = if (result.usedQuickCache) "used" else "skipped",
            hedgeStatus = "no",
            scanMs = result.connectElapsedMs,
            validationMs = 0L,
            winnerLabel = "${result.route.name}/$carrierDesc/$winnerSource"
        )
    }

    companion object {
        const val ATTEMPTS_PER_CYCLE = 3
        const val RETRY_PAUSE_MS = 1_000L
        const val KEEP_TRYING_WAIT_MS = 20_000L
        const val SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS = 90_000L

        internal fun describeCarrier(route: RouteChain, profile: VpnProfile): String {
            if (route == RouteChain.PSIPHON_ONLY) return "PSIPHON"
            if (route == RouteChain.TOR_ONLY) return "TOR"
            if (route == RouteChain.PSIPHON_REVERSE || route == RouteChain.TOR_REVERSE) {
                return "${route.name}/H2"
            }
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
            timeToConnectedMs: Long,
            activeProfileId: String = "",
            activeProfileName: String = "",
            isNetworkDerived: Boolean = false,
            aetherArgs: List<String> = emptyList()
        ): String {
            val base = "route=${route.name}, carrier=$carrier, savedEndpoint=$usedSavedEndpoint, quickCache=$usedQuickCache, winner=$winningCandidate, timeMs=$timeToConnectedMs"
            if (activeProfileId.isBlank()) return base
            val sanitizedArgs = aetherArgs.map { InputValidators.redactSensitiveForLog(it) }.joinToString(" ")
            return "$base, activeProfileId=$activeProfileId, activeProfileName=$activeProfileName, isNetworkDerived=$isNetworkDerived, aetherArgs=[$sanitizedArgs]"
        }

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
