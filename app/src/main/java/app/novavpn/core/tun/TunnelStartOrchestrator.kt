package app.novavpn.core.tun

import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.AetherCommandBuilder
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
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import kotlin.math.abs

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
        val smartAutoScore: Double? = null
    ) : CoreProbeOutcome()

    data class Failure(
        val dropReason: DropReason,
        val errorMessage: String,
        val suggestedFix: SuggestedFixAction
    ) : CoreProbeOutcome()
}

/**
 * Shared route-selection, command-building, core launch, and HTTPS probing logic
 * used by both NovaVpnService (VPN mode) and VpnController (Proxy-Only mode).
 *
 * Includes Smart Auto with per-network score memory (24h decay, 3-fail/30m demotion),
 * a fast cached single-candidate path (~1-7s), and bounded 2-candidate parallel racing
 * (never racing Tor) on cache failure or connection degradation.
 */
class TunnelStartOrchestrator(
    private val settingsRepo: SettingsRepository,
    private val diagnostics: DiagnosticsEngine,
    private val geoRepo: GeoResourceRepository? = null,
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() }
) {
    fun resolveCandidateRoutes(
        profile: VpnProfile,
        settings: AppSettings,
        networkKey: String
    ): List<RouteChain> {
        return if (profile.routeChain == RouteChain.SMART_AUTO) {
            val cached = settings.bestRoutePerNetwork[networkKey]
            buildList {
                if (cached != null) add(cached)
                ReconnectStateMachine.SMART_AUTO_FALLBACK_ORDER.forEach { if (it !in this) add(it) }
            }
        } else {
            listOf(profile.routeChain)
        }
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
        suspend fun cleanupAllBeforeRace()
        suspend fun stopMain()
        suspend fun runCandidate(
            candidate: SmartAutoCandidate,
            profile: VpnProfile,
            useQuickCache: Boolean,
            endpointOverride: String?,
            readinessTimeoutOverrideMs: Long?,
            slotIndex: Int?,
            verifyHttpsAfterCoreStart: Boolean
        ): SmartCandidateResult
        suspend fun adoptWinnerAndStopLosers(winnerSlotIndex: Int?, loserSlotIndices: List<Int>)
    }

    private fun buildLaunchCandidates(
        profile: VpnProfile,
        settings: AppSettings,
        networkKey: String,
        useFreshScan: Boolean
    ): List<LaunchCandidate> {
        val routes = resolveCandidateRoutes(profile, settings, networkKey)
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

        val canTrustQuickCache = !useFreshScan &&
            profile.customEndpoint.isBlank() &&
            settings.preferLastGoodGateway &&
            !settings.lastConnectFailed &&
            settings.lastSuccessfulNetworkKey == networkKey

        val usableSavedEndpoint = canTrustQuickCache &&
            settings.lastKnownGoodEndpoint.isNotBlank() &&
            settings.lastKnownGoodEndpointProtocol == profile.aetherProtocol &&
            settings.lastKnownGoodEndpointNetworkKey == networkKey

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
                if (usableSavedEndpoint) {
                    out.add(
                        LaunchCandidate(
                            route = route,
                            profileOverride = preferredProfile,
                            forceQuickReconnect = false,
                            endpointOverride = settings.lastKnownGoodEndpoint,
                            scanLevelOverride = 1,
                            readinessTimeoutOverrideMs = if (isChainSlow) 30_000L else AetherCommandBuilder.FAST_CACHE_READINESS_MS,
                            labelSuffix = " (Cached)"
                        )
                    )
                } else if (canTrustQuickCache) {
                    out.add(
                        LaunchCandidate(
                            route = route,
                            profileOverride = preferredProfile,
                            forceQuickReconnect = true,
                            scanLevelOverride = 1,
                            readinessTimeoutOverrideMs = if (isChainSlow) 30_000L else AetherCommandBuilder.FAST_CACHE_READINESS_MS,
                            labelSuffix = " (Fast Cache)"
                        )
                    )
                }

                out.add(
                    LaunchCandidate(
                        route = route,
                        profileOverride = preferredProfile,
                        forceQuickReconnect = false,
                        scanLevelOverride = 1,
                        readinessTimeoutOverrideMs = if (isChainSlow) null else turboTimeoutMs,
                        labelSuffix = if (canTrustQuickCache) " (Turbo Scan)" else ""
                    )
                )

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

    suspend fun startCoreAndProbe(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        profile: VpnProfile,
        networkKey: String,
        useFreshScan: Boolean,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean = true
    ): CoreProbeOutcome {
        val startOverallMs = elapsedMsProvider()
        val compiledGeo = geoRepo?.compileRulesForProfile(
            profile = profile,
            settings = settings,
            effectiveRoute = profile.routeChain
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
                useFreshScan = useFreshScan,
                isCancelled = isCancelled
            )
            return executeSmartAuto(
                backend = backend,
                settings = settings,
                profile = profile,
                networkKey = networkKey,
                useFreshScan = useFreshScan,
                compiledGeo = compiledGeo,
                startOverallMs = startOverallMs,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
            )
        }

        return executeSequentialSingleRoute(
            coreManager = coreManager,
            settings = settings,
            profile = profile,
            networkKey = networkKey,
            useFreshScan = useFreshScan,
            compiledGeo = compiledGeo,
            startOverallMs = startOverallMs,
            isCancelled = isCancelled,
            onProbeProgress = onProbeProgress,
            verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
        )
    }

    private fun createRealSmartAutoBackend(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        useFreshScan: Boolean,
        isCancelled: () -> Boolean
    ): SmartAutoBackend {
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val mainWorkDir = coreManager.workDir()
        val slotManagers = mutableMapOf<Int, CoreProcessManager>()
        val usedPorts = mutableSetOf(settings.localSocksPort, settings.localHttpPort)
        val slotLock = Any()

        return object : SmartAutoBackend {
            override val nativeDir: File = nativeDir
            override val workDir: File = mainWorkDir

            override fun hasPsiphonBinary(): Boolean = File(nativeDir, "libpsiphon.so").canExecute()
            override fun hasTorBinary(): Boolean = File(nativeDir, "liblyrebird.so").canExecute()

            override suspend fun cleanupAllBeforeRace() {
                coreManager.stopAll(killOrphans = true)
            }

            override suspend fun stopMain() {
                coreManager.stopAll(killOrphans = false)
            }

            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                endpointOverride: String?,
                readinessTimeoutOverrideMs: Long?,
                slotIndex: Int?,
                verifyHttpsAfterCoreStart: Boolean
            ): SmartCandidateResult {
                if (isCancelled()) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED)
                }

                val candidateProfile = profile.copy(
                    aetherProtocol = candidate.protocol,
                    masqueOverH2 = candidate.masqueOverH2,
                    tlsFragment = candidate.tlsFragment
                )
                val targetManager: CoreProcessManager
                val targetWorkDir: File
                val socksOverride: Int?
                val httpOverride: Int?
                val cleanupOrphans: Boolean

                if (slotIndex == null) {
                    targetManager = coreManager
                    targetWorkDir = mainWorkDir
                    socksOverride = null
                    httpOverride = null
                    cleanupOrphans = true
                } else {
                    targetManager = coreManager.createRaceSlot()
                    targetWorkDir = coreManager.raceWorkDir(slotIndex)
                    synchronized(slotLock) {
                        slotManagers[slotIndex] = targetManager
                        val sPort = allocateDistinctPort(bindHost, usedPorts)
                        usedPorts.add(sPort)
                        // Also reserve internal port spacing for chained modes
                        usedPorts.add(if (sPort + 20 <= 65535) sPort + 20 else sPort - 20)
                        socksOverride = sPort
                        httpOverride = if (settings.vpnMode == VpnMode.PROXY_ONLY) {
                            allocateDistinctPort(bindHost, usedPorts).also { usedPorts.add(it) }
                        } else {
                            null
                        }
                    }
                    cleanupOrphans = false
                }

                val candidateGeo = if (candidate.route == profile.routeChain) {
                    compiledGeo
                } else {
                    geoRepo?.compileRulesForProfile(
                        profile = candidateProfile,
                        settings = settings,
                        effectiveRoute = candidate.route
                    ) ?: compiledGeo
                }

                val planResult = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = mainWorkDir,
                    profile = candidateProfile,
                    settings = settings,
                    resolvedRoute = candidate.route,
                    useFreshScan = useFreshScan && !useQuickCache,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = targetManager.psiphonSlot,
                    extraCompiledDirectRules = candidateGeo.directRules,
                    extraCompiledBlockRules = candidateGeo.blockRules,
                    forceQuickReconnect = if (endpointOverride != null) false else useQuickCache,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = if (candidate.route == RouteChain.AETHER || candidate.route == RouteChain.AETHER_PSIPHON) 1 else null,
                    readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                    socksPortOverride = socksOverride,
                    httpPortOverride = httpOverride,
                    workDirOverride = targetWorkDir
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

                return when (val res = targetManager.startPlan(plan, bindHost, cleanupOrphans)) {
                    is CoreStartResult.Ready -> {
                        val coreElapsed = (elapsedMsProvider() - startMs).coerceAtLeast(1L)
                        LogRepository.i("Timing", "Core ready (${candidate.label}) in ${coreElapsed}ms")
                        var pingMs: Int? = null
                        if (verifyHttpsAfterCoreStart) {
                            val check = diagnostics.verifyRealHttpsConnectivity(res.socksPort, plan.sessionAuth, probeTimeoutMs)
                            if (check.isFailure) {
                                val msg = check.exceptionOrNull()?.message ?: "HTTPS verification failed for ${candidate.label}"
                                runCatching { targetManager.stopAll(killOrphans = false) }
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
                            usedQuickCache = useQuickCache
                        )
                    }
                    is CoreStartResult.MissingBinary -> SmartCandidateResult.MissingBinary(res.binaryName, res.expectedPath)
                    is CoreStartResult.PortConflict -> SmartCandidateResult.PortConflict(res.port)
                    is CoreStartResult.Failed -> SmartCandidateResult.Failed(candidate, res.reason)
                }
            }

            override suspend fun adoptWinnerAndStopLosers(winnerSlotIndex: Int?, loserSlotIndices: List<Int>) {
                withContext(NonCancellable) {
                    for (loserIdx in loserSlotIndices) {
                        val mgr = synchronized(slotLock) { slotManagers.remove(loserIdx) }
                        runCatching { mgr?.forceAbort() }
                        runCatching { mgr?.stopAll(killOrphans = false) }
                    }
                    if (winnerSlotIndex != null) {
                        val winnerMgr = synchronized(slotLock) { slotManagers.remove(winnerSlotIndex) }
                        if (winnerMgr != null) {
                            coreManager.adoptFrom(winnerMgr)
                        }
                    }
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
        verifyHttpsAfterCoreStart: Boolean = true
    ): CoreProbeOutcome {
        val nowMs = nowMsProvider()
        val hasPsiphon = backend.hasPsiphonBinary()
        val hasTor = backend.hasTorBinary()
        val pool = SmartAutoScorer.buildCandidatePool(profile, hasPsiphon = hasPsiphon, hasTor = hasTor)
        var networkScores = settings.smartAutoScores[networkKey].orEmpty()
        val ranked = SmartAutoScorer.rankCandidates(pool, networkScores, nowMs)

        val canTrustQuickCache = !useFreshScan &&
            profile.customEndpoint.isBlank() &&
            settings.preferLastGoodGateway &&
            !settings.lastConnectFailed &&
            settings.lastSuccessfulNetworkKey == networkKey

        val bestFast = SmartAutoScorer.selectBestNonDemotedFastCandidate(ranked, networkScores, nowMs)
            ?: if (canTrustQuickCache) ranked.firstOrNull { it.route != RouteChain.TOR_ONLY && it.route != RouteChain.AETHER_TOR } else null

        val alternativesTried = mutableListOf<String>()
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
        var failedFastCandidate: SmartAutoCandidate? = null

        // 1. Fast path (~1-7s) when we have a non-demoted cached winner for THIS network
        if (bestFast != null && canTrustQuickCache) {
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }
            onProbeProgress("Fast path: ${bestFast.label}…")
            val stored = networkScores.firstOrNull { bestFast.matches(it) }
            val usableSavedEndpoint = settings.lastKnownGoodEndpoint.isNotBlank() &&
                settings.lastKnownGoodEndpointProtocol == bestFast.protocol &&
                settings.lastKnownGoodEndpointNetworkKey == networkKey
            val fastTimeout = if (bestFast.route in setOf(RouteChain.PSIPHON_ONLY, RouteChain.AETHER_PSIPHON)) {
                30_000L
            } else {
                AetherCommandBuilder.FAST_CACHE_READINESS_MS
            }

            when (
                val fastRes = backend.runCandidate(
                    candidate = bestFast,
                    profile = profile,
                    useQuickCache = !usableSavedEndpoint,
                    endpointOverride = settings.lastKnownGoodEndpoint.takeIf { usableSavedEndpoint },
                    readinessTimeoutOverrideMs = fastTimeout,
                    slotIndex = null,
                    verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
                )
            ) {
                is SmartCandidateResult.Success -> {
                    val degraded = SmartAutoScorer.isDegraded(fastRes.pingMs, stored, nowMs)
                    if (!degraded) {
                        val elapsedSec = String.format(Locale.US, "%.1f", fastRes.connectElapsedMs / 1000.0)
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
                            compiledGeo = compiledGeo,
                            smartAutoDecisionReason = why,
                            smartAutoScore = scoreVal,
                            startOverallMs = startOverallMs
                        )
                    } else {
                        alternativesTried += "${bestFast.label} (degraded ${fastRes.pingMs ?: "?"}ms)"
                        LogRepository.w("SmartAuto", "Fast path ${bestFast.label} looks degraded (${fastRes.pingMs}ms); starting 2-way race")
                        backend.stopMain()
                        failedFastCandidate = bestFast
                    }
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
                    alternativesTried += "${bestFast.label} (failed)"
                    failedFastCandidate = bestFast
                    networkScores = SmartAutoScorer.recordFailure(networkScores, bestFast, nowMs)
                    LogRepository.w("SmartAuto", "Fast path ${bestFast.label} failed (${fastRes.reason}); racing alternatives")
                }
            }
        }

        // 2. Bounded 2-candidate parallel race (never starts Tor inside the race)
        val racePair = SmartAutoScorer.selectRacePair(
            rankedPool = ranked,
            scoresForNetwork = networkScores,
            excludeCandidate = failedFastCandidate,
            nowMs = nowMs
        )

        if (racePair.isNotEmpty() && !isCancelled()) {
            onProbeProgress("Racing ${racePair.joinToString(" vs ") { it.label }}…")
            backend.cleanupAllBeforeRace()

            val raceWinnerResult = runBoundedTwoCandidateRace(
                backend = backend,
                candidates = racePair,
                profile = profile,
                isCancelled = isCancelled,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
            )

            raceWinnerResult.failedAttempts.forEach { fail ->
                lastError = fail.reason
                lastDropReason = fail.dropReason
                lastSuggestedFix = fail.suggestedFix
                alternativesTried += "${fail.candidate.label} (failed)"
                networkScores = SmartAutoScorer.recordFailure(networkScores, fail.candidate, nowMs)
            }
            raceWinnerResult.cancelledLabels.forEach { label ->
                alternativesTried += "$label (cancelled)"
            }

            raceWinnerResult.fatalBinaryError?.let {
                return CoreProbeOutcome.Failure(
                    dropReason = DropReason.MISSING_BINARY,
                    errorMessage = "Native binary missing: ${it.binaryName} (${it.expectedPath}). Build native libs with scripts/build-native.sh.",
                    suggestedFix = SuggestedFixAction.NONE
                )
            }
            raceWinnerResult.fatalPortError?.let {
                return CoreProbeOutcome.Failure(
                    dropReason = DropReason.PORT_CONFLICT,
                    errorMessage = "Local port ${it.port} is already bound by another app.",
                    suggestedFix = SuggestedFixAction.RESET_PORTS
                )
            }

            raceWinnerResult.winner?.let { win ->
                val elapsedSec = String.format(Locale.US, "%.1f", win.connectElapsedMs / 1000.0)
                networkScores = SmartAutoScorer.recordSuccess(
                    existing = networkScores,
                    candidate = win.candidate,
                    connectTimeMs = win.connectElapsedMs,
                    probeLatencyMs = win.pingMs ?: 120,
                    nowMs = nowMs
                )
                val scoreVal = SmartAutoScorer.computeScore(
                    networkScores.firstOrNull { win.candidate.matches(it) },
                    nowMs
                )
                val why = SmartAutoScorer.formatDecisionReason(
                    winner = win.candidate,
                    modeLabel = "race ${elapsedSec}s",
                    score = scoreVal,
                    alternativesTried = alternativesTried
                )
                return finalizeSuccess(
                    result = win,
                    profile = profile,
                    networkKey = networkKey,
                    updatedNetworkScores = networkScores,
                    compiledGeo = compiledGeo,
                    smartAutoDecisionReason = why,
                    smartAutoScore = scoreVal,
                    startOverallMs = startOverallMs
                )
            }
        }

        // 3. Remaining sequential fallbacks (unraced non-Tor first, then Tor last resort)
        val triedSet = buildSet {
            failedFastCandidate?.let { add(it) }
            addAll(racePair)
        }
        val remainingNonTor = ranked.filter {
            it !in triedSet && it.route != RouteChain.TOR_ONLY && it.route != RouteChain.AETHER_TOR
        }
        val torFallbacks = SmartAutoScorer.selectTorFallbacks(ranked).filterNot { it in triedSet }
        val sequentialQueue = remainingNonTor + torFallbacks

        for (candidate in sequentialQueue) {
            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }
            val labelPrefix = if (candidate.route in setOf(RouteChain.TOR_ONLY, RouteChain.AETHER_TOR)) "Fallback: " else "Testing: "
            onProbeProgress("$labelPrefix${candidate.label}…")
            when (
                val seqRes = backend.runCandidate(
                    candidate = candidate,
                    profile = profile,
                    useQuickCache = false,
                    endpointOverride = null,
                    readinessTimeoutOverrideMs = null,
                    slotIndex = null,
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
                    val why = SmartAutoScorer.formatDecisionReason(
                        winner = candidate,
                        modeLabel = "fallback ${elapsedSec}s",
                        score = scoreVal,
                        alternativesTried = alternativesTried
                    )
                    return finalizeSuccess(
                        result = seqRes,
                        profile = profile,
                        networkKey = networkKey,
                        updatedNetworkScores = networkScores,
                        compiledGeo = compiledGeo,
                        smartAutoDecisionReason = why,
                        smartAutoScore = scoreVal,
                        startOverallMs = startOverallMs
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
                    alternativesTried += "${candidate.label} (failed)"
                    networkScores = SmartAutoScorer.recordFailure(networkScores, candidate, nowMs)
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
                    smartAutoScores = s.smartAutoScores + (networkKey to networkScores)
                )
            }
        }
        return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
    }

    private data class BoundedRaceOutcome(
        val winner: SmartCandidateResult.Success? = null,
        val failedAttempts: List<SmartCandidateResult.Failed> = emptyList(),
        val cancelledLabels: List<String> = emptyList(),
        val fatalBinaryError: SmartCandidateResult.MissingBinary? = null,
        val fatalPortError: SmartCandidateResult.PortConflict? = null
    )

    private suspend fun runBoundedTwoCandidateRace(
        backend: SmartAutoBackend,
        candidates: List<SmartAutoCandidate>,
        profile: VpnProfile,
        isCancelled: () -> Boolean,
        verifyHttpsAfterCoreStart: Boolean
    ): BoundedRaceOutcome = coroutineScope {
        val capped = candidates.take(2)
        val channel = Channel<Pair<Int, SmartCandidateResult>>(capacity = capped.size)
        val jobs = capped.mapIndexed { slotIdx, cand ->
            slotIdx to launch {
                val res = try {
                    backend.runCandidate(
                        candidate = cand,
                        profile = profile,
                        useQuickCache = false,
                        endpointOverride = null,
                        readinessTimeoutOverrideMs = 28_000L,
                        slotIndex = slotIdx,
                        verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
                    )
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    SmartCandidateResult.Failed(cand, t.message ?: "Race failed")
                }
                channel.trySend(slotIdx to res)
            }
        }

        val failedList = mutableListOf<SmartCandidateResult.Failed>()
        var winnerSlot: Int? = null
        var winnerRes: SmartCandidateResult.Success? = null
        var binaryErr: SmartCandidateResult.MissingBinary? = null
        var portErr: SmartCandidateResult.PortConflict? = null

        var completedCount = 0
        while (completedCount < capped.size && !isCancelled()) {
            val received = kotlinx.coroutines.withTimeoutOrNull(250L) { channel.receive() } ?: continue
            val (slotIdx, result) = received
            completedCount++
            when (result) {
                is SmartCandidateResult.Success -> {
                    winnerSlot = slotIdx
                    winnerRes = result
                    break
                }
                is SmartCandidateResult.Failed -> failedList += result
                is SmartCandidateResult.MissingBinary -> binaryErr = result
                is SmartCandidateResult.PortConflict -> portErr = result
            }
        }

        val loserIndices = capped.indices.filter { it != winnerSlot }
        val cancelledLabels = if (winnerSlot != null) {
            loserIndices
                .filter { idx -> jobs.getOrNull(idx)?.second?.isActive == true }
                .map { idx -> capped[idx].label }
        } else {
            emptyList()
        }

        loserIndices.forEach { idx ->
            jobs.getOrNull(idx)?.second?.cancel()
        }
        backend.adoptWinnerAndStopLosers(winnerSlotIndex = winnerSlot, loserSlotIndices = loserIndices)
        channel.close()

        BoundedRaceOutcome(
            winner = winnerRes,
            failedAttempts = failedList,
            cancelledLabels = cancelledLabels,
            fatalBinaryError = if (winnerRes == null) binaryErr else null,
            fatalPortError = if (winnerRes == null) portErr else null
        )
    }

    private suspend fun finalizeSuccess(
        result: SmartCandidateResult.Success,
        profile: VpnProfile,
        networkKey: String,
        updatedNetworkScores: List<SmartAutoRouteScore>,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        smartAutoDecisionReason: String,
        smartAutoScore: Double,
        startOverallMs: Long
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
                effectiveRoute = result.route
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
            carrierLabel = describeCarrier(result.route, candidateProfile),
            usedSavedEndpoint = result.usedSavedEndpoint,
            usedQuickCache = result.usedQuickCache,
            winningCandidate = result.candidate.label,
            smartAutoDecisionReason = smartAutoDecisionReason,
            smartAutoScore = smartAutoScore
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
        verifyHttpsAfterCoreStart: Boolean
    ): CoreProbeOutcome {
        val candidates = buildLaunchCandidates(profile, settings, networkKey, useFreshScan)
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val auth: SessionProxyAuth? = null
        val nonVpnDns = coreManager.nonVpnDnsServers()

        var lastError = "Failed to establish tunnel core"
        var dropReason = DropReason.CORE_EXITED
        var suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS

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
                    effectiveRoute = route
                ) ?: compiledGeo
            }

            val planResult = AetherCommandBuilder.build(
                nativeDir = coreManager.nativeDir(),
                workDir = coreManager.workDir(),
                profile = candidate.profileOverride,
                settings = settings,
                resolvedRoute = route,
                useFreshScan = useFreshScan,
                sessionAuth = auth,
                nonVpnDnsServers = nonVpnDns,
                psiphonSlot = coreManager.psiphonSlot,
                extraCompiledDirectRules = routeCompiledGeo.directRules,
                extraCompiledBlockRules = routeCompiledGeo.blockRules,
                forceQuickReconnect = candidate.forceQuickReconnect,
                endpointOverride = candidate.endpointOverride,
                scanLevelOverride = candidate.scanLevelOverride,
                readinessTimeoutOverrideMs = candidate.readinessTimeoutOverrideMs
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
            when (val coreRes = coreManager.startPlan(plan, bindHost)) {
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

                    return CoreProbeOutcome.Ready(
                        route = route,
                        plan = plan,
                        socksPort = coreRes.socksPort,
                        httpPort = coreRes.httpPort,
                        auth = plan.sessionAuth,
                        initialPingMs = pingMs,
                        compiledGeoRules = compiledGeo,
                        carrierLabel = describeCarrier(route, candidate.profileOverride),
                        usedSavedEndpoint = candidate.endpointOverride != null,
                        usedQuickCache = candidate.forceQuickReconnect,
                        winningCandidate = "${route.name}${candidate.labelSuffix}".ifBlank { route.name }
                    )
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
                    if (candidate.forceQuickReconnect || candidate.endpointOverride != null) {
                        LogRepository.w("Orchestrator", "Cached gateway/endpoint failed quickly (${coreRes.reason}); switching to turbo scan")
                    }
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
                    lastConnectError = redactedError
                )
            }
        }

        return CoreProbeOutcome.Failure(dropReason, lastError, suggestedFix)
    }

    private fun allocateDistinctPort(bindHost: String, exclude: Set<Int>): Int {
        val tooClose = { port: Int -> exclude.any { abs(it - port) < 25 } }
        repeat(16) {
            val port = runCatching {
                ServerSocket(0, 1, InetAddress.getByName(bindHost)).use { it.localPort }
            }.getOrNull()
            if (port != null && port in 1025..65400 && !tooClose(port)) {
                return port
            }
        }
        return (35_000..60_000).first { !tooClose(it) }
    }

    companion object {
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
    }
}
