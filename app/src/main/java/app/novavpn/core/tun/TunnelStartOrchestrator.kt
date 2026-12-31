package app.novavpn.core.tun

import android.content.Context
import android.os.SystemClock
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxUsage
import app.novavpn.core.net.CarrierChoice
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.NetworkProfiler
import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.core.net.OperatorDetector
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.process.CoreStartResult
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.FirefoxSettingsRepository
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.CarrierHint
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.ExitCountryCatalog
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.validation.InputValidators
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.security.SecureRandom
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
        val winnerLabel: String = winningCandidate,
        val sessionProfile: VpnProfile? = null,
        val sessionAttemptSpec: MasqueAttemptSpec? = null,
        val h3BlockedAppliedViaPsiphon: Boolean = false,
        val activeMasqueOverH2: Boolean? = null,
        val detectedEndpoint: String? = null,
        val externalHevConfigPath: String? = null,
        val externalHevMtu: Int = 1500,
        val firefoxDirectApps: List<String> = emptyList(),
        val detectedExitCountry: String? = null,
        val lastGoodMs: Long = 0L,
        val profileScanMs: Long = 0L,
        val freshScanMs: Long = 0L,
        val probeMs: Long = 0L,
        val budgetExtended: Boolean = false,
        val exitCountryFallbackNotice: String? = null,
        val exitCountryFallbackRequested: String? = null,
        val psiphonSlow: Boolean = false
    ) : CoreProbeOutcome()

    data class Failure(
        val dropReason: DropReason,
        val errorMessage: String,
        val suggestedFix: SuggestedFixAction
    ) : CoreProbeOutcome()
}

/**
 * 8VPN-aligned single-core tunnel orchestrator:
 * - Non-Smart-Auto routes run ONE core at a time (300s / 420s / 720s readiness budgets).
 *   For MASQUE routes, rotates SNI fallback list on H2 -> SNI list on H3 -> IPv6 (--dual / -6)
 *   when global IPv6 is present -> fresh scan.
 * - Smart Auto runs a sequential list (MASQUE-H2, MASQUE-H3, WireGuard, Aether+Psiphon, Psiphon only, Tor),
 *   one core at a time, capped at 90s per candidate, remembering the working candidate + SNI first next time.
 * - Allocates a fresh random local port per attempt unless custom ports are user-fixed in Proxy-Only mode,
 *   and never ends automatic restarts with PORT_CONFLICT.
 */
class TunnelStartOrchestrator(
    private val settingsRepo: SettingsRepository,
    private val diagnostics: DiagnosticsEngine,
    private val geoRepo: GeoResourceRepository? = null,
    private val nowMsProvider: () -> Long = System::currentTimeMillis,
    private val elapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    private val randomPortProvider: (Set<Int>) -> Int = { excluded -> allocateRandomLocalPort(excluded) },
    private val context: Context? = null,
    private val firefoxSettingsRepo: FirefoxSettingsRepository? = null,
    private val networkProfiler: NetworkProfiler? = null
) {
    private val warmupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var fxWarmupJob: Job? = null
    @Volatile
    private var lastLinkQuality: app.novavpn.core.net.diag.LinkQualityResult? = null

    private fun isUiPersian(): Boolean {
        val lang = context?.resources?.configuration?.locales?.get(0)?.language
            ?: Locale.getDefault().language
        return lang.equals("fa", ignoreCase = true)
    }

    private fun buildFirstCarrierDecision(
        profile: VpnProfile,
        netProfile: app.novavpn.core.net.NetworkProfile?,
        savedLastGood: app.novavpn.domain.model.LastGoodConnection?,
        learnedCombo: app.novavpn.domain.model.LearnedMasqueCombo?,
        networkOperatorKey: String,
        nowMs: Long
    ): CountryFallbackPolicy.FirstCarrierDecision {
        val reqCc = CountryFallbackPolicy.normalizeRequestedCountry(profile.effectiveExitCountry)
        val planStr = netProfile?.let {
            if (NetworkProfiler.recommendPlan(it, reqCc.isNotEmpty()).carrier == CarrierChoice.H3) "H3" else "H2"
        }
        val lastRec = app.novavpn.core.net.diag.NetworkKnowledgeStore.lastNetworkCarrierSuccess(networkOperatorKey, nowMs)
        val quickCarrier = savedLastGood?.let { LastGoodConnectionPolicy.carrierTag(it) }
        val learnedCarrier = learnedCombo?.let {
            when {
                it.masqueOverH2 && it.usesPsiphon -> "h2+psiphon"
                it.masqueOverH2 -> "h2"
                it.usesPsiphon -> "h3+psiphon"
                it.lastHandshakeVia.isNotBlank() -> "h3+via"
                else -> "h3"
            }
        }
        val defaultCarrier = when {
            reqCc.isNotEmpty() -> if (profile.routeChain == RouteChain.AETHER_PSIPHON && profile.masqueOverH2) "h2+psiphon" else "h3+psiphon"
            profile.masqueOverH2 -> "h2"
            else -> "h3"
        }
        return CountryFallbackPolicy.decideFirstCarrierChoice(
            requestedCountry = reqCc,
            netProfilePlan = planStr,
            lastSuccessCarrierOnNetwork = lastRec?.carrier,
            lastSuccessSni = learnedCombo?.sni?.takeIf { it.isNotBlank() },
            quickReconnectCarrier = quickCarrier,
            quickReconnectSni = savedLastGood?.sni,
            learnedSameCountryCarrier = learnedCarrier,
            learnedSameCountrySni = learnedCombo?.sni,
            defaultCarrier = defaultCarrier,
            defaultSni = profile.masqueSni.trim().ifBlank { "chatgpt.com" }
        )
    }

    private fun specForCountryCarrier(
        carrier: CountryFallbackPolicy.CountryCarrier,
        sni: String,
        ipVersion: MasqueIpVersion,
        requestedCountry: String
    ): MasqueAttemptSpec = when (carrier) {
        CountryFallbackPolicy.CountryCarrier.H3_PSIPHON -> MasqueAttemptSpec(
            sni = sni,
            masqueOverH2 = false,
            ipVersion = ipVersion,
            useFreshScan = true,
            usesPsiphon = true,
            handshakeVia = ""
        )
        CountryFallbackPolicy.CountryCarrier.H3_VIA -> MasqueAttemptSpec(
            sni = sni,
            masqueOverH2 = false,
            ipVersion = ipVersion,
            useFreshScan = true,
            usesPsiphon = true,
            handshakeVia = CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
        )
        CountryFallbackPolicy.CountryCarrier.H2_PSIPHON -> MasqueAttemptSpec(
            sni = sni,
            masqueOverH2 = true,
            ipVersion = ipVersion,
            useFreshScan = true,
            usesPsiphon = true,
            handshakeVia = ""
        )
    }

    private fun reorderRemainingSpecsForCarrier(
        remaining: MutableList<MasqueAttemptSpec>,
        nextCarrier: CountryFallbackPolicy.CountryCarrier,
        protocol: AetherProtocol,
        routeChain: RouteChain,
        fallbackSni: String,
        requestedCountry: String
    ) {
        val (matching, others) = remaining.partition { spec ->
            CountryFallbackPolicy.normalizeCarrierTag(spec.carrierTag(protocol, routeChain)) == nextCarrier.tag
        }
        remaining.clear()
        if (matching.isNotEmpty()) {
            remaining.addAll(matching)
            remaining.addAll(others)
        } else {
            remaining.add(
                specForCountryCarrier(
                    carrier = nextCarrier,
                    sni = fallbackSni,
                    ipVersion = MasqueIpVersion.V4,
                    requestedCountry = requestedCountry
                )
            )
            remaining.addAll(others)
        }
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
            val effectiveProfile: VpnProfile? = null,
            val detectedExitCountry: String? = null
        ) : SmartCandidateResult()

        data class MissingBinary(val binaryName: String, val expectedPath: String) : SmartCandidateResult()
        data class PortConflict(val port: Int) : SmartCandidateResult()
        data class Failed(
            val candidate: SmartAutoCandidate,
            val reason: String,
            val dropReason: DropReason = DropReason.CORE_EXITED,
            val suggestedFix: SuggestedFixAction = SuggestedFixAction.RUN_DIAGNOSTICS,
            val isH3NoGateway: Boolean = false,
            val isHandshakeViaFailed: Boolean = false,
            val isVerifyTrafficFailed: Boolean = false
        ) : SmartCandidateResult()
    }

    internal interface SmartAutoBackend {
        val nativeDir: File
        val workDir: File
        fun hasPsiphonBinary(): Boolean
        fun hasTorBinary(): Boolean
        fun rotatePsiphonState() {}
        suspend fun stopAll(killOrphans: Boolean = true)
        suspend fun runCandidate(
            candidate: SmartAutoCandidate,
            profile: VpnProfile,
            useQuickCache: Boolean,
            readinessTimeoutOverrideMs: Long?
        ): SmartCandidateResult

        suspend fun runCandidateWithEndpoint(
            candidate: SmartAutoCandidate,
            profile: VpnProfile,
            useQuickCache: Boolean,
            readinessTimeoutOverrideMs: Long?,
            endpointOverride: String?
        ): SmartCandidateResult = runCandidate(candidate, profile, useQuickCache, readinessTimeoutOverrideMs)
    }

    internal interface SingleRouteBackend {
        fun rotatePsiphonState() {}
        suspend fun stopAll(killOrphans: Boolean = true)
        suspend fun runAttempt(useFreshScan: Boolean): SmartCandidateResult
        suspend fun runAttemptWithSpec(
            useFreshScan: Boolean,
            attemptProfile: VpnProfile
        ): SmartCandidateResult = runAttempt(useFreshScan)

        suspend fun runAttemptWithSpecBudgeted(
            useFreshScan: Boolean,
            attemptProfile: VpnProfile,
            readinessTimeoutOverrideMs: Long? = null,
            forceQuickReconnectOverride: Boolean? = null
        ): SmartCandidateResult = runAttemptWithSpec(useFreshScan, attemptProfile)
    }

    private data class AttemptPortAllocation(
        val socksPortOverride: Int?,
        val httpPortOverride: Int?,
        val internalChainPortOverride: Int?,
        val allowAutoReplacePorts: Boolean
    )

    private fun findNextFreeLoopbackPort(startPort: Int): Int? {
        val from = startPort.coerceIn(1024, 65535)
        for (port in from..(from + 200).coerceAtMost(65535)) {
            val free = runCatching {
                java.net.ServerSocket(port, 1, java.net.InetAddress.getByName("127.0.0.1")).use { true }
            }.getOrDefault(false)
            if (free) return port
        }
        return null
    }

    private fun allocateAttemptPorts(
        settings: AppSettings,
        isAutomaticRestart: Boolean,
        previousPorts: MutableSet<Int>
    ): AttemptPortAllocation {
        val fixedProxyPorts = settings.vpnMode == VpnMode.PROXY_ONLY && settings.customPortsFixed
        if (fixedProxyPorts) {
            return AttemptPortAllocation(
                socksPortOverride = null,
                httpPortOverride = null,
                internalChainPortOverride = null,
                allowAutoReplacePorts = false
            )
        }
        val socksPort = randomPortProvider(previousPorts)
        previousPorts += socksPort
        val httpPort = if (settings.vpnMode == VpnMode.PROXY_ONLY) {
            randomPortProvider(previousPorts).also { previousPorts += it }
        } else {
            null
        }
        val defaultInternal = if (socksPort + 20 <= 65535) socksPort + 20 else socksPort - 20
        val internalPort = if (defaultInternal !in previousPorts && defaultInternal in 1024..65535) {
            defaultInternal
        } else {
            randomPortProvider(previousPorts)
        }
        previousPorts += internalPort
        return AttemptPortAllocation(
            socksPortOverride = socksPort,
            httpPortOverride = httpPort,
            internalChainPortOverride = internalPort,
            allowAutoReplacePorts = true
        )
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
        excludedRoutesOnFailover: Set<RouteChain> = emptySet(),
        networkOperatorKey: String = networkKey,
        hasGlobalIpv6: Boolean = false,
        isAutomaticRestart: Boolean = false,
        initialAttemptSpec: MasqueAttemptSpec? = null,
        firefoxSettingsOverride: FirefoxSettings? = null,
        onExitCountryFallbackNotice: ((String) -> Unit)? = null,
        onUnstableRouteFallback: ((exitCountry: String, networkOpKey: String) -> Unit)? = null,
        isPhysicalLinkHealthy: () -> Boolean = isNetworkOnline,
        waitForValidatedOnline: (suspend (Long) -> Boolean)? = null,
        dropCachedGatewayAndSni: Boolean = false
    ): CoreProbeOutcome {
        val startOverallMs = elapsedMsProvider()
        val isFirefoxSession = RouteChain.isFirefoxRoute(profile.routeChain) || firefoxSettingsOverride != null
        val resolvedFxSettings = if (isFirefoxSession) {
            (firefoxSettingsOverride ?: firefoxSettingsRepo?.getSettings() ?: FirefoxSettings()).normalized()
        } else {
            null
        }
        val effectiveProfile = if (resolvedFxSettings != null) {
            resolvedFxSettings.toTransientProfile()
        } else {
            profile
        }

        var effectiveSettings = settings
        var effectiveDropCached = dropCachedGatewayAndSni
        var effectiveUseFreshScan = useFreshScan
        var preProfileH3NotViable = false

        val currentSimSubId = context?.let { NetworkProfiler.readActiveDataSimSubId(it) }
        val currentTransportLabel = context?.let { NetworkProfiler.readActiveTransportLabel(it) } ?: "unknown"
        val isManualRouteChoice = effectiveProfile.routeChain != RouteChain.SMART_AUTO
        val usedAttemptPorts = mutableSetOf<Int>()

        val preReqExitCc = CountryFallbackPolicy.normalizeRequestedCountry(effectiveProfile.effectiveExitCountry)
        val lastGoodKey = LastGoodConnectionPolicy.networkKey(networkOperatorKey, currentTransportLabel, preReqExitCc)
        val rawSavedLastGood = effectiveSettings.lastGoodConnections[lastGoodKey]
        val savedLastGood = rawSavedLastGood?.takeIf {
            LastGoodConnectionPolicy.isCompatibleWithRequestedCountry(it, preReqExitCc)
        }
        val preCachedNetProf = networkProfiler?.cached(networkOperatorKey) ?: networkProfiler?.latestProfile?.value
        val preLearnedForCountry = app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
            existing = effectiveSettings.learnedMasqueCombos,
            key = networkOperatorKey,
            requestedCountry = preReqExitCc
        )
        val slowPsiphonInSession = java.util.concurrent.atomic.AtomicBoolean(false)
        val psiphonMeasuredCallback: (String, Long) -> Unit = { _, durationMs ->
            if (durationMs > app.novavpn.core.process.PsiphonHealthTracker.SLOW_THRESHOLD_MS) {
                slowPsiphonInSession.set(true)
            }
        }
        val usesMasqueForProfile = MasqueFallbackLadder.usesMasqueLadder(effectiveProfile.routeChain, effectiveProfile.aetherProtocol)
        var activeCarrierDecision = if (usesMasqueForProfile && !isFirefoxSession) {
            buildFirstCarrierDecision(
                profile = effectiveProfile,
                netProfile = preCachedNetProf,
                savedLastGood = savedLastGood,
                learnedCombo = preLearnedForCountry,
                networkOperatorKey = networkOperatorKey,
                nowMs = nowMsProvider()
            ).also { dec ->
                LogRepository.i("TunnelStart", CountryFallbackPolicy.formatFirstCarrierChoiceLog(dec))
                if (!dec.allowQuickReconnect && dec.rejectQuickReconnectReason != null && savedLastGood != null) {
                    LogRepository.i("TunnelStart", "FirstCarrierChoice quick_reconnect rejected reason=${dec.rejectQuickReconnectReason}")
                }
            }
        } else null
        var effectiveInitialAttemptSpec = initialAttemptSpec?.takeUnless { initSpec ->
            val rejectReason = activeCarrierDecision?.rejectQuickReconnectReason
            if (rejectReason != null && activeCarrierDecision != null) {
                val decIsH2 = activeCarrierDecision!!.carrier.startsWith("h2")
                initSpec.masqueOverH2 != decIsH2
            } else {
                false
            }
        }
        if (effectiveInitialAttemptSpec == null && initialAttemptSpec != null && activeCarrierDecision?.rejectQuickReconnectReason != null) {
            LogRepository.i(
                "TunnelStart",
                "FirstCarrierChoice rejected conflicting initialAttemptSpec (${initialAttemptSpec.sni}) reason=${activeCarrierDecision?.rejectQuickReconnectReason}"
            )
        }
        val preH3BlockedMark = LearnedComboPolicy.isH3Blocked(
            effectiveSettings.learnedMasqueCombos[networkOperatorKey],
            nowMsProvider()
        )
        val preQuicDead = preCachedNetProf != null &&
            !preCachedNetProf.quicReachable &&
            preCachedNetProf.quicAnsweredEndpoints.isEmpty() &&
            preCachedNetProf.h3StunOpenerOk != true
        val lastGoodIsH3 = savedLastGood != null &&
            !savedLastGood.masqueOverH2 &&
            MasqueFallbackLadder.usesMasqueLadder(savedLastGood.route, savedLastGood.protocol)
        val lastGoodIsWg = savedLastGood != null &&
            (savedLastGood.protocol == AetherProtocol.WIREGUARD || savedLastGood.protocol == AetherProtocol.WARP_IN_WARP)
        val lastGoodWgSuspicious = lastGoodIsWg && LearnedComboPolicy.isWgSuspicious(networkOperatorKey, nowMsProvider())
        val lastGoodIncompatibleWithCountry = preReqExitCc.isNotEmpty() && savedLastGood != null && (
            lastGoodIsWg || (
                savedLastGood.masqueOverH2 &&
                    savedLastGood.route != RouteChain.AETHER_PSIPHON &&
                    savedLastGood.route != RouteChain.PSIPHON_ONLY &&
                    savedLastGood.route != RouteChain.PSIPHON_REVERSE &&
                    !RouteChain.isFirefoxRoute(savedLastGood.route)
                )
            )
        val skipLastGoodForDeadH3 = lastGoodIsH3 && (preH3BlockedMark || preQuicDead)
        val skipLastGoodForCarrierPlan = savedLastGood != null &&
            activeCarrierDecision != null &&
            !activeCarrierDecision!!.allowQuickReconnect &&
            activeCarrierDecision!!.rejectQuickReconnectReason != null
        if (skipLastGoodForDeadH3 || lastGoodWgSuspicious || lastGoodIncompatibleWithCountry || skipLastGoodForCarrierPlan) {
            val skipReason = when {
                skipLastGoodForCarrierPlan -> activeCarrierDecision?.rejectQuickReconnectReason ?: "carrier_plan_conflict"
                skipLastGoodForDeadH3 -> "h3_blocked_or_quic_dead"
                lastGoodWgSuspicious -> "wg_data_plane_suspicious"
                else -> "exit_country_incompatible"
            }
            LogRepository.i(
                "TunnelStart",
                "reuse_last_good skipped: $skipReason ms=0 op=$networkOperatorKey key=$lastGoodKey"
            )
            effectiveDropCached = true
            effectiveUseFreshScan = true
        }
        val shouldPreProfile = networkProfiler != null &&
            !isFirefoxSession &&
            effectiveProfile.routeChain != RouteChain.AETHER_FIREFOX &&
            (effectiveProfile.routeChain == RouteChain.SMART_AUTO ||
                MasqueFallbackLadder.supportsCarrierAlternation(
                    effectiveProfile.routeChain,
                    effectiveProfile.aetherProtocol
                ))
        var preProfileDurationMs = 0L
        var parallelPreProfile: app.novavpn.core.net.NetworkProfile? = null
        var reusedFailedAfterHandshake = false
        val canTryLastGood = !useFreshScan &&
            !effectiveDropCached &&
            !isFirefoxSession &&
            effectiveProfile.routeChain != RouteChain.AETHER_FIREFOX &&
            !isCancelled() &&
            LastGoodConnectionPolicy.isEligible(savedLastGood, nowMsProvider()) &&
            savedLastGood != null &&
            LastGoodConnectionPolicy.isCompatibleWithProfile(effectiveProfile, savedLastGood)

        lastLinkQuality = null
        if (canTryLastGood && savedLastGood != null) {
            val etaMs = app.novavpn.core.net.diag.DiagnosticReportBuilder.medianEtaMs(networkOperatorKey)
            onProbeProgress(RouteTimeoutBudgets.formatStageMessageFa(RouteTimeoutBudgets.ConnectStage.HANDSHAKE, etaMs))
            var reused: CoreProbeOutcome? = null
            coroutineScope {
                // C3: Run NetProfile in parallel with reuse_last_good instead of sequentially after failure.
                val preProfileJob = if (shouldPreProfile) {
                    async(Dispatchers.IO) {
                        val t0 = elapsedMsProvider()
                        val linkHealthy = if (isPhysicalLinkHealthy()) {
                            true
                        } else {
                            waitForValidatedOnline?.invoke(PRE_PROFILE_LINK_WAIT_MS) ?: isPhysicalLinkHealthy()
                        }
                        if (!linkHealthy || isCancelled()) {
                            null
                        } else {
                            val sniForProbe = MasqueFallbackLadder.normalizeSniToken(effectiveProfile.masqueSni)
                            try {
                                withTimeoutOrNull(PRE_PROFILE_TIMEOUT_MS) {
                                    networkProfiler!!.profile(
                                        operatorKey = networkOperatorKey,
                                        force = false,
                                        masqueSni = sniForProbe
                                    )
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                LogRepository.w(NetworkProfiler.LOG_TAG, "pre-connect profile failed: ${t.message}")
                                null
                            } finally {
                                preProfileDurationMs = (elapsedMsProvider() - t0).coerceAtLeast(0L)
                            }
                        }
                    }
                } else null

                // E2: Run bounded link quality probe in parallel with NetProfile (zero marks, timeout multiplier only).
                val linkQualityJob = async(Dispatchers.IO) {
                    if (isCancelled() || !isPhysicalLinkHealthy()) null
                    else runCatching { app.novavpn.core.net.diag.LinkQualityProbe.measure() }.getOrNull()
                }
                reused = tryReuseLastGoodConnection(
                    coreManager = coreManager,
                    settings = effectiveSettings,
                    baseProfile = effectiveProfile,
                    lastGood = savedLastGood,
                    lastGoodKey = lastGoodKey,
                    networkKey = networkKey,
                    networkOperatorKey = networkOperatorKey,
                    transportLabel = currentTransportLabel,
                    simSubId = currentSimSubId,
                    usedAttemptPorts = usedAttemptPorts,
                    startOverallMs = startOverallMs,
                    isAutomaticRestart = isAutomaticRestart,
                    verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
                    isPhysicalLinkHealthy = isPhysicalLinkHealthy,
                    isCancelled = isCancelled,
                    onProbeProgress = onProbeProgress,
                    onPostHandshakeFailure = { reusedFailedAfterHandshake = true },
                    onPsiphonStartupMeasured = psiphonMeasuredCallback
                )
                if (reused != null) {
                    preProfileJob?.cancel()
                    linkQualityJob.cancel()
                } else if (reusedFailedAfterHandshake) {
                    // C3: After post-handshake failure, skip waiting for a fresh NetProfile; reuse cache.
                    preProfileJob?.cancel()
                    linkQualityJob.cancel()
                    parallelPreProfile = networkProfiler?.cached(networkOperatorKey)
                } else if (preProfileJob != null) {
                    parallelPreProfile = runCatching { preProfileJob.await() }.getOrNull()
                    val lq = runCatching { withTimeoutOrNull(300L) { linkQualityJob.await() } }.getOrNull()
                    if (lq != null) {
                        lastLinkQuality = lq
                        if (lq.isUnstable) {
                            val scaled = app.novavpn.core.net.diag.LinkQualityProbe.scaleTimeoutMs(
                                baseTimeoutMs = RouteTimeoutBudgets.H3_VIA_INITIAL_MS,
                                quality = lq
                            )
                            LogRepository.i(
                                "LinkQuality",
                                "NETWORK_UNSTABLE loss=${"%.1f".format(lq.lossPercent)}% jitter=${"%.0f".format(lq.jitterMs)}ms scaledBudgetMs=$scaled persisted=none"
                            )
                        }
                    }
                    linkQualityJob.cancel()
                } else {
                    linkQualityJob.cancel()
                }
            }
            if (reused != null) {
                return if (reused is CoreProbeOutcome.Ready) {
                    reused.copy(profileScanMs = preProfileDurationMs)
                } else {
                    reused
                }
            }
            effectiveDropCached = true
            effectiveUseFreshScan = true
            effectiveSettings = runCatching { settingsRepo.getSettings() }.getOrDefault(effectiveSettings)
        }

        if (shouldPreProfile && !reusedFailedAfterHandshake) {
            val prof = parallelPreProfile ?: run {
                val linkHealthy = if (isPhysicalLinkHealthy()) {
                    true
                } else {
                    waitForValidatedOnline?.invoke(PRE_PROFILE_LINK_WAIT_MS) ?: isPhysicalLinkHealthy()
                }
                if (linkHealthy && !isCancelled()) {
                    val t0 = elapsedMsProvider()
                    val sniForProbe = MasqueFallbackLadder.normalizeSniToken(effectiveProfile.masqueSni)
                    try {
                        withTimeoutOrNull(PRE_PROFILE_TIMEOUT_MS) {
                            networkProfiler!!.profile(
                                operatorKey = networkOperatorKey,
                                force = false,
                                masqueSni = sniForProbe
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        LogRepository.w(NetworkProfiler.LOG_TAG, "pre-connect profile failed: ${t.message}")
                        null
                    } finally {
                        preProfileDurationMs = (elapsedMsProvider() - t0).coerceAtLeast(0L)
                    }
                } else {
                    if (!linkHealthy) {
                        LogRepository.i(NetworkProfiler.LOG_TAG, "skipped pre-profile while link down/unvalidated")
                    }
                    null
                }
            }
            if (prof != null) {
                val existingCombo = preLearnedForCountry ?: effectiveSettings.learnedMasqueCombos[networkOperatorKey]
                val decision = NetworkProfiler.resolveH3Policy(
                    profile = prof,
                    learnedCombo = existingCombo,
                    operatorKey = networkOperatorKey,
                    simSubId = currentSimSubId,
                    transport = currentTransportLabel,
                    nowMs = nowMsProvider(),
                    isManualChoice = isManualRouteChoice
                )
                if (decision.disagreedWithHistory) {
                    LogRepository.i(
                        NetworkProfiler.LOG_TAG,
                        "profile disagrees with history (operatorKey=$networkOperatorKey, sim=$currentSimSubId, transport=$currentTransportLabel)"
                    )
                } else if (decision.blockH3 && effectiveProfile.routeChain == RouteChain.SMART_AUTO) {
                    preProfileH3NotViable = true
                    LogRepository.i(
                        NetworkProfiler.LOG_TAG,
                        "plan skipped h3 (saved ~45s) on $networkOperatorKey"
                    )
                } else if (!prof.quicReachable && isManualRouteChoice) {
                    LogRepository.i(
                        NetworkProfiler.LOG_TAG,
                        "network profile indicates H3 not viable on $networkOperatorKey (manual choice wins)"
                    )
                }
                if (usesMasqueForProfile && !isFirefoxSession) {
                    val updatedDecision = buildFirstCarrierDecision(
                        profile = effectiveProfile,
                        netProfile = prof,
                        savedLastGood = if (effectiveDropCached) null else savedLastGood,
                        learnedCombo = if (effectiveDropCached) null else preLearnedForCountry,
                        networkOperatorKey = networkOperatorKey,
                        nowMs = nowMsProvider()
                    )
                    activeCarrierDecision = updatedDecision
                    LogRepository.i("TunnelStart", CountryFallbackPolicy.formatFirstCarrierChoiceLog(updatedDecision))
                    if (updatedDecision.rejectQuickReconnectReason != null) {
                        effectiveInitialAttemptSpec = effectiveInitialAttemptSpec?.takeUnless { initSpec ->
                            val decIsH2 = updatedDecision.carrier.startsWith("h2")
                            initSpec.masqueOverH2 != decIsH2
                        }
                    }
                }
            }
        }

        val learnedForOp = preLearnedForCountry ?: effectiveSettings.learnedMasqueCombos[networkOperatorKey]
        val hasLearnedH3Success = LearnedComboPolicy.hasFreshH3Success(
            combo = learnedForOp,
            networkOperatorKey = networkOperatorKey,
            simSubId = currentSimSubId,
            transport = currentTransportLabel,
            nowMs = nowMsProvider()
        )
        val h3AbortThreshold = if (preProfileH3NotViable || !hasLearnedH3Success) {
            1
        } else {
            CoreProcessManager.NO_GATEWAY_ABORT_THRESHOLD
        }

        val compiledGeo = geoRepo?.compileRulesForProfile(
            profile = effectiveProfile,
            settings = effectiveSettings,
            effectiveRoute = effectiveProfile.routeChain,
            connectInProgress = true
        ) ?: GeoDatParser.CompiledProfileGeoRules()
        if (compiledGeo.directRules.isNotEmpty() || compiledGeo.blockRules.isNotEmpty()) {
            LogRepository.i(
                "GeoResources",
                "Compiled geo rules: direct=${compiledGeo.directRules.size}, block=${compiledGeo.blockRules.size}"
            )
        }

        if (effectiveProfile.routeChain == RouteChain.SMART_AUTO) {
            val backend = createRealSmartAutoBackend(
                coreManager = coreManager,
                settings = effectiveSettings,
                compiledGeo = compiledGeo,
                isAutomaticRestart = isAutomaticRestart,
                usedAttemptPorts = usedAttemptPorts,
                isCancelled = isCancelled,
                h3NoGatewayAbortThreshold = h3AbortThreshold,
                isPhysicalLinkHealthy = isPhysicalLinkHealthy,
                networkOperatorKey = networkOperatorKey,
                onPsiphonStartupMeasured = psiphonMeasuredCallback
            )
            return executeSmartAuto(
                backend = backend,
                settings = effectiveSettings,
                profile = effectiveProfile,
                networkKey = networkKey,
                useFreshScan = effectiveUseFreshScan,
                hadBeenConnectedOnce = hadBeenConnectedOnce,
                isNetworkOnline = isNetworkOnline,
                waitForOnline = waitForOnline,
                compiledGeo = compiledGeo,
                startOverallMs = startOverallMs,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
                excludedRoutesOnFailover = excludedRoutesOnFailover,
                networkOperatorKey = networkOperatorKey,
                hasGlobalIpv6 = hasGlobalIpv6,
                isAutomaticRestart = isAutomaticRestart,
                initialAttemptSpec = effectiveInitialAttemptSpec,
                onExitCountryFallbackNotice = onExitCountryFallbackNotice,
                onUnstableRouteFallback = onUnstableRouteFallback,
                dropCachedGatewayAndSni = effectiveDropCached,
                preferredFirstCarrier = activeCarrierDecision?.carrier,
                slowPsiphonInSession = slowPsiphonInSession
            )
        }

        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val workDir = coreManager.workDir()

        if (RouteChain.isFirefoxRoute(effectiveProfile.routeChain)) {
            val ctx = context ?: return CoreProbeOutcome.Failure(
                DropReason.INVALID_CONFIG,
                "Application context unavailable for Firefox VPN.",
                SuggestedFixAction.NONE
            )
            if (Fx.accountCount(ctx) == 0) {
                return CoreProbeOutcome.Failure(
                    DropReason.INVALID_CONFIG,
                    ctx.getString(R.string.fx_err_no_account),
                    SuggestedFixAction.NONE
                )
            }
            val fxBin = File(nativeDir, "libfxcore.so")
            if (!fxBin.exists() || !fxBin.canExecute()) {
                return CoreProbeOutcome.Failure(
                    DropReason.MISSING_BINARY,
                    "Native binary missing: libfxcore.so (${fxBin.absolutePath}).",
                    SuggestedFixAction.NONE
                )
            }
            if (resolvedFxSettings?.viaAether == true) {
                val aetherBin = File(nativeDir, "libaether.so")
                if (!aetherBin.exists() || !aetherBin.canExecute()) {
                    return CoreProbeOutcome.Failure(
                        DropReason.MISSING_BINARY,
                        "Native binary missing: libaether.so (${aetherBin.absolutePath}).",
                        SuggestedFixAction.NONE
                    )
                }
            }
        }

        val singleBackend = object : SingleRouteBackend {
            override fun rotatePsiphonState() {
                coreManager.rotatePsiphonStateForFreshRetry(workDir)
            }

            override suspend fun stopAll(killOrphans: Boolean) {
                coreManager.stopAll(killOrphans = killOrphans)
            }

            override suspend fun runAttempt(useFreshScan: Boolean): SmartCandidateResult =
                runAttemptWithSpec(useFreshScan = useFreshScan, attemptProfile = effectiveProfile)

            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): SmartCandidateResult = runAttemptWithSpecBudgeted(
                useFreshScan = useFreshScan,
                attemptProfile = attemptProfile,
                readinessTimeoutOverrideMs = null,
                forceQuickReconnectOverride = null
            )

            override suspend fun runAttemptWithSpecBudgeted(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile,
                readinessTimeoutOverrideMs: Long?,
                forceQuickReconnectOverride: Boolean?
            ): SmartCandidateResult {
                val candidate = SmartAutoCandidate(
                    route = attemptProfile.routeChain,
                    protocol = attemptProfile.aetherProtocol,
                    masqueOverH2 = attemptProfile.masqueOverH2,
                    tlsFragment = attemptProfile.tlsFragment
                )
                if (isCancelled()) {
                    return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED, SuggestedFixAction.NONE)
                }
                if (attemptProfile.routeChain == RouteChain.FIREFOX) {
                    val ctx = context!!
                    val fxSettings = resolvedFxSettings ?: FirefoxSettings()
                    val fixedFxProxyPort = settings.vpnMode == VpnMode.PROXY_ONLY && settings.customPortsFixed
                    val dedicatedFxPort = if (fixedFxProxyPort) {
                        settings.localSocksPort
                    } else {
                        Fx.resolveDedicatedSessionPort(
                            appSocksPort = settings.localSocksPort,
                            appHttpPort = settings.localHttpPort,
                            excluded = usedAttemptPorts
                        )
                    }
                    usedAttemptPorts += dedicatedFxPort
                    val attemptStart = elapsedMsProvider()
                    return startAndAwaitFirefoxCore(
                        coreManager = coreManager,
                        ctx = ctx,
                        settings = settings,
                        profile = attemptProfile,
                        fxSettings = fxSettings,
                        bindHost = bindHost,
                        requestedSocksPort = dedicatedFxPort,
                        requestedHttpPort = if (settings.vpnMode == VpnMode.PROXY_ONLY) dedicatedFxPort else null,
                        upstream = null,
                        candidate = candidate,
                        route = RouteChain.FIREFOX,
                        usedAttemptPorts = usedAttemptPorts,
                        workDir = workDir,
                        nativeDir = nativeDir,
                        stopExistingFirst = true,
                        isCancelled = isCancelled,
                        onProbeProgress = onProbeProgress,
                        attemptStartMs = attemptStart,
                        detectedEndpoint = null
                    )
                }

                val isAetherFirefox = attemptProfile.routeChain == RouteChain.AETHER_FIREFOX
                val forceQuick = forceQuickReconnectOverride
                    ?: (!useFreshScan && settings.preferLastGoodGateway && attemptProfile.customEndpoint.isBlank())
                val portAlloc = allocateAttemptPorts(settings, isAutomaticRestart, usedAttemptPorts)

                fun buildForPorts(
                    socksPort: Int?,
                    httpPort: Int?,
                    internalChainPort: Int?
                ): Result<BuiltLaunchPlan> {
                    if (isAetherFirefox) {
                        val aetherProfile = attemptProfile.copy(
                            routeChain = RouteChain.AETHER,
                            masqueOverH2 = true
                        )
                        val aetherPort = socksPort ?: internalChainPort
                            ?: randomPortProvider(usedAttemptPorts + setOf(settings.localSocksPort, settings.localHttpPort))
                        return AetherCommandBuilder.build(
                            nativeDir = nativeDir,
                            workDir = workDir,
                            profile = aetherProfile,
                            settings = settings,
                            resolvedRoute = RouteChain.AETHER,
                            useFreshScan = useFreshScan,
                            sessionAuth = null,
                            nonVpnDnsServers = nonVpnDns,
                            psiphonSlot = coreManager.psiphonSlot,
                            extraCompiledDirectRules = compiledGeo.directRules,
                            extraCompiledBlockRules = compiledGeo.blockRules,
                            forceQuickReconnect = forceQuick,
                            socksPortOverride = aetherPort,
                            httpPortOverride = null,
                            internalChainPortOverride = null
                        )
                    }
                    return AetherCommandBuilder.build(
                        nativeDir = nativeDir,
                        workDir = workDir,
                        profile = attemptProfile,
                        settings = settings,
                        resolvedRoute = attemptProfile.routeChain,
                        useFreshScan = useFreshScan,
                        sessionAuth = null,
                        nonVpnDnsServers = nonVpnDns,
                        psiphonSlot = coreManager.psiphonSlot,
                        extraCompiledDirectRules = compiledGeo.directRules,
                        extraCompiledBlockRules = compiledGeo.blockRules,
                        forceQuickReconnect = forceQuick,
                        readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                        socksPortOverride = socksPort,
                        httpPortOverride = httpPort,
                        internalChainPortOverride = internalChainPort
                    )
                }

                val planResult = buildForPorts(
                    portAlloc.socksPortOverride ?: if (isAetherFirefox) randomPortProvider(usedAttemptPorts) else null,
                    if (isAetherFirefox) null else portAlloc.httpPortOverride,
                    portAlloc.internalChainPortOverride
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
                if (isAetherFirefox) {
                    onProbeProgress(context?.getString(R.string.fx_stage_aether) ?: "Crossing Aether…")
                }
                return when (
                    val res = coreManager.startPlan(
                        plan = plan,
                        bindHost = if (isAetherFirefox) "127.0.0.1" else bindHost,
                        cleanupOrphans = true,
                        debugConnections = effectiveSettings.debugConnections,
                        allowAutoReplacePorts = if (isAetherFirefox) true else portAlloc.allowAutoReplacePorts,
                        rebuildPlanWithPorts = { newSocks, newHttp, newInternal ->
                            buildForPorts(newSocks, newHttp, newInternal)
                        },
                        h3NoGatewayAbortThreshold = if (readinessTimeoutOverrideMs != null) 1 else h3AbortThreshold,
                        isPhysicalLinkHealthy = isPhysicalLinkHealthy,
                        networkOperatorKey = networkOperatorKey,
                        onPsiphonStartupMeasured = psiphonMeasuredCallback
                    )
                ) {
                    is CoreStartResult.Ready -> {
                        if (isAetherFirefox) {
                            val ctx = context!!
                            val fxSettings = (resolvedFxSettings ?: FirefoxSettings())
                                .copy(viaAether = true, transport = "h2")
                                .normalized()
                            val dedicatedFxPort = Fx.resolveDedicatedSessionPort(
                                appSocksPort = settings.localSocksPort,
                                appHttpPort = settings.localHttpPort,
                                excluded = usedAttemptPorts + res.socksPort
                            )
                            usedAttemptPorts += dedicatedFxPort
                            startAndAwaitFirefoxCore(
                                coreManager = coreManager,
                                ctx = ctx,
                                settings = settings,
                                profile = attemptProfile,
                                fxSettings = fxSettings,
                                bindHost = bindHost,
                                requestedSocksPort = dedicatedFxPort,
                                requestedHttpPort = if (settings.vpnMode == VpnMode.PROXY_ONLY) dedicatedFxPort else null,
                                upstream = "127.0.0.1:${res.socksPort}",
                                candidate = candidate,
                                route = RouteChain.AETHER_FIREFOX,
                                usedAttemptPorts = usedAttemptPorts,
                                workDir = workDir,
                                nativeDir = nativeDir,
                                stopExistingFirst = false,
                                isCancelled = isCancelled,
                                onProbeProgress = onProbeProgress,
                                attemptStartMs = attemptStart,
                                detectedEndpoint = res.detectedEndpoint
                            )
                        } else {
                            val elapsed = (elapsedMsProvider() - attemptStart).coerceAtLeast(1L)
                            LogRepository.i("Timing", "Core ready (${attemptProfile.routeChain.name}) in ${elapsed}ms")
                            SmartCandidateResult.Success(
                                candidate = candidate,
                                route = attemptProfile.routeChain,
                                plan = plan.copy(finalSocksPort = res.socksPort, finalHttpPort = res.httpPort),
                                socksPort = res.socksPort,
                                httpPort = res.httpPort,
                                auth = plan.sessionAuth,
                                detectedEndpoint = res.detectedEndpoint,
                                connectElapsedMs = elapsed,
                                pingMs = null,
                                usedSavedEndpoint = false,
                                usedQuickCache = forceQuick,
                                effectiveProfile = attemptProfile,
                                detectedExitCountry = res.detectedExitCountry
                            )
                        }
                    }
                    is CoreStartResult.MissingBinary -> SmartCandidateResult.MissingBinary(res.binaryName, res.expectedPath)
                    is CoreStartResult.PortConflict -> SmartCandidateResult.PortConflict(res.port)
                    is CoreStartResult.TimedOut -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT
                    )
                    is CoreStartResult.H3NoGateway -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        isH3NoGateway = true
                    )
                    is CoreStartResult.HandshakeViaFailed -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        isHandshakeViaFailed = true
                    )
                    is CoreStartResult.Failed -> SmartCandidateResult.Failed(candidate, res.reason)
                }
            }
        }

        if (RouteChain.isFirefoxRoute(effectiveProfile.routeChain)) {
            return runFirefoxWithFallback(
                backend = singleBackend,
                profile = effectiveProfile,
                fxSettings = resolvedFxSettings ?: FirefoxSettings(),
                networkKey = networkKey,
                useFreshScan = useFreshScan,
                hadBeenConnectedOnce = hadBeenConnectedOnce,
                compiledGeo = compiledGeo,
                isNetworkOnline = isNetworkOnline,
                waitForOnline = waitForOnline,
                isCancelled = isCancelled,
                onProbeProgress = onProbeProgress,
                verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart
            )
        }

        return executeSingleRouteRetry(
            backend = singleBackend,
            profile = effectiveProfile,
            networkKey = networkKey,
            useFreshScan = effectiveUseFreshScan,
            hadBeenConnectedOnce = hadBeenConnectedOnce,
            compiledGeo = compiledGeo,
            startOverallMs = startOverallMs,
            isNetworkOnline = isNetworkOnline,
            waitForOnline = waitForOnline,
            isCancelled = isCancelled,
            onProbeProgress = onProbeProgress,
            settings = effectiveSettings,
            verifyHttpsAfterCoreStart = verifyHttpsAfterCoreStart,
            networkOperatorKey = networkOperatorKey,
            hasGlobalIpv6 = hasGlobalIpv6,
            isAutomaticRestart = isAutomaticRestart,
            initialAttemptSpec = effectiveInitialAttemptSpec,
            fxSettings = resolvedFxSettings,
            onExitCountryFallbackNotice = onExitCountryFallbackNotice,
            onUnstableRouteFallback = onUnstableRouteFallback,
            dropCachedGatewayAndSni = effectiveDropCached,
            preferredFirstCarrier = activeCarrierDecision?.carrier,
            slowPsiphonInSession = slowPsiphonInSession
        )
    }

    private suspend fun tryReuseLastGoodConnection(
        coreManager: CoreProcessManager,
        settings: AppSettings,
        baseProfile: VpnProfile,
        lastGood: app.novavpn.domain.model.LastGoodConnection,
        lastGoodKey: String,
        networkKey: String,
        networkOperatorKey: String,
        transportLabel: String,
        simSubId: Int?,
        usedAttemptPorts: MutableSet<Int>,
        startOverallMs: Long,
        isAutomaticRestart: Boolean,
        verifyHttpsAfterCoreStart: Boolean,
        isPhysicalLinkHealthy: () -> Boolean,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        onPostHandshakeFailure: () -> Unit = {},
        onPsiphonStartupMeasured: ((country: String, durationMs: Long) -> Unit)? = null
    ): CoreProbeOutcome? {
        var budgetMs = LastGoodConnectionPolicy.budgetMsFor(lastGood)
        var budgetExtended = false
        val attemptStartMs = elapsedMsProvider()
        val attemptProfile = LastGoodConnectionPolicy.applyToProfile(baseProfile, lastGood)
        val attemptSpec = LastGoodConnectionPolicy.toAttemptSpec(lastGood)
        val epOverride = LastGoodConnectionPolicy.endpointOverrideFor(lastGood)
        val carrierTag = LastGoodConnectionPolicy.carrierTag(lastGood)
        val carrierDesc = describeCarrier(lastGood.route, attemptProfile)
        val sniLabel = attemptSpec.sni.ifBlank { "default" }
        val viaLabel = attemptSpec.handshakeVia.ifBlank { "none" }
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val nonVpnDns = coreManager.nonVpnDnsServers()
        val nativeDir = coreManager.nativeDir()
        val workDir = coreManager.workDir()
        val compiledGeo = geoRepo?.compileRulesForProfile(
            profile = attemptProfile,
            settings = settings,
            effectiveRoute = lastGood.route,
            connectInProgress = true
        ) ?: GeoDatParser.CompiledProfileGeoRules()

        onProbeProgress("Reconnecting with last good route ($carrierTag)…")

        val portAlloc = allocateAttemptPorts(settings, isAutomaticRestart, usedAttemptPorts)
        fun buildForPorts(
            socksPort: Int?,
            httpPort: Int?,
            internalChainPort: Int?
        ): Result<BuiltLaunchPlan> = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = attemptProfile,
            settings = settings,
            resolvedRoute = lastGood.route,
            useFreshScan = false,
            sessionAuth = null,
            nonVpnDnsServers = nonVpnDns,
            psiphonSlot = coreManager.psiphonSlot,
            extraCompiledDirectRules = compiledGeo.directRules,
            extraCompiledBlockRules = compiledGeo.blockRules,
            forceQuickReconnect = epOverride == null,
            endpointOverride = epOverride,
            readinessTimeoutOverrideMs = budgetMs,
            socksPortOverride = socksPort,
            httpPortOverride = httpPort,
            internalChainPortOverride = internalChainPort
        )

        val planResult = buildForPorts(
            portAlloc.socksPortOverride,
            portAlloc.httpPortOverride,
            portAlloc.internalChainPortOverride
        )
        if (planResult.isFailure) {
            val elapsedMs = (elapsedMsProvider() - attemptStartMs).coerceAtLeast(0L)
            val reason = planResult.exceptionOrNull()?.message ?: "invalid_plan"
            runCatching {
                settingsRepo.updateSettings { s ->
                    s.copy(
                        lastGoodConnections = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordLastGoodFailure(
                            s.lastGoodConnections,
                            lastGoodKey,
                            nowMsProvider()
                        )
                    )
                }
            }
            LogRepository.w(
                "TunnelStart",
                "reuse_last_good fail ms=$elapsedMs carrier=$carrierTag sni=$sniLabel via=$viaLabel ep=${epOverride ?: "cache"} reason=$reason"
            )
            return null
        }

        val plan = planResult.getOrThrow()
        var readyResult: CoreStartResult.Ready? = null
        var failureReason: String? = null
        var linkOk = true
        var sawHandoffProgress = false
        var trafficProbeMs = 0L
        var transientExitRetries = 0
        val budgetLock = Any()

        while (true) {
            val activeBudgetMs = synchronized(budgetLock) { budgetMs }
            val deadlineMs = java.util.concurrent.atomic.AtomicLong(elapsedMsProvider() + activeBudgetMs)
            try {
                coroutineScope {
                    val linkProbeJob = async(Dispatchers.IO) {
                        runCatching { isPhysicalLinkHealthy() }.getOrDefault(true)
                    }
                    val attemptJob = async {
                        val startRes = coreManager.startPlan(
                            plan = plan,
                            bindHost = bindHost,
                            cleanupOrphans = true,
                            debugConnections = settings.debugConnections,
                            allowAutoReplacePorts = portAlloc.allowAutoReplacePorts,
                            rebuildPlanWithPorts = { newSocks, newHttp, newInternal ->
                                buildForPorts(newSocks, newHttp, newInternal)
                            },
                            h3NoGatewayAbortThreshold = 1,
                            isPhysicalLinkHealthy = isPhysicalLinkHealthy,
                            onHandoffProgress = { stage ->
                                sawHandoffProgress = true
                                synchronized(budgetLock) {
                                    val (nextBudget, extended) = RouteTimeoutBudgets.extendBudgetIfEligible(
                                        currentBudgetMs = budgetMs,
                                        alreadyExtended = budgetExtended,
                                        progressStage = stage,
                                        logTag = "TunnelStart"
                                    )
                                    if (extended && !budgetExtended) {
                                        budgetMs = nextBudget
                                        budgetExtended = true
                                        deadlineMs.set(attemptStartMs + nextBudget)
                                    }
                                }
                            },
                            networkOperatorKey = networkOperatorKey,
                            onPsiphonStartupMeasured = onPsiphonStartupMeasured
                        )
                        if (startRes !is CoreStartResult.Ready) {
                            failureReason = when (startRes) {
                                is CoreStartResult.TimedOut -> "core_timeout"
                                is CoreStartResult.Failed -> startRes.reason
                                is CoreStartResult.MissingBinary -> "missing_binary:${startRes.binaryName}"
                                is CoreStartResult.PortConflict -> "port_conflict:${startRes.port}"
                                else -> "core_failed"
                            }
                            return@async false
                        }
                        if (verifyHttpsAfterCoreStart && !isCancelled()) {
                            onProbeProgress(RouteTimeoutBudgets.formatStageMessageFa(RouteTimeoutBudgets.ConnectStage.VERIFY_TRAFFIC))
                            val pStart = elapsedMsProvider()
                            val check = diagnostics.verifyTunnelTraffic(
                                socksPort = startRes.socksPort,
                                auth = plan.sessionAuth,
                                route = lastGood.route.name,
                                maxAttemptsPerEndpoint = 1,
                                fastFailOnFirstTimeout = true,
                                parallelFirstSuccess = true
                            )
                            trafficProbeMs = (elapsedMsProvider() - pStart).coerceAtLeast(0L)
                            if (check.isFailure) {
                                failureReason = check.exceptionOrNull()?.message ?: "traffic_check_failed"
                                return@async false
                            }
                        }
                        readyResult = startRes
                        true
                    }
                    // C1: Dynamic soft-deadline watcher honors 30s -> 50s extension while handoff progresses.
                    val watcherJob = launch {
                        while (!attemptJob.isCompleted) {
                            if (elapsedMsProvider() >= deadlineMs.get()) {
                                val effectiveBudget = synchronized(budgetLock) { budgetMs }
                                failureReason = "budget_timeout_${effectiveBudget}ms"
                                attemptJob.cancel()
                                break
                            }
                            delayFn(200L)
                        }
                    }
                    runCatching { attemptJob.await() }
                    watcherJob.cancel()
                    linkOk = runCatching { linkProbeJob.await() }.getOrDefault(true)
                }
            } catch (ce: CancellationException) {
                runCatching { coreManager.stopAll(killOrphans = true) }
                throw ce
            } catch (t: Throwable) {
                failureReason = t.message ?: t::class.java.simpleName
            }

            if (readyResult != null || isCancelled()) break

            // C2: TRANSIENT_EXIT_READ gets at most 1 retry without marking/failing last_good.
            if (RouteTimeoutBudgets.isTransientExitReadError(failureReason) &&
                transientExitRetries < RouteTimeoutBudgets.MAX_TRANSIENT_EXIT_READ_RETRIES
            ) {
                transientExitRetries++
                LogRepository.i(
                    "TunnelStart",
                    "reuse_last_good ${RouteTimeoutBudgets.REASON_TRANSIENT_EXIT_READ}: retry $transientExitRetries/${RouteTimeoutBudgets.MAX_TRANSIENT_EXIT_READ_RETRIES} (keeping last_good, no mark)"
                )
                runCatching { coreManager.stopAll(killOrphans = true) }
                onProbeProgress(RouteTimeoutBudgets.formatRetryMessageFa(2))
                continue
            }
            break
        }

        val elapsedMs = (elapsedMsProvider() - attemptStartMs).coerceAtLeast(0L)
        if (isCancelled()) {
            runCatching { coreManager.stopAll(killOrphans = true) }
            return CoreProbeOutcome.Failure(
                DropReason.USER_DISCONNECTED,
                "Connection cancelled",
                SuggestedFixAction.NONE
            )
        }

        val ready = readyResult
        if (ready == null) {
            runCatching { coreManager.stopAll(killOrphans = true) }
            val isTransientExit = RouteTimeoutBudgets.isTransientExitReadError(failureReason)
            if (sawHandoffProgress || isTransientExit) {
                onPostHandshakeFailure()
            }
            if (isTransientExit) {
                LogRepository.w(
                    "TunnelStart",
                    "reuse_last_good fail (${RouteTimeoutBudgets.REASON_TRANSIENT_EXIT_READ}) ms=$elapsedMs carrier=$carrierTag sni=$sniLabel via=$viaLabel (last_good preserved, no mark)"
                )
            } else {
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            lastGoodConnections = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordLastGoodFailure(
                                s.lastGoodConnections,
                                lastGoodKey,
                                nowMsProvider()
                            )
                        )
                    }
                }
                LogRepository.w(
                    "TunnelStart",
                    "reuse_last_good fail ms=$elapsedMs carrier=$carrierTag sni=$sniLabel via=$viaLabel ep=${epOverride ?: "cache"} linkOk=$linkOk reason=${failureReason ?: "unknown"}"
                )
            }
            app.novavpn.core.net.diag.DiagnosticReportBuilder.recordAttempt(
                networkKey = networkOperatorKey,
                route = lastGood.route.name,
                carrier = carrierTag,
                durationMs = elapsedMs,
                ok = false,
                failReason = if (isTransientExit) RouteTimeoutBudgets.REASON_TRANSIENT_EXIT_READ else (failureReason ?: "unknown"),
                timestampMs = nowMsProvider()
            )
            return null
        }

        val resolvedEp = ready.detectedEndpoint?.takeIf { it.isNotBlank() } ?: epOverride
        val nowEpochMs = nowMsProvider()
        val updatedEntry = LastGoodConnectionPolicy.buildEntry(
            route = lastGood.route,
            profile = attemptProfile,
            attemptSpec = attemptSpec,
            gatewayEndpoint = resolvedEp,
            nowMs = nowEpochMs
        )
        runCatching {
            settingsRepo.updateSettings { s ->
                val reqExitReuse = CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                val actualExitReuse = ready.detectedExitCountry?.trim()?.uppercase().orEmpty()
                val exitOkReuse = CountryFallbackPolicy.shouldAllowSaveForRequestedCountry(reqExitReuse, actualExitReuse)
                val nextLastGood = if (exitOkReuse) {
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordLastGoodSuccess(
                        existing = s.lastGoodConnections,
                        key = lastGoodKey,
                        entry = updatedEntry,
                        nowMs = nowEpochMs
                    )
                } else s.lastGoodConnections
                val nextCombos = if (exitOkReuse && MasqueFallbackLadder.usesMasqueLadder(lastGood.route, attemptProfile.aetherProtocol)) {
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordSuccess(
                        existing = s.learnedMasqueCombos,
                        key = networkOperatorKey,
                        spec = attemptSpec.copy(handshakeVia = updatedEntry.handshakeVia),
                        nowMs = nowEpochMs,
                        simSubId = simSubId,
                        transport = transportLabel,
                        logTag = "TunnelStart",
                        requestedCountry = reqExitReuse
                    )
                } else {
                    s.learnedMasqueCombos
                }
                s.copy(
                    lastGoodConnections = nextLastGood,
                    learnedMasqueCombos = nextCombos,
                    lastKnownGoodEndpoint = resolvedEp ?: s.lastKnownGoodEndpoint,
                    lastKnownGoodEndpointProtocol = if (resolvedEp != null) attemptProfile.aetherProtocol else s.lastKnownGoodEndpointProtocol,
                    lastKnownGoodEndpointNetworkKey = if (resolvedEp != null) networkKey else s.lastKnownGoodEndpointNetworkKey,
                    lastKnownGoodEndpointSavedAtMs = if (resolvedEp != null) nowEpochMs else s.lastKnownGoodEndpointSavedAtMs,
                    lastSuccessfulNetworkKey = networkKey,
                    lastConnectFailed = false,
                    lastConnectError = "",
                    lastCoreReadyMs = elapsedMs
                )
            }
        }
        app.novavpn.core.net.diag.DiagnosticReportBuilder.recordAttempt(
            networkKey = networkOperatorKey,
            route = lastGood.route.name,
            carrier = carrierTag,
            durationMs = elapsedMs,
            ok = true,
            timestampMs = nowEpochMs
        )
        LogRepository.i(
            "TunnelStart",
            "reuse_last_good ok ms=$elapsedMs carrier=$carrierTag sni=$sniLabel via=$viaLabel ep=${resolvedEp ?: "cache"} linkOk=$linkOk budgetExtended=$budgetExtended"
        )
        val totalPhaseMs = (elapsedMsProvider() - startOverallMs).coerceAtLeast(0L)
        LogRepository.i("Timing", "Total core phase completed in ${totalPhaseMs}ms")
        return CoreProbeOutcome.Ready(
            route = lastGood.route,
            plan = plan.copy(finalSocksPort = ready.socksPort, finalHttpPort = ready.httpPort),
            socksPort = ready.socksPort,
            httpPort = ready.httpPort,
            auth = plan.sessionAuth,
            initialPingMs = null,
            compiledGeoRules = compiledGeo,
            carrierLabel = carrierDesc,
            usedSavedEndpoint = epOverride != null,
            usedQuickCache = epOverride == null,
            winningCandidate = "${lastGood.route.name} (last_good)",
            cachedStatus = "last_good",
            hedgeStatus = "no",
            scanMs = elapsedMs,
            validationMs = 0L,
            winnerLabel = "${lastGood.route.name}/$carrierDesc/last_good",
            sessionProfile = attemptProfile,
            sessionAttemptSpec = attemptSpec,
            h3BlockedAppliedViaPsiphon = false,
            activeMasqueOverH2 = attemptProfile.masqueOverH2,
            detectedEndpoint = resolvedEp,
            detectedExitCountry = ready.detectedExitCountry,
            lastGoodMs = elapsedMs,
            probeMs = trafficProbeMs,
            budgetExtended = budgetExtended
        )
    }

    private fun formatExitCountryMismatchError(requestedExit: String): String {
        val label = requestedExit.ifBlank { "?" }
        return context?.getString(R.string.err_exit_country_mismatch, label)
            ?: "کشور خروجی درخواستی ($label) در این شبکه در دسترس نبود؛ کشور دیگری انتخاب کنید یا خاموش کنید"
    }

    private fun formatExitCountryAutoFallbackNotice(requestedExit: String): String {
        val label = requestedExit.ifBlank { "?" }
        return context?.getString(R.string.notice_exit_country_auto_fallback, label)
            ?: "کشور خروجی ($label) در دسترس نبود؛ یک بار بدون اجبار کشور امتحان می‌شود"
    }

    private fun candidateSupportsH3Exit(candidate: SmartAutoCandidate): Boolean {
        if (candidate.route == RouteChain.PSIPHON_ONLY ||
            candidate.route == RouteChain.TOR_ONLY ||
            candidate.route == RouteChain.PSIPHON_REVERSE ||
            candidate.route == RouteChain.TOR_REVERSE ||
            candidate.route == RouteChain.FIREFOX ||
            candidate.route == RouteChain.AETHER_FIREFOX
        ) {
            return false
        }
        val isMasqueFamily = candidate.protocol == AetherProtocol.MASQUE ||
            candidate.protocol == AetherProtocol.WARP_IN_MASQUE ||
            candidate.protocol == AetherProtocol.MASQUE_IN_MASQUE
        return isMasqueFamily && !candidate.masqueOverH2
    }

    private fun candidateSupportsExitCountry(
        candidate: SmartAutoCandidate,
        requestedExit: String
    ): Boolean {
        if (candidate.route == RouteChain.AETHER_PSIPHON) {
            return MasqueFallbackLadder.isTwoLetterCountryCode(requestedExit) &&
                ExitCountryCatalog.isCountrySupported(requestedExit, context)
        }
        return candidateSupportsH3Exit(candidate)
    }

    private fun sanitizeProfileForPsiphonCountry(
        attemptProfile: VpnProfile,
        alreadyNotifiedUnsupported: Boolean,
        onUnsupportedNotified: () -> Unit,
        onExitCountryFallbackNotice: ((String) -> Unit)?,
        onProbeProgress: (String) -> Unit
    ): VpnProfile {
        val usesPsiphonRoute = attemptProfile.routeChain == RouteChain.AETHER_PSIPHON ||
            attemptProfile.routeChain == RouteChain.PSIPHON_ONLY ||
            attemptProfile.routeChain == RouteChain.PSIPHON_REVERSE ||
            (MasqueFallbackLadder.usesMasqueLadder(attemptProfile.routeChain, attemptProfile.aetherProtocol) &&
                attemptProfile.masqueOverH2)
        if (!usesPsiphonRoute) return attemptProfile
        val req = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
        if (!MasqueFallbackLadder.isTwoLetterCountryCode(req)) return attemptProfile
        if (ExitCountryCatalog.isCountrySupported(req, context)) return attemptProfile
        if (!alreadyNotifiedUnsupported) {
            val suggested = ExitCountryCatalog.nearestSuggestedCountry(req, context)
            val msg = context?.getString(R.string.exit_country_unsupported_psiphon, req, suggested)
                ?: "کشور $req از Psiphon پشتیبانی نمی‌شود؛ نزدیک‌ترین کشور پشتیبانی‌شده ($suggested) پیشنهاد می‌شود"
            LogRepository.w("ExitCountry", msg)
            onExitCountryFallbackNotice?.invoke(msg)
            onProbeProgress(msg)
            onUnsupportedNotified()
        }
        return attemptProfile.copy(exitCountry = "", legacyExitCountryH3 = "")
    }

    private suspend fun handleSingleRouteSuccess(
        res: SmartCandidateResult.Success,
        attemptProfile: VpnProfile,
        step: MasqueAttemptSpec,
        usesLadder: Boolean,
        networkKey: String,
        networkOperatorKey: String,
        modeLabel: String,
        sniLabel: String,
        carrierTag: String,
        startOverallMs: Long,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        fxSettings: FirefoxSettings?,
        h3BlockedAppliedViaPsiphon: Boolean = false,
        fallbackNotice: String? = null,
        fallbackRequestedCountry: String? = null
    ): CoreProbeOutcome.Ready {
        val winningProfile = res.effectiveProfile ?: attemptProfile
        val carrierDesc = describeCarrier(res.route, winningProfile, fxSettings)
        val totalPhaseMs = (elapsedMsProvider() - startOverallMs).coerceAtLeast(0L)
        LogRepository.i("Timing", "Total core phase completed in ${totalPhaseMs}ms")
        val activeEp = res.detectedEndpoint
        val nowEpochMs = nowMsProvider()
        val simSubId = context?.let { NetworkProfiler.readActiveDataSimSubId(it) }
        val activeTransport = context?.let { NetworkProfiler.readActiveTransportLabel(it) }.orEmpty()
        val reqExitCheck = fallbackRequestedCountry?.takeIf { it.isNotBlank() }
            ?: CountryFallbackPolicy.normalizeRequestedCountry(winningProfile.effectiveExitCountry)
        val actualExitCheck = res.detectedExitCountry?.trim()?.uppercase().orEmpty()
        val exitMatchesOrUnrequested = CountryFallbackPolicy.shouldAllowSaveForRequestedCountry(
            requestedCountry = reqExitCheck,
            actualExitCountry = actualExitCheck
        )
        runCatching {
            settingsRepo.updateSettings { s ->
                val nextCombos = if (usesLadder && exitMatchesOrUnrequested) {
                    val savedVia = if (!step.masqueOverH2) {
                        InputValidators.normalizeExitCountry(step.handshakeVia.ifBlank { winningProfile.effectiveExitCountry })
                    } else {
                        ""
                    }
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordSuccess(
                        existing = s.learnedMasqueCombos,
                        key = networkOperatorKey,
                        spec = step.copy(handshakeVia = savedVia),
                        nowMs = nowEpochMs,
                        simSubId = simSubId,
                        transport = activeTransport,
                        logTag = "TunnelStart",
                        requestedCountry = reqExitCheck
                    )
                } else {
                    if (usesLadder && !exitMatchesOrUnrequested) {
                        LogRepository.w(
                            "ExitCountry",
                            "Skipping learned combo save due to exit mismatch: requested=$reqExitCheck actual=$actualExitCheck"
                        )
                    }
                    s.learnedMasqueCombos
                }
                val lastGoodKey = LastGoodConnectionPolicy.networkKey(networkOperatorKey, activeTransport, reqExitCheck)
                val nextLastGood = if (exitMatchesOrUnrequested) {
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordLastGoodSuccess(
                        existing = s.lastGoodConnections,
                        key = lastGoodKey,
                        entry = LastGoodConnectionPolicy.buildEntry(
                            route = res.route,
                            profile = winningProfile,
                            attemptSpec = step,
                            gatewayEndpoint = activeEp,
                            nowMs = nowEpochMs
                        ),
                        nowMs = nowEpochMs
                    )
                } else {
                    LogRepository.w(
                        "ExitCountry",
                        "Skipping LastGoodConnection save due to mismatch: requested=$reqExitCheck actual=$actualExitCheck"
                    )
                    s.lastGoodConnections
                }
                s.copy(
                    learnedMasqueCombos = nextCombos,
                    lastGoodConnections = nextLastGood,
                    lastKnownGoodEndpoint = activeEp ?: s.lastKnownGoodEndpoint,
                    lastKnownGoodEndpointProtocol = if (activeEp != null) winningProfile.aetherProtocol else s.lastKnownGoodEndpointProtocol,
                    lastKnownGoodEndpointNetworkKey = if (activeEp != null) networkKey else s.lastKnownGoodEndpointNetworkKey,
                    lastKnownGoodEndpointSavedAtMs = if (activeEp != null) nowEpochMs else s.lastKnownGoodEndpointSavedAtMs,
                    lastSuccessfulNetworkKey = networkKey,
                    lastConnectFailed = false,
                    lastConnectError = "",
                    lastCoreReadyMs = res.connectElapsedMs
                )
            }
        }
        if (usesLadder && exitMatchesOrUnrequested) {
            val viaLog = if (!step.masqueOverH2) {
                InputValidators.normalizeExitCountry(step.handshakeVia.ifBlank { winningProfile.effectiveExitCountry }).ifBlank { "none" }
            } else "none"
            LogRepository.i(
                "TunnelStart",
                "learned: sni=$sniLabel carrier=$carrierTag handshakeVia=$viaLog ip=${step.ipVersion.logTag} net=$networkOperatorKey country=${reqExitCheck.ifEmpty { "NONE" }}"
            )
        }
        val isPsiphonSlowNow = app.novavpn.core.process.PsiphonHealthTracker.isSlow(networkOperatorKey, reqExitCheck) ||
            app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonSlow(networkOperatorKey, reqExitCheck, nowEpochMs)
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
            winnerLabel = "${res.route.name}/$carrierDesc/$modeLabel",
            sessionProfile = winningProfile,
            sessionAttemptSpec = step,
            h3BlockedAppliedViaPsiphon = h3BlockedAppliedViaPsiphon,
            activeMasqueOverH2 = winningProfile.masqueOverH2,
            detectedEndpoint = res.detectedEndpoint,
            detectedExitCountry = res.detectedExitCountry?.takeIf { it.isNotBlank() }
                ?: if (!fallbackRequestedCountry.isNullOrBlank()) "IR" else null,
            exitCountryFallbackNotice = fallbackNotice,
            exitCountryFallbackRequested = fallbackRequestedCountry,
            psiphonSlow = isPsiphonSlowNow
        ).also {
            val saveCc = actualExitCheck.ifEmpty {
                if (!fallbackRequestedCountry.isNullOrBlank()) "IR" else reqExitCheck
            }
            app.novavpn.core.net.diag.NetworkKnowledgeStore.recordCarrierNetworkSuccess(
                networkKey = networkOperatorKey,
                country = saveCc,
                carrier = carrierTag,
                nowMs = nowEpochMs
            )
            if (exitMatchesOrUnrequested) {
                AutoSelectPolicy.recordCandidateOutcome(
                    key = AutoSelectPolicy.CandidateKey(
                        networkKey = networkOperatorKey,
                        requestedCountry = reqExitCheck,
                        carrier = carrierTag,
                        sni = sniLabel,
                        handshakeVia = step.handshakeVia,
                        ipVersion = step.ipVersion.logTag,
                        variant = listOfNotNull(
                            step.opener.takeIf { it.isNotBlank() },
                            step.protocolOverride?.name,
                            if (step.suppressExitCountryH3) "noexit" else null
                        ).joinToString(",")
                    ),
                    ok = true,
                    durationMs = res.connectElapsedMs,
                    nowMs = nowEpochMs
                )
            }
        }
    }

    private suspend fun verifyCandidateTraffic(
        result: SmartCandidateResult.Success,
        enabled: Boolean,
        isCancelled: () -> Boolean,
        stopAttempt: suspend () -> Unit,
        networkOperatorKey: String = "",
        ipVersion: MasqueIpVersion? = null,
        usesPsiphon: Boolean = false,
        requestedCountry: String = "",
        carrierTag: String = ""
    ): SmartCandidateResult {
        if (!enabled || isCancelled()) return result
        val check = diagnostics.verifyTunnelTraffic(
            socksPort = result.socksPort,
            auth = result.auth,
            route = result.route.name,
            maxAttemptsPerEndpoint = 1,
            fastFailOnFirstTimeout = true
        )
        if (isCancelled()) return result
        if (check.isSuccess) {
            return result.copy(pingMs = check.getOrThrow())
        }
        val reason = check.exceptionOrNull()?.message ?: "TrafficCheck failed: no expected HTTP response"
        val isWgCarrier = result.candidate.protocol == AetherProtocol.WIREGUARD ||
            result.candidate.protocol == AetherProtocol.WARP_IN_WARP
        val isPsiphonRoute = usesPsiphon ||
            result.route == RouteChain.AETHER_PSIPHON ||
            result.route == RouteChain.PSIPHON_ONLY ||
            result.route == RouteChain.PSIPHON_REVERSE
        val slowNetForMark = app.novavpn.core.net.diag.DiagnosticsPlaybook.isVerySlowNetwork(
            networkProfiler?.cached(networkOperatorKey) ?: networkProfiler?.latestProfile?.value
        )
        if (slowNetForMark) {
            LogRepository.i(
                "TrafficCheck",
                "NETWORK_VERY_SLOW: skipping suspicious mark route=${result.route} op=$networkOperatorKey reason=$reason"
            )
        } else if (isWgCarrier) {
            LearnedComboPolicy.markWgSuspicious(networkOperatorKey, nowMsProvider())
            LogRepository.w(
                "TrafficCheck",
                "WG data-plane suspicious (aether validated but TrafficCheck failed; marked 30m) route=${result.route} op=$networkOperatorKey reason=$reason"
            )
        } else if (isPsiphonRoute) {
            val normCc = CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
            val effCarrier = carrierTag.ifBlank {
                if (result.candidate.masqueOverH2) "h2+psiphon" else "h3+psiphon"
            }
            app.novavpn.core.net.diag.NetworkKnowledgeStore.markPsiphonNoTraffic(
                key = networkOperatorKey,
                country = normCc,
                carrier = effCarrier,
                nowMs = nowMsProvider(),
                source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                evidence = reason,
                logTag = "TrafficCheck"
            )
            LogRepository.w(
                "TrafficCheck",
                "Psiphon no traffic (route=${result.route} country=${normCc.ifEmpty { "NONE" }} carrier=$effCarrier op=$networkOperatorKey reason=$reason)"
            )
        } else if (result.candidate.masqueOverH2) {
            val ipTag = ipVersion?.logTag ?: "unknown"
            LearnedComboPolicy.markH2Suspicious(networkOperatorKey, nowMsProvider(), ipVersion)
            LogRepository.w(
                "TrafficCheck",
                "H2 data-plane suspicious (aether validated but TrafficCheck failed; marked 30m) route=${result.route} op=$networkOperatorKey ip=$ipTag reason=$reason"
            )
        } else {
            LogRepository.w("TrafficCheck", "attempt rejected route=${result.route} reason=$reason")
        }
        stopAttempt()
        return SmartCandidateResult.Failed(
            candidate = result.candidate,
            reason = reason,
            dropReason = DropReason.CORE_EXITED,
            isVerifyTrafficFailed = true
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
        onProbeProgress: (String) -> Unit,
        settings: AppSettings = AppSettings(),
        verifyHttpsAfterCoreStart: Boolean = false,
        networkOperatorKey: String = networkKey,
        hasGlobalIpv6: Boolean = false,
        isAutomaticRestart: Boolean = false,
        initialAttemptSpec: MasqueAttemptSpec? = null,
        fxSettings: FirefoxSettings? = null,
        onExitCountryFallbackNotice: ((String) -> Unit)? = null,
        onUnstableRouteFallback: ((exitCountry: String, networkOpKey: String) -> Unit)? = null,
        dropCachedGatewayAndSni: Boolean = false,
        preferredFirstCarrier: String? = null,
        slowPsiphonInSession: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    ): CoreProbeOutcome {
        val isManualRoute = profile.routeChain != RouteChain.SMART_AUTO
        val usesLadder = MasqueFallbackLadder.usesMasqueLadder(profile.routeChain, profile.aetherProtocol)
        val allowFixedPortError = settings.vpnMode == VpnMode.PROXY_ONLY && settings.customPortsFixed && !isAutomaticRestart
        var activeProfileForRun = profile
        var consecutiveExitMismatchFailures = 0
        var retriedWithoutExitCountry = false
        var emittedUnsupportedPsiphonNotice = false
        var cycleIndex = 0
        var cycleFreshScan = useFreshScan || dropCachedGatewayAndSni
        val initReqCc = CountryFallbackPolicy.normalizeRequestedCountry(activeProfileForRun.effectiveExitCountry)
        var activeLearnedCombo = if (usesLadder && !dropCachedGatewayAndSni) {
            app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
                existing = settings.learnedMasqueCombos,
                key = networkOperatorKey,
                requestedCountry = initReqCc
            )
        } else null
        val persistedLearnedCombo = if (usesLadder) {
            app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
                existing = settings.learnedMasqueCombos,
                key = networkOperatorKey,
                requestedCountry = initReqCc
            )
        } else null
        val persistedH3Entry = if (usesLadder) settings.learnedMasqueCombos[networkOperatorKey] else null
        val cachedNetProf = networkProfiler?.cached(networkOperatorKey) ?: networkProfiler?.latestProfile?.value
        val h3ProbePartial = cachedNetProf?.h3ProbeState == app.novavpn.core.net.H3ProbeState.PARTIAL
        val quicCompletelyDead = !h3ProbePartial && cachedNetProf != null &&
            !cachedNetProf.quicReachable &&
            cachedNetProf.quicAnsweredEndpoints.isEmpty() &&
            cachedNetProf.h3StunOpenerOk != true
        // R2/R3: Plain-H3 mark skips ONLY plain H3 (never H3+via). Manual Connect ignores mark on attempt #1.
        var h3BlockedInThisRun = usesLadder && (
            LearnedComboPolicy.isPlainH3Blocked(persistedH3Entry, nowMsProvider()) ||
                LearnedComboPolicy.isPlainH3Blocked(persistedLearnedCombo, nowMsProvider())
            )
        var h3NoGatewayInThisRun = false
        val manualConnectIgnoresMark = !isAutomaticRestart && h3BlockedInThisRun
        if (manualConnectIgnoresMark) {
            LogRepository.i(
                "TunnelStart",
                "Mark cleared key=$networkOperatorKey reason=manual_connect"
            )
        } else if (h3BlockedInThisRun) {
            LogRepository.i(
                "TunnelStart",
                "Plain-H3 mark active on $networkOperatorKey; keeping H3+via eligible and skipping plain H3 only (reason=plain_h3_blocked_mark ms=0)"
            )
        }
        var didManualFirstH3Attempt = false
        var didFullResetRetry = false
        var didShortH3DeadProbe = false
        var h3CachedGatewayFailed = false
        var lastAttemptIpVersion: MasqueIpVersion? = null
        var attemptsWithoutProgress = 0
        val ladderStartMs = elapsedMsProvider()
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS

        suspend fun runAttemptWithTraffic(
            useFreshScan: Boolean,
            attemptProfile: VpnProfile,
            readinessTimeoutOverrideMs: Long? = null,
            forceQuickReconnectOverride: Boolean? = null,
            ipVersion: MasqueIpVersion? = null
        ): SmartCandidateResult {
            val result = if (readinessTimeoutOverrideMs != null) {
                val bounded = try {
                    withTimeoutOrNull(readinessTimeoutOverrideMs) {
                        backend.runAttemptWithSpecBudgeted(
                            useFreshScan = useFreshScan,
                            attemptProfile = attemptProfile,
                            readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                            forceQuickReconnectOverride = forceQuickReconnectOverride
                        )
                    }
                } catch (ce: CancellationException) {
                    backend.stopAll(killOrphans = true)
                    throw ce
                }
                if (bounded == null) {
                    backend.stopAll(killOrphans = true)
                    SmartCandidateResult.Failed(
                        candidate = SmartAutoCandidate(
                            route = attemptProfile.routeChain,
                            protocol = attemptProfile.aetherProtocol,
                            masqueOverH2 = attemptProfile.masqueOverH2,
                            tlsFragment = attemptProfile.tlsFragment
                        ),
                        reason = "H3 short probe exceeded ${readinessTimeoutOverrideMs}ms budget on dead QUIC network",
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        isH3NoGateway = true
                    )
                } else {
                    bounded
                }
            } else {
                backend.runAttemptWithSpecBudgeted(
                    useFreshScan = useFreshScan,
                    attemptProfile = attemptProfile,
                    readinessTimeoutOverrideMs = null,
                    forceQuickReconnectOverride = forceQuickReconnectOverride
                )
            }
            if (result !is SmartCandidateResult.Success) return result
            val attemptUsesPsiphon = attemptProfile.routeChain == RouteChain.AETHER_PSIPHON ||
                attemptProfile.routeChain == RouteChain.PSIPHON_ONLY ||
                attemptProfile.routeChain == RouteChain.PSIPHON_REVERSE
            val attemptCarrierTag = when {
                attemptUsesPsiphon && attemptProfile.masqueOverH2 -> "h2+psiphon"
                attemptUsesPsiphon && !attemptProfile.masqueOverH2 -> "h3+psiphon"
                !attemptProfile.masqueOverH2 && attemptProfile.effectiveExitCountry.isNotBlank() -> "h3+via"
                attemptProfile.masqueOverH2 -> "h2"
                else -> "h3"
            }
            return verifyCandidateTraffic(
                result = result,
                enabled = verifyHttpsAfterCoreStart,
                isCancelled = isCancelled,
                stopAttempt = { backend.stopAll(killOrphans = true) },
                networkOperatorKey = networkOperatorKey,
                ipVersion = ipVersion,
                usesPsiphon = attemptUsesPsiphon,
                requestedCountry = attemptProfile.effectiveExitCountry,
                carrierTag = attemptCarrierTag
            )
        }

        val operatorId = context?.let {
            OperatorDetector.detect(it, settings.manualOperatorOverride).operatorId
        } ?: settings.manualOperatorOverride
        val effectiveFallbackSnis = app.novavpn.core.net.diag.SniUploadRanker.applyRankOrder(
            networkKey = networkOperatorKey,
            candidates = OperatorConfigCatalog.mergeSniFallbackForOperator(
                operatorId = operatorId,
                userFallbackList = settings.sniFallbackList
            ),
            nowMs = nowMsProvider()
        )

        val recentFailedSnis = mutableListOf<String>()
        var sniRankTriggeredInRun = false

        while (true) {
            val reqCcForRun = CountryFallbackPolicy.normalizeRequestedCountry(activeProfileForRun.effectiveExitCountry)
            val hasRecentH3OnNet = app.novavpn.core.net.diag.NetworkKnowledgeStore.hasRecentH3Success(
                networkKey = networkOperatorKey,
                nowMs = nowMsProvider()
            )
            val preferH3ForCountry = CountryFallbackPolicy.shouldPreferH3OverLearnedH2(
                netProfileQuicReachable = cachedNetProf?.quicReachable,
                hasRecentH3SuccessOnNetwork = hasRecentH3OnNet,
                requestedCountry = reqCcForRun
            )
            val steps: List<MasqueAttemptSpec> = if (usesLadder) {
                val baseSeq = MasqueFallbackLadder.buildSequence(
                    profile = activeProfileForRun,
                    fallbackList = if (dropCachedGatewayAndSni && cycleIndex == 0 && MasqueFallbackLadder.isDefaultOrAutoSni(activeProfileForRun.masqueSni)) {
                        VpnProfile.DEFAULT_SNI_FALLBACK_LIST
                    } else {
                        effectiveFallbackSnis
                    },
                    hasGlobalIpv6 = hasGlobalIpv6,
                    learnedCombo = if (cycleIndex == 0 && !dropCachedGatewayAndSni) activeLearnedCombo else null,
                    initialFreshScan = cycleFreshScan,
                    networkOperatorKey = networkOperatorKey,
                    nowMs = nowMsProvider(),
                    operatorId = operatorId,
                    allowCarrierAlternation = !isManualRoute || h3BlockedInThisRun || quicCompletelyDead || dropCachedGatewayAndSni,
                    h2V6DataPlaneOk = cachedNetProf?.h2V6Reachable == true,
                    ignoreH3MarkForFirstAttempt = manualConnectIgnoresMark && cycleIndex == 0 && !didManualFirstH3Attempt,
                    h3ViaAvailable = persistedLearnedCombo?.lastHandshakeVia?.isNotBlank() == true ||
                        context?.let { File(it.applicationInfo.nativeLibraryDir, "libpsiphon.so").canExecute() } == true,
                    preferH3PsiphonFirst = preferH3ForCountry
                )
                val skipInitialH2ForEvidence = preferH3ForCountry && initialAttemptSpec?.masqueOverH2 == true
                val orderedSeq = if (cycleIndex == 0 && initialAttemptSpec != null && !isManualRoute && !skipInitialH2ForEvidence) {
                    listOf(initialAttemptSpec) + baseSeq.filterNot { it.matchesCombo(initialAttemptSpec) }
                } else {
                    baseSeq
                }
                // E3 + E5: Reorder candidates via short-memory score (with 1-in-10 exploration) and record evidence.
                val reqCcForScore = reqCcForRun
                fun candidateKeyOf(spec: MasqueAttemptSpec): AutoSelectPolicy.CandidateKey =
                    AutoSelectPolicy.CandidateKey(
                        networkKey = networkOperatorKey,
                        requestedCountry = reqCcForScore,
                        carrier = spec.carrierTag(activeProfileForRun.aetherProtocol, activeProfileForRun.routeChain),
                        sni = spec.sni.ifEmpty { "default" },
                        handshakeVia = spec.handshakeVia,
                        ipVersion = spec.ipVersion.logTag,
                        variant = listOfNotNull(
                            spec.opener.takeIf { it.isNotBlank() },
                            spec.protocolOverride?.name,
                            if (spec.suppressExitCountryH3) "noexit" else null
                        ).joinToString(",")
                    )
                val specsByKey = mutableMapOf<String, ArrayDeque<MasqueAttemptSpec>>()
                val candidateKeys = orderedSeq.map { spec ->
                    val key = candidateKeyOf(spec)
                    specsByKey.getOrPut(key.id()) { ArrayDeque() }.addLast(spec)
                    key
                }
                val (rankedKeys, topEvidence) = AutoSelectPolicy.rankCandidates(
                    networkKey = networkOperatorKey,
                    requestedCountry = reqCcForScore,
                    candidates = candidateKeys,
                    nowMs = nowMsProvider()
                )
                topEvidence?.let { ev ->
                    app.novavpn.core.net.diag.DiagnosticReportBuilder.recordSelectionEvidence(ev.formatCompact())
                }
                val baseScoredSeq = if (initialAttemptSpec != null && !isManualRoute && cycleIndex == 0 && !skipInitialH2ForEvidence) {
                    orderedSeq
                } else {
                    rankedKeys.mapNotNull { specsByKey[it.id()]?.removeFirstOrNull() }.ifEmpty { orderedSeq }
                }
                // P5: Demote ONLY (networkKey, country, carrier) pairs marked psiphon_no_traffic.
                val psiphonPenalizedSeq = if (reqCcForScore.isNotEmpty()) {
                    val nowCheck = nowMsProvider()
                    val clean = baseScoredSeq.filterNot { spec ->
                        val cTag = spec.carrierTag(activeProfileForRun.aetherProtocol, activeProfileForRun.routeChain)
                        app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonNoTraffic(
                            key = networkOperatorKey,
                            country = reqCcForScore,
                            carrier = cTag,
                            nowMs = nowCheck
                        )
                    }
                    val demoted = baseScoredSeq.filter { spec ->
                        val cTag = spec.carrierTag(activeProfileForRun.aetherProtocol, activeProfileForRun.routeChain)
                        app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonNoTraffic(
                            key = networkOperatorKey,
                            country = reqCcForScore,
                            carrier = cTag,
                            nowMs = nowCheck
                        )
                    }
                    clean + demoted
                } else {
                    baseScoredSeq
                }
                // P2: When QUIC is open and H3 succeeded on this network key in last 6h (any country),
                // ensure H3+psiphon is tried BEFORE learned H2+psiphon (unless H3+psiphon itself is marked no-traffic).
                val scoredSeq = if (preferH3ForCountry) {
                    val h3PsiphonFirst = psiphonPenalizedSeq.filter { !it.masqueOverH2 && it.usesPsiphon && it.handshakeVia.isBlank() }
                    val h3PsiphonMarked = h3PsiphonFirst.isNotEmpty() && app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonNoTraffic(
                        key = networkOperatorKey,
                        country = reqCcForScore,
                        carrier = "h3+psiphon",
                        nowMs = nowMsProvider()
                    )
                    if (h3PsiphonFirst.isNotEmpty() && !h3PsiphonMarked) {
                        val rest = psiphonPenalizedSeq.filterNot { !it.masqueOverH2 && it.usesPsiphon && it.handshakeVia.isBlank() }
                        h3PsiphonFirst + rest
                    } else {
                        psiphonPenalizedSeq
                    }
                } else {
                    psiphonPenalizedSeq
                }
                // E4: If Psiphon startup median > 8s and H2+Psiphon is faster than H3+via, promote H2+Psiphon first
                // (never overriding P2 when H3 succeeded recently with quic=true).
                if (reqCcForScore.isNotEmpty() && !preferH3ForCountry) {
                    val h2Med = scoredSeq
                        .firstOrNull { it.usesPsiphon && it.masqueOverH2 }
                        ?.let { spec ->
                            AutoSelectPolicy.scoreCandidate(
                                candidateKeyOf(spec),
                                nowMsProvider()
                            ).medianDurationMs
                        }
                    val h3ViaMed = scoredSeq
                        .firstOrNull { !it.masqueOverH2 && it.handshakeVia.isNotBlank() }
                        ?.let { spec ->
                            AutoSelectPolicy.scoreCandidate(
                                candidateKeyOf(spec),
                                nowMsProvider()
                            ).medianDurationMs
                        }
                    if (
                        app.novavpn.core.process.PsiphonHealthTracker.shouldPreferH2PsiphonOverH3Via(
                            networkKey = networkOperatorKey,
                            country = reqCcForScore,
                            h2PsiphonMedianMs = h2Med,
                            h3ViaMedianMs = h3ViaMed
                        )
                    ) {
                        val h2Psiphon = scoredSeq.filter { it.usesPsiphon && it.masqueOverH2 }
                        val rest = scoredSeq.filterNot { it.usesPsiphon && it.masqueOverH2 }
                        if (h2Psiphon.isNotEmpty()) h2Psiphon + rest else scoredSeq
                    } else {
                        scoredSeq
                    }
                } else {
                    scoredSeq
                }
            } else {
                val baseSpec = MasqueAttemptSpec(
                    sni = activeProfileForRun.masqueSni.trim(),
                    masqueOverH2 = activeProfileForRun.masqueOverH2,
                    ipVersion = MasqueFallbackLadder.baseIpVersion(activeProfileForRun),
                    useFreshScan = cycleFreshScan
                )
                List(ATTEMPTS_PER_CYCLE) { baseSpec }
            }

            val normPrefCarrier = preferredFirstCarrier?.let { CountryFallbackPolicy.normalizeCarrierTag(it) }.orEmpty()
            val finalSteps = if (usesLadder && normPrefCarrier.isNotEmpty() && cycleIndex == 0 && reqCcForRun.isNotEmpty()) {
                val prefEnum = CountryFallbackPolicy.carrierRotationOrder().firstOrNull { it.tag == normPrefCarrier }
                val firstTag = steps.firstOrNull()?.carrierTag(activeProfileForRun.aetherProtocol, activeProfileForRun.routeChain).orEmpty()
                if (prefEnum != null && CountryFallbackPolicy.normalizeCarrierTag(firstTag) != prefEnum.tag && !preferH3ForCountry) {
                    val reordered = steps.toMutableList()
                    reorderRemainingSpecsForCarrier(
                        remaining = reordered,
                        nextCarrier = prefEnum,
                        protocol = activeProfileForRun.aetherProtocol,
                        routeChain = activeProfileForRun.routeChain,
                        fallbackSni = activeProfileForRun.masqueSni.trim().ifBlank { effectiveFallbackSnis.firstOrNull() ?: "chatgpt.com" },
                        requestedCountry = reqCcForRun
                    )
                    reordered.toList()
                } else steps
            } else steps

            val totalAttempts = finalSteps.size.coerceAtLeast(1)
            val displayCap = totalAttempts.coerceAtMost(MAX_ATTEMPTS_WITHOUT_PROGRESS)
            val skipCarriersInRun = mutableSetOf<String>()
            val triedCountryCarriers = mutableSetOf<String>()
            val remainingSteps = finalSteps.toMutableList()
            var index = -1
            while (remainingSteps.isNotEmpty()) {
                val step = remainingSteps.removeAt(0)
                index++
                if (reqCcForRun.isNotEmpty() && usesLadder) {
                    val normStepCarrier = CountryFallbackPolicy.normalizeCarrierTag(
                        step.carrierTag(activeProfileForRun.aetherProtocol, activeProfileForRun.routeChain)
                    )
                    if (normStepCarrier in skipCarriersInRun) {
                        continue
                    }
                }
                val elapsedLadderMs = (elapsedMsProvider() - ladderStartMs).coerceAtLeast(0L)
                val scaledLadderDurationMs = app.novavpn.core.net.diag.LinkQualityProbe.scaleTimeoutMs(
                    baseTimeoutMs = MAX_LADDER_DURATION_MS,
                    quality = lastLinkQuality
                ).coerceAtMost(MAX_LADDER_DURATION_MS * 3L / 2L)
                val effectiveLadderDurationMs = if (reqCcForRun.isNotEmpty()) {
                    scaledLadderDurationMs.coerceAtMost(COUNTRY_REQUEST_LADDER_CAP_MS)
                } else {
                    scaledLadderDurationMs
                }
                if (!hadBeenConnectedOnce && usesLadder &&
                    (attemptsWithoutProgress >= MAX_ATTEMPTS_WITHOUT_PROGRESS || elapsedLadderMs >= effectiveLadderDurationMs)
                ) {
                    val capMsg = "Connect ladder stopped after $attemptsWithoutProgress attempts (${elapsedLadderMs / 1000}s); run auto-diagnostics"
                    LogRepository.w("TunnelStart", capMsg)
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        errorMessage = capMsg,
                        suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                    )
                }
                val attemptNum = index + 1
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

                val isH3Step = usesLadder && !step.masqueOverH2
                val requestedExitForStep = InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry)
                val isCountryRequested = MasqueFallbackLadder.isTwoLetterCountryCode(requestedExitForStep)
                if (isCountryRequested &&
                    (activeProfileForRun.aetherProtocol == AetherProtocol.WIREGUARD ||
                        (step.masqueOverH2 && !step.usesPsiphon && activeProfileForRun.routeChain != RouteChain.AETHER_PSIPHON))
                ) {
                    continue
                }
                val isPlainH3Step = isH3Step && step.handshakeVia.isBlank() && !step.usesPsiphon
                val isFirstManualH3Override = manualConnectIgnoresMark && !didManualFirstH3Attempt && isH3Step && index == 0
                if (isFirstManualH3Override) {
                    didManualFirstH3Attempt = true
                }
                if (!isFirstManualH3Override && isH3Step && h3NoGatewayInThisRun) {
                    continue
                }
                if (!isFirstManualH3Override && isPlainH3Step && (h3BlockedInThisRun || (isCountryRequested && (quicCompletelyDead || operatorId == OperatorId.RIGHTEL)))) {
                    continue
                }
                if (!isFirstManualH3Override && isPlainH3Step && quicCompletelyDead && didShortH3DeadProbe) {
                    continue
                }
                val capThisH3DeadProbe = isPlainH3Step && quicCompletelyDead && !didShortH3DeadProbe
                val ipFamilyChanged = lastAttemptIpVersion != null && lastAttemptIpVersion != step.ipVersion
                if (ipFamilyChanged) {
                    context?.filesDir?.let { AetherCoreAdapter.clearAetherStateCacheFiles(File(it, "nova_core")) }
                    LogRepository.i(
                        "TunnelStart",
                        "IP family changed (${lastAttemptIpVersion?.logTag} -> ${step.ipVersion.logTag}); cleared Aether cache & disabled quick reconnect"
                    )
                }
                lastAttemptIpVersion = step.ipVersion
                attemptsWithoutProgress++
                val attemptFresh = cycleFreshScan || step.useFreshScan || ipFamilyChanged || (isH3Step && (quicCompletelyDead || h3CachedGatewayFailed))
                val forceQuickOverride: Boolean? = if (ipFamilyChanged || (isH3Step && (quicCompletelyDead || h3BlockedInThisRun || h3CachedGatewayFailed))) {
                    false
                } else {
                    null
                }
                val mciH2CapMs = if (operatorId == OperatorId.MCI && cachedNetProf?.quicReachable == true && step.masqueOverH2) {
                    AetherCommandBuilder.H2_MCI_READINESS_TIMEOUT_MS
                } else {
                    null
                }
                val attemptTimeoutOverrideMs: Long? = when {
                    capThisH3DeadProbe -> H3_NOT_VIABLE_CAP_MS
                    mciH2CapMs != null -> mciH2CapMs
                    else -> null
                }
                if (capThisH3DeadProbe) {
                    didShortH3DeadProbe = true
                    val blockedNotice = context?.getString(R.string.notice_h3_blocked_on_network)
                        ?: "H3 is blocked on this network"
                    LogRepository.w(
                        "TunnelStart",
                        "H3 short probe (${H3_NOT_VIABLE_CAP_MS}ms cap, no quick-reconnect) on $networkOperatorKey (quic_ok=0, stun=FAIL)"
                    )
                    onExitCountryFallbackNotice?.invoke(blockedNotice)
                    onProbeProgress(blockedNotice)
                }
                val rawAttemptProfileBase = if (usesLadder) step.applyToProfile(activeProfileForRun) else activeProfileForRun
                val tempH3LockOverrideVia = if (
                    app.novavpn.core.net.diag.DiagnosticsPlaybook.shouldTemporarilyOverrideH3Lock(
                        profileMasqueOverH2 = activeProfileForRun.masqueOverH2,
                        quicReachable = cachedNetProf?.quicReachable,
                        plainH3Failed = h3BlockedInThisRun || cachedNetProf?.plainH3Failed == true,
                        operatorId = operatorId
                    ) &&
                    !rawAttemptProfileBase.masqueOverH2 &&
                    !isCountryRequested &&
                    rawAttemptProfileBase.effectiveExitCountry.isBlank()
                ) {
                    app.novavpn.core.net.diag.DiagnosticsPlaybook.resolveViaCountry(
                        requestedExitCountry = "",
                        learnedCombo = persistedLearnedCombo
                    )
                } else {
                    null
                }
                val rawAttemptProfile = when {
                    tempH3LockOverrideVia != null -> {
                        val overrideNotice = context?.getString(R.string.notice_h3_lock_temp_override)
                            ?: app.novavpn.core.net.diag.DiagnosticsPlaybook.H3_LOCK_TEMP_OVERRIDE_NOTICE_FA
                        LogRepository.i(
                            "TunnelStart",
                            "W5: H3 lock temporary override -> H3+handshake-via=$tempH3LockOverrideVia (profile untouched, lockChanged=false)"
                        )
                        onExitCountryFallbackNotice?.invoke(overrideNotice)
                        onProbeProgress(overrideNotice)
                        rawAttemptProfileBase.copy(exitCountry = tempH3LockOverrideVia, legacyExitCountryH3 = tempH3LockOverrideVia)
                    }
                    !rawAttemptProfileBase.masqueOverH2 &&
                        LearnedComboPolicy.isHandshakeViaBlocked(activeLearnedCombo, networkOperatorKey, nowMsProvider()) -> {
                        rawAttemptProfileBase.copy(exitCountry = "", legacyExitCountryH3 = "")
                    }
                    else -> rawAttemptProfileBase
                }
                val attemptProfile = sanitizeProfileForPsiphonCountry(
                    attemptProfile = rawAttemptProfile,
                    alreadyNotifiedUnsupported = emittedUnsupportedPsiphonNotice,
                    onUnsupportedNotified = { emittedUnsupportedPsiphonNotice = true },
                    onExitCountryFallbackNotice = onExitCountryFallbackNotice,
                    onProbeProgress = onProbeProgress
                )
                val carrierTag = step.carrierTag(attemptProfile.aetherProtocol, attemptProfile.routeChain)
                val sniLabel = step.sni.ifEmpty { "default" }
                val modeLabel = if (attemptFresh) "fresh scan" else "quick reconnect"

                LogRepository.i(
                    "TunnelStart",
                    "attempt $attemptNum/$displayCap: sni=$sniLabel carrier=$carrierTag ip=${step.ipVersion.logTag} ($modeLabel)"
                )
                if (index > 0 && usesLadder) {
                    LogRepository.i(
                        "TunnelStart",
                        "ladder rotate $attemptNum/$displayCap: trying sni=$sniLabel carrier=$carrierTag ip=${step.ipVersion.logTag}"
                    )
                }
                onProbeProgress("${profile.routeChain.name} ($attemptNum/$displayCap · $sniLabel)…")

                val attemptStartWallMs = elapsedMsProvider()
                when (
                    val res = runAttemptWithTraffic(
                        useFreshScan = attemptFresh,
                        attemptProfile = attemptProfile,
                        readinessTimeoutOverrideMs = attemptTimeoutOverrideMs,
                        forceQuickReconnectOverride = forceQuickOverride,
                        ipVersion = step.ipVersion
                    )
                ) {
                    is SmartCandidateResult.Success -> {
                        if (isCancelled()) {
                            return CoreProbeOutcome.Failure(
                                DropReason.USER_DISCONNECTED,
                                "Connection cancelled",
                                SuggestedFixAction.NONE
                            )
                        }
                        if (usesLadder) {
                            val nowCheckMs = nowMsProvider()
                            val unstableExit = LearnedComboPolicy.hasActiveUnstableExit(
                                existing = settings.learnedMasqueCombos,
                                networkOperatorKey = networkOperatorKey,
                                nowMs = nowCheckMs
                            )
                            val primaryCarrier = if (profile.masqueOverH2) "h2" else "h3"
                            val primaryExit = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
                            val primaryWasUnstable = LearnedComboPolicy.isComboUnstable(
                                unstableStats = activeLearnedCombo?.unstableComboStats.orEmpty(),
                                networkOperatorKey = networkOperatorKey,
                                carrier = primaryCarrier,
                                sni = profile.masqueSni.trim(),
                                exitCountry = if (profile.masqueOverH2) "" else primaryExit,
                                nowMs = nowCheckMs
                            )
                            val steppedAway = step.suppressExitCountryH3 ||
                                step.masqueOverH2 != profile.masqueOverH2 ||
                                step.sni != profile.masqueSni.trim()
                            if ((unstableExit != null || primaryWasUnstable) && steppedAway) {
                                onUnstableRouteFallback?.invoke(
                                    unstableExit ?: primaryExit,
                                    networkOperatorKey
                                )
                            }
                        }
                        val effectiveSuccessStep = if (attemptProfile.routeChain == RouteChain.AETHER_PSIPHON && !step.usesPsiphon) {
                            step.copy(usesPsiphon = true)
                        } else {
                            step
                        }
                        val reqCcActual = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
                        val detectedCcActual = res.detectedExitCountry?.trim()?.uppercase().orEmpty()
                        if (reqCcActual.isNotEmpty() && detectedCcActual.isNotEmpty() &&
                            !detectedCcActual.equals(reqCcActual, ignoreCase = true) &&
                            index < steps.lastIndex &&
                            consecutiveExitMismatchFailures < 1
                        ) {
                            consecutiveExitMismatchFailures++
                            LogRepository.w(
                                "ExitCountry",
                                "Detected exit mismatch (requested=$reqCcActual actual=$detectedCcActual final=true); retrying next country-capable step"
                            )
                            backend.stopAll(killOrphans = true)
                            continue
                        }
                        val h3BlockedViaPsiphon = usesLadder &&
                            (h3BlockedInThisRun || LearnedComboPolicy.isH3Blocked(activeLearnedCombo, nowMsProvider())) &&
                            (effectiveSuccessStep.usesPsiphon || attemptProfile.routeChain == RouteChain.AETHER_PSIPHON) &&
                            MasqueFallbackLadder.isTwoLetterCountryCode(attemptProfile.effectiveExitCountry) &&
                            ExitCountryCatalog.isCountrySupported(attemptProfile.effectiveExitCountry, context)
                        return handleSingleRouteSuccess(
                            res = res,
                            attemptProfile = attemptProfile,
                            step = effectiveSuccessStep,
                            usesLadder = usesLadder,
                            networkKey = networkKey,
                            networkOperatorKey = networkOperatorKey,
                            modeLabel = modeLabel,
                            sniLabel = sniLabel,
                            carrierTag = carrierTag,
                            startOverallMs = startOverallMs,
                            compiledGeo = compiledGeo,
                            fxSettings = fxSettings,
                            h3BlockedAppliedViaPsiphon = h3BlockedViaPsiphon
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
                        consecutiveExitMismatchFailures = 0
                        if (allowFixedPortError) {
                            val nextFree = findNextFreeLoopbackPort(res.port + 1)
                            val suggestion = nextFree?.let { " (پورت آزاد پیشنهادی: $it)" }.orEmpty()
                            return CoreProbeOutcome.Failure(
                                dropReason = DropReason.PORT_CONFLICT,
                                errorMessage = "پورت ${res.port} اشغال است$suggestion",
                                suggestedFix = SuggestedFixAction.NONE
                            )
                        }
                        LogRepository.w("TunnelStart", "Port ${res.port} busy on attempt $attemptNum/$totalAttempts; retrying with fresh port")
                        lastError = "Local port ${res.port} busy; retrying with fresh port"
                        lastDropReason = DropReason.CORE_EXITED
                        lastSuggestedFix = SuggestedFixAction.NONE
                        if (attemptNum < totalAttempts && !isCancelled()) {
                            delayFn(RETRY_PAUSE_MS)
                        }
                    }
                    is SmartCandidateResult.Failed -> {
                        val isExitMismatch = AetherCoreAdapter.isExitCountryMismatchLine(res.reason)
                        if (isExitMismatch) {
                            val requested = InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry)
                                .ifEmpty { InputValidators.normalizeExitCountry(profile.effectiveExitCountry) }
                                .ifEmpty { profile.effectiveExitCountry.trim() }
                            lastError = formatExitCountryMismatchError(requested)
                            lastDropReason = DropReason.CORE_EXITED
                            lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                            LogRepository.w("TunnelStart", "Exit country mismatch ($requested): ${res.reason}")
                            consecutiveExitMismatchFailures++
                        } else {
                            consecutiveExitMismatchFailures = 0
                            lastError = res.reason
                            lastDropReason = res.dropReason
                            lastSuggestedFix = res.suggestedFix
                        }

                        if (res.isHandshakeViaFailed && !isCancelled()) {
                            val nowBlockMs = nowMsProvider()
                            val isHandoffTimeout = res.reason.contains("did not carry over to this line in time", ignoreCase = true)
                            val activeVia = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
                            if (isHandoffTimeout && activeVia.isNotEmpty()) {
                                LearnedComboPolicy.markHandoffGatewayFailed(networkOperatorKey, activeVia, nowBlockMs)
                                val nextVia = LearnedComboPolicy.nextHandshakeViaCountry(
                                    requestedExitCountry = profile.effectiveExitCountry,
                                    currentVia = activeVia,
                                    networkOperatorKey = networkOperatorKey,
                                    nowMs = nowBlockMs
                                )
                                LogRepository.w(
                                    "TunnelStart",
                                    "J3 handoff failed on $networkOperatorKey via=$activeVia (marked 10m); retrying fresh scan with via=$nextVia"
                                )
                                val retryProfile = attemptProfile.copy(exitCountry = nextVia, legacyExitCountryH3 = "")
                                val retryStep = step.copy(handshakeVia = nextVia, suppressExitCountryH3 = false)
                                when (val freshRes = runAttemptWithTraffic(useFreshScan = true, attemptProfile = retryProfile)) {
                                    is SmartCandidateResult.Success -> {
                                        if (!isCancelled()) {
                                            return handleSingleRouteSuccess(
                                                res = freshRes,
                                                attemptProfile = retryProfile,
                                                step = retryStep,
                                                usesLadder = usesLadder,
                                                networkKey = networkKey,
                                                networkOperatorKey = networkOperatorKey,
                                                modeLabel = modeLabel,
                                                sniLabel = sniLabel,
                                                carrierTag = carrierTag,
                                                startOverallMs = startOverallMs,
                                                compiledGeo = compiledGeo,
                                                fxSettings = fxSettings,
                                                h3BlockedAppliedViaPsiphon = false
                                            )
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                            var updatedHandshakeMap = settings.learnedMasqueCombos
                            runCatching {
                                settingsRepo.updateSettings { s ->
                                    updatedHandshakeMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.markHandshakeViaBlocked(
                                        existing = s.learnedMasqueCombos,
                                        key = networkOperatorKey,
                                        nowMs = nowBlockMs,
                                        source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                        evidence = "helper_failed",
                                        logTag = "TunnelStart"
                                    )
                                    s.copy(learnedMasqueCombos = updatedHandshakeMap)
                                }
                            }
                            activeLearnedCombo = updatedHandshakeMap[
                                app.novavpn.core.net.diag.NetworkKnowledgeStore.learnedComboKey(
                                    networkOperatorKey,
                                    CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                                )
                            ] ?: updatedHandshakeMap[networkOperatorKey]
                            val requestedCc = CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                            if (requestedCc.isNotEmpty()) {
                                // Y1 (1): Retry same H3+via with fresh state before giving up the country
                                if (!isHandoffTimeout) {
                                    LogRepository.i(
                                        "TunnelStart",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.VIA_RETRY)
                                    )
                                    backend.rotatePsiphonState()
                                    val freshViaRes = runAttemptWithTraffic(useFreshScan = true, attemptProfile = attemptProfile)
                                    if (freshViaRes is SmartCandidateResult.Success && !isCancelled()) {
                                        return handleSingleRouteSuccess(
                                            res = freshViaRes,
                                            attemptProfile = attemptProfile,
                                            step = step,
                                            usesLadder = usesLadder,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            modeLabel = modeLabel,
                                            sniLabel = sniLabel,
                                            carrierTag = carrierTag,
                                            startOverallMs = startOverallMs,
                                            compiledGeo = compiledGeo,
                                            fxSettings = fxSettings,
                                            h3BlockedAppliedViaPsiphon = false
                                        )
                                    }
                                }

                                // Y1 (2): Try H2+Psiphon preserving the SAME requested country
                                if (!isCancelled()) {
                                    LogRepository.i(
                                        "TunnelStart",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.H2_PSIPHON)
                                    )
                                    val (h2PsiphonProfile, h2PsiphonStep) = CountryFallbackPolicy.buildH2PsiphonFallback(
                                        baseProfile = attemptProfile,
                                        baseStep = step,
                                        requestedCountry = requestedCc
                                    )
                                    val h2PsiphonRes = runAttemptWithTraffic(useFreshScan = true, attemptProfile = h2PsiphonProfile)
                                    if (h2PsiphonRes is SmartCandidateResult.Success && !isCancelled()) {
                                        return handleSingleRouteSuccess(
                                            res = h2PsiphonRes,
                                            attemptProfile = h2PsiphonProfile,
                                            step = h2PsiphonStep,
                                            usesLadder = usesLadder,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            modeLabel = modeLabel,
                                            sniLabel = sniLabel,
                                            carrierTag = "h2+psiphon",
                                            startOverallMs = startOverallMs,
                                            compiledGeo = compiledGeo,
                                            fxSettings = fxSettings,
                                            h3BlockedAppliedViaPsiphon = true
                                        )
                                    }
                                }

                                // Y1 (3): Only if both country-preserving stages fail, fall back to Iran IP temporarily with explicit notice
                                if (!isCancelled()) {
                                    val iranReason = CountryFallbackPolicy.classifyPsiphonFailureReason(
                                        reason = res.reason,
                                        isVerifyTrafficFailed = res.isVerifyTrafficFailed,
                                        helperWasSlowInSession = slowPsiphonInSession.getAndSet(false)
                                    ) ?: CountryFallbackPolicy.REASON_HELPER_TIMEOUT
                                    LogRepository.w(
                                        "TunnelStart",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.IRAN, iranReason)
                                    )
                                    val plainStep = step.copy(
                                        suppressExitCountryH3 = true,
                                        usesPsiphon = false,
                                        handshakeVia = ""
                                    )
                                    val plainProfile = attemptProfile.copy(
                                        routeChain = RouteChain.AETHER,
                                        psiphonRegion = "",
                                        exitCountry = "",
                                        legacyExitCountryH3 = ""
                                    )
                                    when (val plainRes = runAttemptWithTraffic(useFreshScan = attemptFresh, attemptProfile = plainProfile)) {
                                        is SmartCandidateResult.Success -> {
                                            if (isCancelled()) {
                                                return CoreProbeOutcome.Failure(
                                                    DropReason.USER_DISCONNECTED,
                                                    "Connection cancelled",
                                                    SuggestedFixAction.NONE
                                                )
                                            }
                                            val notice = CountryFallbackPolicy.formatIranFallbackNotice(requestedCc, isPersian = isUiPersian())
                                            LogRepository.w("ExitCountry", notice)
                                            return handleSingleRouteSuccess(
                                                res = plainRes,
                                                attemptProfile = plainProfile,
                                                step = plainStep,
                                                usesLadder = usesLadder,
                                                networkKey = networkKey,
                                                networkOperatorKey = networkOperatorKey,
                                                modeLabel = modeLabel,
                                                sniLabel = sniLabel,
                                                carrierTag = if (plainStep.masqueOverH2) "h2" else "h3",
                                                startOverallMs = startOverallMs,
                                                compiledGeo = compiledGeo,
                                                fxSettings = fxSettings,
                                                h3BlockedAppliedViaPsiphon = false,
                                                fallbackNotice = notice,
                                                fallbackRequestedCountry = requestedCc
                                            )
                                        }
                                        is SmartCandidateResult.Failed -> {
                                            lastError = plainRes.reason
                                            lastDropReason = plainRes.dropReason
                                            lastSuggestedFix = plainRes.suggestedFix
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        }

                        if (!isCancelled() && !res.isHandshakeViaFailed && isNetworkOnline() && usesLadder) {
                            val reqCcFail = CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                            AutoSelectPolicy.recordCandidateOutcome(
                                key = AutoSelectPolicy.CandidateKey(
                                    networkKey = networkOperatorKey,
                                    requestedCountry = reqCcFail,
                                    carrier = carrierTag,
                                    sni = sniLabel,
                                    handshakeVia = step.handshakeVia,
                                    ipVersion = step.ipVersion.logTag,
                                    variant = listOfNotNull(
                                        step.opener.takeIf { it.isNotBlank() },
                                        step.protocolOverride?.name,
                                        if (step.suppressExitCountryH3) "noexit" else null
                                    ).joinToString(",")
                                ),
                                ok = false,
                                durationMs = (elapsedMsProvider() - attemptStartWallMs).coerceAtLeast(0L),
                                nowMs = nowMsProvider()
                            )
                            if (sniLabel.isNotBlank()) recentFailedSnis += sniLabel
                            if (
                                !sniRankTriggeredInRun &&
                                app.novavpn.core.net.diag.SniUploadRanker.shouldTrigger(
                                    sniThrottledOrDeadDataplane = res.reason.contains("traffic", ignoreCase = true),
                                    recentFailedSnis = recentFailedSnis
                                )
                            ) {
                                val gwEp = settings.lastKnownGoodEndpoint.trim()
                                val gwHost = gwEp.substringBeforeLast(':').trim('[', ']')
                                val gwPort = gwEp.substringAfterLast(':', "443").toIntOrNull() ?: 443
                                if (gwHost.isNotBlank()) {
                                    sniRankTriggeredInRun = true
                                    runCatching {
                                        // P6: wait 2s after core stop and confirm network readiness before probing SNIs
                                        delayFn(2_000L)
                                        if (!isCancelled() && isNetworkOnline()) {
                                            app.novavpn.core.net.diag.SniUploadRanker.measureAndStore(
                                                networkKey = networkOperatorKey,
                                                gatewayHost = gwHost,
                                                gatewayPort = gwPort,
                                                candidates = effectiveFallbackSnis,
                                                nowMs = nowMsProvider()
                                            )
                                        } else {
                                            LogRepository.i("SniRank", "SNI rank skipped reason=network_not_ready")
                                        }
                                    }
                                }
                            }
                            // P1: On country request Psiphon failure (no traffic / not ready / refused / helper slow),
                            // skip remaining same-carrier SNI attempts and rotate to the next distinct carrier.
                            if (isCountryRequested && reqCcFail.isNotEmpty()) {
                                val normFailedCarrier = CountryFallbackPolicy.normalizeCarrierTag(carrierTag)
                                triedCountryCarriers.add(normFailedCarrier)
                                val helperWasSlow = slowPsiphonInSession.getAndSet(false)
                                val rotReason = CountryFallbackPolicy.classifyPsiphonFailureReason(
                                    reason = res.reason,
                                    isVerifyTrafficFailed = res.isVerifyTrafficFailed,
                                    helperWasSlowInSession = helperWasSlow
                                )
                                if (rotReason != null) {
                                    skipCarriersInRun.add(normFailedCarrier)
                                    val allTried = triedCountryCarriers + skipCarriersInRun
                                    val nextCarrier = if (
                                        rotReason == CountryFallbackPolicy.REASON_HELPER_SLOW &&
                                        CountryFallbackPolicy.CountryCarrier.H2_PSIPHON.tag !in allTried
                                    ) {
                                        CountryFallbackPolicy.CountryCarrier.H2_PSIPHON
                                    } else {
                                        CountryFallbackPolicy.nextUntriedCarrier(
                                            failedCarrierTag = normFailedCarrier,
                                            triedCarriers = allTried
                                        )
                                    }
                                    if (nextCarrier != null) {
                                        LogRepository.i(
                                            "TunnelStart",
                                            CountryFallbackPolicy.formatCarrierRotateLog(
                                                country = reqCcFail,
                                                fromCarrier = carrierTag,
                                                toCarrier = nextCarrier.tag,
                                                reason = rotReason
                                            )
                                        )
                                        reorderRemainingSpecsForCarrier(
                                            remaining = remainingSteps,
                                            nextCarrier = nextCarrier,
                                            protocol = activeProfileForRun.aetherProtocol,
                                            routeChain = activeProfileForRun.routeChain,
                                            fallbackSni = activeProfileForRun.masqueSni.trim().ifBlank { effectiveFallbackSnis.firstOrNull() ?: "chatgpt.com" },
                                            requestedCountry = reqCcFail
                                        )
                                    }
                                }
                            }
                            if (activeLearnedCombo != null) {
                                val learnedSpec = MasqueAttemptSpec(
                                    sni = activeLearnedCombo.sni,
                                    masqueOverH2 = activeLearnedCombo.masqueOverH2,
                                    ipVersion = activeLearnedCombo.ipVersion
                                )
                                if (step.matchesCombo(learnedSpec)) {
                                    var updatedMap = settings.learnedMasqueCombos
                                    val scopedFailKey = app.novavpn.core.net.diag.NetworkKnowledgeStore.learnedComboKey(networkOperatorKey, reqCcFail)
                                    runCatching {
                                        settingsRepo.updateSettings { s ->
                                            updatedMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordFailure(
                                                existing = s.learnedMasqueCombos,
                                                key = scopedFailKey,
                                                failedSpec = step
                                            )
                                            s.copy(learnedMasqueCombos = updatedMap)
                                        }
                                    }
                                    activeLearnedCombo = app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
                                        existing = updatedMap,
                                        key = networkOperatorKey,
                                        requestedCountry = reqCcFail
                                    )
                                }
                            }
                        }
                        if (!isCancelled() && isH3Step && !attemptFresh) {
                            h3CachedGatewayFailed = true
                            LogRepository.i(
                                "TunnelStart",
                                "H3 cached gateway failed; skipping remaining cached H3 quick-reconnect attempts"
                            )
                        }
                        if (!isCancelled() && (res.isH3NoGateway || capThisH3DeadProbe) && usesLadder) {
                            val nowBlockMs = nowMsProvider()
                            val probeMs = (elapsedMsProvider() - attemptStartWallMs).coerceAtLeast(0L)
                            h3BlockedInThisRun = true
                            h3NoGatewayInThisRun = true
                            val slowNow = app.novavpn.core.net.diag.DiagnosticsPlaybook.isVerySlowNetwork(cachedNetProf)
                            if (slowNow) {
                                LogRepository.i(
                                    "TunnelStart",
                                    "NETWORK_VERY_SLOW: skipping persistent H3 blocked mark on $networkOperatorKey (ms=$probeMs)"
                                )
                            } else {
                                var updatedBlockedMap = settings.learnedMasqueCombos
                                runCatching {
                                    settingsRepo.updateSettings { s ->
                                        updatedBlockedMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.markPlainH3Blocked(
                                            existing = s.learnedMasqueCombos,
                                            key = networkOperatorKey,
                                            nowMs = nowBlockMs,
                                            source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                            evidence = if (capThisH3DeadProbe) "h3_quic_dead_fast_fail" else "h3_no_gateway",
                                            logTag = "TunnelStart"
                                        )
                                        s.copy(learnedMasqueCombos = updatedBlockedMap)
                                    }
                                }
                                activeLearnedCombo = updatedBlockedMap[networkOperatorKey]
                            }
                            val fastFailReason = if (capThisH3DeadProbe) "h3_quic_dead_fast_fail" else "h3_no_gateway"
                            LogRepository.w(
                                "TunnelStart",
                                "H3 gateway blocked on $networkOperatorKey; advancing ladder (reason=$fastFailReason slow=$slowNow ms=$probeMs)"
                            )
                            LogRepository.i(
                                "ConnectBreakdown",
                                "reason=$fastFailReason ms=$probeMs carrier=h3 op=$networkOperatorKey"
                            )
                            if (!step.masqueOverH2) break
                        }
                        if (res.dropReason == DropReason.INVALID_CONFIG) {
                            return CoreProbeOutcome.Failure(lastDropReason, lastError, lastSuggestedFix)
                        }

                        if (isExitMismatch &&
                            !retriedWithoutExitCountry &&
                            consecutiveExitMismatchFailures >= 2 &&
                            InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry).isNotEmpty()
                        ) {
                            val requested = InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry)
                            retriedWithoutExitCountry = true
                            activeProfileForRun = activeProfileForRun.copy(exitCountry = "", legacyExitCountryH3 = "")
                            val retryNotice = formatExitCountryAutoFallbackNotice(requested)
                            val iranNotice = CountryFallbackPolicy.formatIranFallbackNotice(requested, isPersian = isUiPersian())
                            LogRepository.w(
                                "TunnelStart",
                                CountryFallbackPolicy.formatLogLine(requested, CountryFallbackPolicy.Stage.IRAN, "exit_mismatch")
                            )
                            LogRepository.w("TunnelStart", retryNotice)
                            onExitCountryFallbackNotice?.invoke(retryNotice)
                            onProbeProgress(retryNotice)
                            if (!isCancelled()) {
                                delayFn(RETRY_PAUSE_MS)
                                val fallbackStep = step.copy(suppressExitCountryH3 = true, usesPsiphon = false, handshakeVia = "")
                                val fallbackProfile = attemptProfile.copy(
                                    routeChain = if (usesLadder) RouteChain.AETHER else attemptProfile.routeChain,
                                    psiphonRegion = "",
                                    exitCountry = "",
                                    legacyExitCountryH3 = ""
                                )
                                when (val fbRes = runAttemptWithTraffic(useFreshScan = true, attemptProfile = fallbackProfile)) {
                                    is SmartCandidateResult.Success -> {
                                        if (isCancelled()) {
                                            return CoreProbeOutcome.Failure(
                                                DropReason.USER_DISCONNECTED,
                                                "Connection cancelled",
                                                SuggestedFixAction.NONE
                                            )
                                        }
                                        return handleSingleRouteSuccess(
                                            res = fbRes,
                                            attemptProfile = fallbackProfile,
                                            step = fallbackStep,
                                            usesLadder = usesLadder,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            modeLabel = "fresh scan",
                                            sniLabel = sniLabel,
                                            carrierTag = if (fallbackStep.masqueOverH2) "h2" else "h3",
                                            startOverallMs = startOverallMs,
                                            compiledGeo = compiledGeo,
                                            fxSettings = fxSettings,
                                            fallbackNotice = iranNotice,
                                            fallbackRequestedCountry = requested
                                        )
                                    }
                                    is SmartCandidateResult.MissingBinary -> {
                                        return CoreProbeOutcome.Failure(
                                            dropReason = DropReason.MISSING_BINARY,
                                            errorMessage = "Native binary missing: ${fbRes.binaryName} (${fbRes.expectedPath}).",
                                            suggestedFix = SuggestedFixAction.NONE
                                        )
                                    }
                                    is SmartCandidateResult.PortConflict -> {
                                        if (allowFixedPortError) {
                                            return CoreProbeOutcome.Failure(
                                                dropReason = DropReason.PORT_CONFLICT,
                                                errorMessage = "Custom local port ${fbRes.port} is already in use by another process.",
                                                suggestedFix = SuggestedFixAction.NONE
                                            )
                                        }
                                    }
                                    is SmartCandidateResult.Failed -> {
                                        lastError = fbRes.reason
                                        lastDropReason = fbRes.dropReason
                                        lastSuggestedFix = fbRes.suggestedFix
                                    }
                                }
                            }
                        }

                        if (attemptNum < totalAttempts && !isCancelled()) {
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

            if (!hadBeenConnectedOnce && !didFullResetRetry &&
                LearnedComboPolicy.recordFullLadderFailure(networkOperatorKey)
            ) {
                didFullResetRetry = true
                h3BlockedInThisRun = false
                h3NoGatewayInThisRun = false
                activeLearnedCombo = null
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearKey(
                                existing = s.learnedMasqueCombos,
                                key = networkOperatorKey,
                                reason = app.novavpn.core.net.diag.NetworkKnowledgeStore.REASON_SELF_HEAL,
                                logTag = "TunnelStart"
                            )
                        )
                    }
                }
                cycleFreshScan = true
                onProbeProgress("Retrying fresh after clearing network marks…")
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
                if (isManualRoute) {
                    val manualFailMsg = context?.getString(R.string.err_manual_route_two_rounds)
                        ?: "اتصال با مسیر دستی پس از ۲ دور تلاش ناموفق بود (تغییر خودکار پروتکل انجام نشد). می‌توانید حالت خودکار را امتحان کنید یا دوباره تلاش کنید."
                    return CoreProbeOutcome.Failure(
                        lastDropReason,
                        manualFailMsg,
                        SuggestedFixAction.TRY_SMART_AUTO
                    )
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
        isAutomaticRestart: Boolean,
        usedAttemptPorts: MutableSet<Int>,
        isCancelled: () -> Boolean,
        h3NoGatewayAbortThreshold: Int = CoreProcessManager.NO_GATEWAY_ABORT_THRESHOLD,
        isPhysicalLinkHealthy: () -> Boolean = { true },
        networkOperatorKey: String = "",
        onPsiphonStartupMeasured: ((country: String, durationMs: Long) -> Unit)? = null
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
            override fun rotatePsiphonState() {
                coreManager.rotatePsiphonStateForFreshRetry(mainWorkDir)
            }

            override suspend fun stopAll(killOrphans: Boolean) {
                coreManager.stopAll(killOrphans = killOrphans)
            }

            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): SmartCandidateResult = runCandidateWithEndpoint(
                candidate = candidate,
                profile = profile,
                useQuickCache = useQuickCache,
                readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                endpointOverride = null
            )

            override suspend fun runCandidateWithEndpoint(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?,
                endpointOverride: String?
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

                val portAlloc = allocateAttemptPorts(settings, isAutomaticRestart, usedAttemptPorts)
                val cleanEpOverride = endpointOverride?.trim()?.takeIf { it.isNotEmpty() }
                fun buildForPorts(
                    socksPort: Int?,
                    httpPort: Int?,
                    internalChainPort: Int?
                ): Result<BuiltLaunchPlan> = AetherCommandBuilder.build(
                    nativeDir = nativeDir,
                    workDir = mainWorkDir,
                    profile = candidateProfile,
                    settings = settings,
                    resolvedRoute = candidate.route,
                    useFreshScan = !useQuickCache || cleanEpOverride != null,
                    sessionAuth = null,
                    nonVpnDnsServers = nonVpnDns,
                    psiphonSlot = coreManager.psiphonSlot,
                    extraCompiledDirectRules = candidateGeo.directRules,
                    extraCompiledBlockRules = candidateGeo.blockRules,
                    forceQuickReconnect = if (cleanEpOverride != null) false else useQuickCache && candidateProfile.customEndpoint.isBlank(),
                    endpointOverride = cleanEpOverride,
                    readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                    socksPortOverride = socksPort,
                    httpPortOverride = httpPort,
                    internalChainPortOverride = internalChainPort
                )

                val planResult = buildForPorts(
                    portAlloc.socksPortOverride,
                    portAlloc.httpPortOverride,
                    portAlloc.internalChainPortOverride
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
                        debugConnections = settings.debugConnections,
                        allowAutoReplacePorts = portAlloc.allowAutoReplacePorts,
                        rebuildPlanWithPorts = { newSocks, newHttp, newInternal ->
                            buildForPorts(newSocks, newHttp, newInternal)
                        },
                        h3NoGatewayAbortThreshold = h3NoGatewayAbortThreshold,
                        isPhysicalLinkHealthy = isPhysicalLinkHealthy,
                        networkOperatorKey = networkOperatorKey,
                        onPsiphonStartupMeasured = onPsiphonStartupMeasured
                    )
                ) {
                    is CoreStartResult.Ready -> {
                        val coreElapsed = (elapsedMsProvider() - startMs).coerceAtLeast(1L)
                        LogRepository.i("Timing", "Core ready (${candidate.label}) in ${coreElapsed}ms")
                        SmartCandidateResult.Success(
                            candidate = candidate,
                            route = candidate.route,
                            plan = plan.copy(finalSocksPort = res.socksPort, finalHttpPort = res.httpPort),
                            socksPort = res.socksPort,
                            httpPort = res.httpPort,
                            auth = plan.sessionAuth,
                            detectedEndpoint = res.detectedEndpoint,
                            connectElapsedMs = coreElapsed,
                            pingMs = null,
                            usedSavedEndpoint = false,
                            usedQuickCache = useQuickCache,
                            effectiveProfile = candidateProfile,
                            detectedExitCountry = res.detectedExitCountry
                        )
                    }
                    is CoreStartResult.TimedOut -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT
                    )
                    is CoreStartResult.H3NoGateway -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        isH3NoGateway = true
                    )
                    is CoreStartResult.HandshakeViaFailed -> SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = res.reason,
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        isHandshakeViaFailed = true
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
        verifyHttpsAfterCoreStart: Boolean = false,
        excludedRoutesOnFailover: Set<RouteChain> = emptySet(),
        networkOperatorKey: String = networkKey,
        hasGlobalIpv6: Boolean = false,
        isAutomaticRestart: Boolean = false,
        initialAttemptSpec: MasqueAttemptSpec? = null,
        onExitCountryFallbackNotice: ((String) -> Unit)? = null,
        onUnstableRouteFallback: ((exitCountry: String, networkOpKey: String) -> Unit)? = null,
        dropCachedGatewayAndSni: Boolean = false,
        preferredFirstCarrier: String? = null,
        slowPsiphonInSession: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false)
    ): CoreProbeOutcome {
        val nowMs = nowMsProvider()
        val allowFixedPortError = settings.vpnMode == VpnMode.PROXY_ONLY && settings.customPortsFixed && !isAutomaticRestart
        val hasPsiphon = backend.hasPsiphonBinary()
        val hasTor = backend.hasTorBinary()
        val smartInitReqCc = CountryFallbackPolicy.normalizeRequestedCountry(profile.effectiveExitCountry)
        var activeLearnedCombo = app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
            existing = settings.learnedMasqueCombos,
            key = networkOperatorKey,
            requestedCountry = smartInitReqCc
        )
        val simSubId = context?.let { NetworkProfiler.readActiveDataSimSubId(it) }
        val transportLabel = context?.let { NetworkProfiler.readActiveTransportLabel(it) } ?: "unknown"
        val cachedProf = networkProfiler?.cached(networkOperatorKey) ?: networkProfiler?.latestProfile?.value
        val h3Policy = NetworkProfiler.resolveH3Policy(
            profile = cachedProf,
            learnedCombo = activeLearnedCombo,
            operatorKey = networkOperatorKey,
            simSubId = simSubId,
            transport = transportLabel,
            nowMs = nowMs
        )
        if (h3Policy.disagreedWithHistory) {
            LogRepository.i(
                NetworkProfiler.LOG_TAG,
                "profile disagrees with history (smart_auto operatorKey=$networkOperatorKey sim=$simSubId transport=$transportLabel)"
            )
        }
        val smartH3Entry = settings.learnedMasqueCombos[networkOperatorKey]
        var h3BlockedInThisRun = LearnedComboPolicy.isPlainH3Blocked(smartH3Entry, nowMs) ||
            LearnedComboPolicy.isPlainH3Blocked(activeLearnedCombo, nowMs)
        var h3ViaBlockedInThisRun = LearnedComboPolicy.isHandshakeViaBlocked(smartH3Entry, networkOperatorKey, nowMs) ||
            LearnedComboPolicy.isHandshakeViaBlocked(activeLearnedCombo, networkOperatorKey, nowMs)
        val smartManualIgnoresMark = !isAutomaticRestart && h3BlockedInThisRun
        if (smartManualIgnoresMark) {
            LogRepository.i("TunnelStart", "Mark cleared key=$networkOperatorKey reason=manual_connect")
        }
        val h3ProbePartialSmart = cachedProf?.h3ProbeState == app.novavpn.core.net.H3ProbeState.PARTIAL
        // R2: Plain-H3 mark blocks ONLY plain H3, never H3+via. PARTIAL probe stays unblocked.
        val isH3NotViable = !h3ProbePartialSmart && (h3BlockedInThisRun || h3Policy.blockH3)
        var didSmartFullResetRetry = false
        val wgBlockedInSession = LearnedComboPolicy.isWgBlockedInSession(networkOperatorKey, nowMs)
        val skipWireGuard = (cachedProf != null && cachedProf.udpScore == 0 && !cachedProf.quicReachable) || wgBlockedInSession
        val operatorId = context?.let {
            OperatorDetector.detect(it, settings.manualOperatorOverride).operatorId
        } ?: settings.manualOperatorOverride
        val operatorPreset = OperatorConfigCatalog.presetFor(operatorId)
        val learnedViaCountry = LearnedComboPolicy.effectiveHandshakeViaForRetry(profile, activeLearnedCombo, "US")
        val preferH3WithVia = !h3ViaBlockedInThisRun &&
            (activeLearnedCombo?.lastHandshakeVia?.isNotBlank() == true || (h3BlockedInThisRun && cachedProf?.quicReachable == true))
        var networkScores = settings.smartAutoScores[networkKey].orEmpty()
        val wgDataPlaneVerified = networkScores.any {
            (it.protocol == AetherProtocol.WIREGUARD || it.protocol == AetherProtocol.WARP_IN_WARP) &&
                it.lastSuccessMs > 0L && it.consecutiveFailures == 0
        }
        val pool = SmartAutoScorer.buildCandidatePool(
            profile = profile,
            hasPsiphon = hasPsiphon,
            hasTor = hasTor,
            isH3Blocked = isH3NotViable,
            skipWireGuard = skipWireGuard,
            operatorId = operatorId,
            quicReachable = cachedProf?.quicReachable == true,
            preferH3WithVia = preferH3WithVia,
            handshakeViaCountry = learnedViaCountry,
            isH3ViaBlocked = h3ViaBlockedInThisRun,
            wgDataPlaneVerified = wgDataPlaneVerified
        )
        val rankedRaw = SmartAutoScorer.rankCandidates(
            pool,
            networkScores,
            nowMs,
            isH3Blocked = isH3NotViable,
            isH3ViaBlocked = h3ViaBlockedInThisRun
        )
        val verifiedScopeKey = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.buildScopeKey(
            operatorId = operatorId,
            transportType = transportLabel
        )
        val activeVerifiedProfile = if (context != null && !dropCachedGatewayAndSni && excludedRoutesOnFailover.isEmpty()) {
            app.novavpn.core.net.diag.VerifiedNetworkProfileStore.loadValid(context, verifiedScopeKey, nowMs)
        } else null
        val rankedWithVerified = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.prioritizeWithVerifiedProfile(
            items = rankedRaw,
            verifiedProfile = activeVerifiedProfile,
            manualOverride = (initialAttemptSpec != null),
            nowMs = nowMs
        ) { cand, vp ->
            cand.route == vp.chain && cand.protocol == vp.protocol && cand.masqueOverH2 == vp.masqueOverH2
        }
        val ranked = if (excludedRoutesOnFailover.isEmpty()) {
            rankedWithVerified
        } else {
            rankedWithVerified.filterNot { it.route in excludedRoutesOnFailover } +
                rankedWithVerified.filter { it.route in excludedRoutesOnFailover }
        }

        val learnedCombo = activeLearnedCombo
        val operatorMergedSniList = OperatorConfigCatalog.mergeSniFallbackForOperator(
            operatorId = operatorId,
            userFallbackList = settings.sniFallbackList
        )
        val hasTwoLetterProfileExit = MasqueFallbackLadder.isTwoLetterCountryCode(profile.effectiveExitCountry)
        if (hasTwoLetterProfileExit && ranked.isEmpty()) {
            val cc = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
            val msg = context?.getString(R.string.exit_country_no_route_on_network, cc)
                ?: "برای کشور $cc روی این شبکه مسیری نیست؛ خروجی خودکار؟"
            LogRepository.w("ExitCountry", "No viable route for requested exit=$cc on $networkOperatorKey")
            return CoreProbeOutcome.Failure(
                dropReason = DropReason.CORE_EXITED,
                errorMessage = msg,
                suggestedFix = SuggestedFixAction.TRY_SMART_AUTO
            )
        }
        val usableLearnedForSmartAuto = if (dropCachedGatewayAndSni) {
            null
        } else {
            learnedCombo?.takeIf { lc ->
                val h3Flagged = h3BlockedInThisRun && !lc.masqueOverH2
                val invalidPlainH2 = hasTwoLetterProfileExit && lc.masqueOverH2 && !lc.usesPsiphon
                !h3Flagged && !invalidPlainH2 && lc.consecutiveFailures < LearnedComboPolicy.CLEAR_AFTER_CONSECUTIVE_FAILURES
            }
        }
        val useMciPresetSniStart = operatorId == app.novavpn.domain.model.OperatorId.MCI &&
            MasqueFallbackLadder.isDefaultOrAutoSni(profile.masqueSni)
        val initialSniClean = initialAttemptSpec?.sni?.trim()?.takeIf { it.isNotEmpty() }
        val primarySni = (
            initialSniClean
                ?: usableLearnedForSmartAuto?.sni
                ?: (if (useMciPresetSniStart) operatorMergedSniList.firstOrNull() else profile.masqueSni)
                ?: profile.masqueSni
            ).trim()
        val sanitizedFallback = operatorMergedSniList
            .map { it.trim() }
            .filter { it.isNotEmpty() && InputValidators.validateMasqueSni(it, allowEmpty = false).isValid }
            .distinct()
            .ifEmpty { VpnProfile.DEFAULT_SNI_FALLBACK_LIST }
        val extraFallbackSnis = sanitizedFallback.filterNot { it == primarySni }

        val rememberedWinner = if (dropCachedGatewayAndSni) {
            null
        } else {
            SmartAutoScorer.selectBestNonDemotedFastCandidate(ranked, networkScores, nowMs)
        }
        var activeProfileForRun = profile
        var consecutiveExitMismatchFailures = 0
        var retriedWithoutExitCountry = false
        var emittedUnsupportedPsiphonNotice = false
        var forceFreshAll = useFreshScan || dropCachedGatewayAndSni
        val alternativesTried = mutableListOf<String>()
        var lastError = "Failed to establish tunnel core"
        var lastDropReason = DropReason.CORE_EXITED
        var lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS

        var lastAttemptIpVersion: MasqueIpVersion? = null
        var attemptsWithoutProgress = 0
        val smartLadderStartMs = elapsedMsProvider()
        val allowIpv6DataPlane = hasGlobalIpv6 && cachedProf?.h2V6Reachable == true

        suspend fun runCandidateWithTraffic(
            candidate: SmartAutoCandidate,
            attemptProfile: VpnProfile,
            useQuickCache: Boolean,
            readinessTimeoutOverrideMs: Long?,
            endpointOverride: String? = null,
            ipVersion: MasqueIpVersion? = null
        ): SmartCandidateResult {
            val result = backend.runCandidateWithEndpoint(
                candidate = candidate,
                profile = attemptProfile,
                useQuickCache = useQuickCache,
                readinessTimeoutOverrideMs = readinessTimeoutOverrideMs,
                endpointOverride = endpointOverride
            )
            if (result !is SmartCandidateResult.Success) return result
            val smartUsesPsiphon = attemptProfile.routeChain == RouteChain.AETHER_PSIPHON ||
                attemptProfile.routeChain == RouteChain.PSIPHON_ONLY ||
                attemptProfile.routeChain == RouteChain.PSIPHON_REVERSE
            val smartCarrierTag = when {
                smartUsesPsiphon && attemptProfile.masqueOverH2 -> "h2+psiphon"
                smartUsesPsiphon && !attemptProfile.masqueOverH2 -> "h3+psiphon"
                !attemptProfile.masqueOverH2 && attemptProfile.effectiveExitCountry.isNotBlank() -> "h3+via"
                attemptProfile.masqueOverH2 -> "h2"
                else -> "h3"
            }
            return verifyCandidateTraffic(
                result = result,
                enabled = verifyHttpsAfterCoreStart,
                isCancelled = isCancelled,
                stopAttempt = { backend.stopAll(killOrphans = true) },
                networkOperatorKey = networkOperatorKey,
                ipVersion = ipVersion,
                usesPsiphon = smartUsesPsiphon,
                requestedCountry = attemptProfile.effectiveExitCountry,
                carrierTag = smartCarrierTag
            )
        }

        val skipCarriersInSmartRun = mutableSetOf<String>()
        val triedCountryCarriersSmart = mutableSetOf<String>()

        suspend fun runCandidateAttempt(
            candidate: SmartAutoCandidate,
            attemptProfileRaw: VpnProfile,
            step: MasqueAttemptSpec,
            attemptIndex: Int,
            totalPlanned: Int,
            onRotateCountryCarrier: ((CountryFallbackPolicy.CountryCarrier) -> Unit)? = null
        ): CoreProbeOutcome? {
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

            val baseAttemptProfile = if (activeProfileForRun.effectiveExitCountry.isEmpty() && attemptProfileRaw.effectiveExitCountry.isNotEmpty()) {
                attemptProfileRaw.copy(exitCountry = "", legacyExitCountryH3 = "")
            } else {
                attemptProfileRaw
            }
            val sanitizedProfile = sanitizeProfileForPsiphonCountry(
                attemptProfile = baseAttemptProfile.copy(
                    routeChain = if (step.usesPsiphon) RouteChain.AETHER_PSIPHON else candidate.route
                ),
                alreadyNotifiedUnsupported = emittedUnsupportedPsiphonNotice,
                onUnsupportedNotified = { emittedUnsupportedPsiphonNotice = true },
                onExitCountryFallbackNotice = onExitCountryFallbackNotice,
                onProbeProgress = onProbeProgress
            ).copy(routeChain = candidate.route)
            val attemptProfile = if (!candidate.masqueOverH2 &&
                LearnedComboPolicy.isHandshakeViaBlocked(activeLearnedCombo, networkOperatorKey, nowMsProvider())
            ) {
                sanitizedProfile.copy(exitCountry = "", legacyExitCountryH3 = "")
            } else {
                sanitizedProfile
            }
            val requestedExit = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
            val exitCountryNotApplied = requestedExit.isNotEmpty() && !candidateSupportsExitCountry(candidate, requestedExit)
            val usesExitHelper = AetherCommandBuilder.usesH3ExitCountryHelper(candidate.route, attemptProfile)
            val isWgCandidate = candidate.protocol == AetherProtocol.WIREGUARD || candidate.protocol == AetherProtocol.WARP_IN_WARP
            val wgPriorFails = if (isWgCandidate) {
                maxOf(
                    LearnedComboPolicy.wgFailCountInSession(networkOperatorKey, nowMsProvider()),
                    networkScores.firstOrNull { candidate.matches(it) }?.consecutiveFailures ?: 0
                )
            } else 0
            val capBase = if (isWgCandidate && wgPriorFails >= 2) {
                SmartAutoScorer.WG_SHORT_TIMEOUT_MS
            } else {
                SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS + if (usesExitHelper) AetherCommandBuilder.EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS else 0L
            }
            val isLearnedStep = usableLearnedForSmartAuto != null &&
                step.masqueOverH2 == usableLearnedForSmartAuto.masqueOverH2 &&
                step.sni == usableLearnedForSmartAuto.sni
            val h3NotViableByProfile = !candidate.masqueOverH2 &&
                (isH3NotViable || cachedProf?.quicReachable == false)
            val sniProbeCapApplies = cachedProf != null &&
                !candidate.masqueOverH2 &&
                !usesExitHelper &&
                !isLearnedStep &&
                step.sni.isNotBlank() &&
                totalPlanned > 1
            val rawCandidateCapMs = minOf(
                AetherCommandBuilder.effectiveReadinessTimeoutMs(candidate.route, attemptProfile),
                capBase
            )
            val isMciH2Cap = operatorId == OperatorId.MCI && cachedProf?.quicReachable == true && candidate.masqueOverH2
            val candidateCapMs = when {
                h3NotViableByProfile && !usesExitHelper -> minOf(rawCandidateCapMs, H3_NOT_VIABLE_CAP_MS)
                isMciH2Cap -> minOf(rawCandidateCapMs, AetherCommandBuilder.H2_MCI_READINESS_TIMEOUT_MS)
                sniProbeCapApplies -> minOf(rawCandidateCapMs, SNI_SCAN_NO_GATEWAY_TIMEOUT_MS)
                else -> rawCandidateCapMs
            }
            val carrierKeyForQuick = step.carrierTag(candidate.protocol, candidate.route)
            val isCarrierSuspiciousNow = when {
                isWgCandidate -> LearnedComboPolicy.isWgSuspicious(networkOperatorKey, nowMsProvider())
                candidate.masqueOverH2 -> LearnedComboPolicy.isH2Suspicious(networkOperatorKey, nowMsProvider(), step.ipVersion)
                else -> false
            }
            val ipFamilyChanged = lastAttemptIpVersion != null && lastAttemptIpVersion != step.ipVersion
            if (ipFamilyChanged) {
                AetherCoreAdapter.clearAetherStateCacheFiles(backend.workDir)
                LogRepository.i(
                    "SmartAuto",
                    "IP family changed (${lastAttemptIpVersion?.logTag} -> ${step.ipVersion.logTag}); cleared Aether cache & disabled quick reconnect"
                )
            }
            lastAttemptIpVersion = step.ipVersion
            attemptsWithoutProgress++
            val tryQuickFirst = !forceFreshAll &&
                !step.useFreshScan &&
                !ipFamilyChanged &&
                step.endpointOverride == null &&
                candidate == rememberedWinner &&
                attemptProfile.customEndpoint.isBlank() &&
                settings.preferLastGoodGateway &&
                !isCarrierSuspiciousNow

            val quickFlagsToTry = if (tryQuickFirst) listOf(true, false) else listOf(false)
            var candidateFailed = false

            if (isCarrierSuspiciousNow && useFreshScan) {
                LogRepository.i(
                    "SmartAuto",
                    "Skipping quick-reconnect for suspicious carrier=$carrierKeyForQuick ip=${step.ipVersion.logTag} on $networkOperatorKey"
                )
            }

            for (useQuick in quickFlagsToTry) {
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                }
                val modeTag = if (useQuick) "quick reconnect" else "fresh scan"
                val carrierTag = step.carrierTag(candidate.protocol, candidate.route)
                val sniLabel = step.sni.ifEmpty { "default" }
                val epNote = step.endpointOverride?.let { ", ep=$it" }.orEmpty()
                val exitNote = if (exitCountryNotApplied) ", exit country not applied" else ""
                LogRepository.i(
                    "SmartAuto",
                    "attempt $attemptIndex/$totalPlanned: ${candidate.label} sni=$sniLabel carrier=$carrierTag ip=${step.ipVersion.logTag} ($modeTag$epNote, timeout=${candidateCapMs / 1000}s$exitNote)"
                )
                onProbeProgress("Trying: ${candidate.label}…")

                when (
                    val res = runCandidateWithTraffic(
                        candidate = candidate,
                        attemptProfile = attemptProfile,
                        useQuickCache = useQuick,
                        readinessTimeoutOverrideMs = candidateCapMs,
                        endpointOverride = step.endpointOverride,
                        ipVersion = step.ipVersion
                    )
                ) {
                    is SmartCandidateResult.Success -> {
                        if (isCancelled()) {
                            return CoreProbeOutcome.Failure(
                                DropReason.USER_DISCONNECTED,
                                "Connection cancelled",
                                SuggestedFixAction.NONE
                            )
                        }
                        val reqCcActual = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
                        val detectedCcActual = res.detectedExitCountry?.trim()?.uppercase().orEmpty()
                        if (reqCcActual.isNotEmpty() && detectedCcActual.isNotEmpty() &&
                            !detectedCcActual.equals(reqCcActual, ignoreCase = true) &&
                            consecutiveExitMismatchFailures < 1
                        ) {
                            consecutiveExitMismatchFailures++
                            LogRepository.w(
                                "ExitCountry",
                                "SmartAuto exit mismatch (requested=$reqCcActual actual=$detectedCcActual final=true); trying next country-capable candidate"
                            )
                            backend.stopAll(killOrphans = true)
                            candidateFailed = true
                            break
                        }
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
                        val baseModeLabel = if (useQuick) "cached ${elapsedSec}s" else "sequential ${elapsedSec}s"
                        val fullModeLabel = if (exitCountryNotApplied) "$baseModeLabel · exit country not applied" else baseModeLabel
                        val why = SmartAutoScorer.formatDecisionReason(
                            winner = candidate,
                            modeLabel = fullModeLabel,
                            score = scoreVal,
                            alternativesTried = alternativesTried
                        )
                        val unstableExit = LearnedComboPolicy.hasActiveUnstableExit(
                            existing = settings.learnedMasqueCombos,
                            networkOperatorKey = networkOperatorKey,
                            nowMs = nowMsProvider()
                        )
                        if (unstableExit != null &&
                            (step.suppressExitCountryH3 || exitCountryNotApplied || step.masqueOverH2 != profile.masqueOverH2 || step.sni != primarySni)
                        ) {
                            onUnstableRouteFallback?.invoke(unstableExit, networkOperatorKey)
                        }
                        val effectiveStep = if (res.route == RouteChain.AETHER_PSIPHON && !step.usesPsiphon) {
                            step.copy(usesPsiphon = true)
                        } else {
                            step
                        }
                        val h3BlockedViaPsiphon =
                            (h3BlockedInThisRun ||
                                LearnedComboPolicy.isH3Blocked(settings.learnedMasqueCombos[networkOperatorKey], nowMsProvider()) ||
                                LearnedComboPolicy.isH3Blocked(activeLearnedCombo, nowMsProvider())) &&
                                (effectiveStep.usesPsiphon || res.route == RouteChain.AETHER_PSIPHON) &&
                                MasqueFallbackLadder.isTwoLetterCountryCode(attemptProfile.effectiveExitCountry) &&
                                ExitCountryCatalog.isCountrySupported(attemptProfile.effectiveExitCountry, context)
                        return finalizeSuccess(
                            result = res,
                            profile = attemptProfile,
                            attemptSpec = effectiveStep,
                            networkKey = networkKey,
                            networkOperatorKey = networkOperatorKey,
                            updatedNetworkScores = networkScores,
                            compiledGeo = compiledGeo,
                            smartAutoDecisionReason = why,
                            smartAutoScore = scoreVal,
                            startOverallMs = startOverallMs,
                            winnerSource = if (useQuick) "cached" else "scan",
                            h3BlockedAppliedViaPsiphon = h3BlockedViaPsiphon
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
                        consecutiveExitMismatchFailures = 0
                        if (allowFixedPortError) {
                            val nextFree = findNextFreeLoopbackPort(res.port + 1)
                            val suggestion = nextFree?.let { " (پورت آزاد پیشنهادی: $it)" }.orEmpty()
                            return CoreProbeOutcome.Failure(
                                dropReason = DropReason.PORT_CONFLICT,
                                errorMessage = "پورت ${res.port} اشغال است$suggestion",
                                suggestedFix = SuggestedFixAction.NONE
                            )
                        }
                        lastError = "Local port ${res.port} busy; retrying with fresh port"
                        lastDropReason = DropReason.CORE_EXITED
                        lastSuggestedFix = SuggestedFixAction.NONE
                        candidateFailed = true
                        backend.stopAll(killOrphans = true)
                    }
                    is SmartCandidateResult.Failed -> {
                        val isExitMismatch = AetherCoreAdapter.isExitCountryMismatchLine(res.reason)
                        if (isExitMismatch) {
                            val req = requestedExit.ifEmpty { activeProfileForRun.effectiveExitCountry.trim() }
                            lastError = formatExitCountryMismatchError(req)
                            lastDropReason = DropReason.CORE_EXITED
                            lastSuggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                            LogRepository.w("SmartAuto", "Exit country mismatch ($req) on ${candidate.label}: ${res.reason}")
                            consecutiveExitMismatchFailures++
                        } else {
                            consecutiveExitMismatchFailures = 0
                            lastError = res.reason
                            lastDropReason = res.dropReason
                            lastSuggestedFix = res.suggestedFix
                        }
                        candidateFailed = true
                        backend.stopAll(killOrphans = true)

                        if (res.isHandshakeViaFailed && !isCancelled()) {
                            val nowBlockMs = nowMsProvider()
                            val isHandoffTimeout = res.reason.contains("did not carry over to this line in time", ignoreCase = true)
                            val activeVia = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry)
                            if (isHandoffTimeout && activeVia.isNotEmpty()) {
                                LearnedComboPolicy.markHandoffGatewayFailed(networkOperatorKey, activeVia, nowBlockMs)
                                val nextVia = LearnedComboPolicy.nextHandshakeViaCountry(
                                    requestedExitCountry = activeProfileForRun.effectiveExitCountry,
                                    currentVia = activeVia,
                                    networkOperatorKey = networkOperatorKey,
                                    nowMs = nowBlockMs
                                )
                                LogRepository.w(
                                    "SmartAuto",
                                    "J3 handoff failed on $networkOperatorKey via=$activeVia (marked 10m); retrying fresh scan with via=$nextVia"
                                )
                                val retryProfile = attemptProfile.copy(exitCountry = nextVia, legacyExitCountryH3 = "")
                                when (
                                    val freshRes = runCandidateWithTraffic(
                                        candidate = candidate.copy(handshakeVia = nextVia),
                                        attemptProfile = retryProfile,
                                        useQuickCache = false,
                                        readinessTimeoutOverrideMs = candidateCapMs
                                    )
                                ) {
                                    is SmartCandidateResult.Success -> {
                                        if (!isCancelled()) {
                                            val elapsedSec = String.format(Locale.US, "%.1f", freshRes.connectElapsedMs / 1000.0)
                                            networkScores = SmartAutoScorer.recordSuccess(
                                                existing = networkScores,
                                                candidate = candidate.copy(handshakeVia = nextVia),
                                                connectTimeMs = freshRes.connectElapsedMs,
                                                probeLatencyMs = freshRes.pingMs ?: 120,
                                                nowMs = nowMs
                                            )
                                            val scoreVal = SmartAutoScorer.computeScore(
                                                networkScores.firstOrNull { candidate.matches(it) },
                                                nowMs
                                            )
                                            val why = SmartAutoScorer.formatDecisionReason(
                                                winner = candidate.copy(handshakeVia = nextVia),
                                                modeLabel = "H3+via($nextVia) ${elapsedSec}s",
                                                score = scoreVal,
                                                alternativesTried = alternativesTried
                                            )
                                            return finalizeSuccess(
                                                result = freshRes,
                                                profile = retryProfile,
                                                attemptSpec = step.copy(handshakeVia = nextVia, suppressExitCountryH3 = false),
                                                networkKey = networkKey,
                                                networkOperatorKey = networkOperatorKey,
                                                updatedNetworkScores = networkScores,
                                                compiledGeo = compiledGeo,
                                                smartAutoDecisionReason = why,
                                                smartAutoScore = scoreVal,
                                                startOverallMs = startOverallMs,
                                                winnerSource = "h3_handoff_retry",
                                                h3BlockedAppliedViaPsiphon = false
                                            )
                                        }
                                    }
                                    else -> Unit
                                }
                            }
                            var updatedHandshakeMap = settings.learnedMasqueCombos
                            runCatching {
                                settingsRepo.updateSettings { s ->
                                    updatedHandshakeMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.markHandshakeViaBlocked(
                                        existing = s.learnedMasqueCombos,
                                        key = networkOperatorKey,
                                        nowMs = nowBlockMs,
                                        source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                        evidence = "helper_failed",
                                        logTag = "SmartAuto"
                                    )
                                    s.copy(learnedMasqueCombos = updatedHandshakeMap)
                                }
                            }
                            activeLearnedCombo = updatedHandshakeMap[
                                app.novavpn.core.net.diag.NetworkKnowledgeStore.learnedComboKey(
                                    networkOperatorKey,
                                    CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                                )
                            ] ?: updatedHandshakeMap[networkOperatorKey]
                            val requestedCc = CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                            if (requestedCc.isNotEmpty()) {
                                // Y1 (1): Retry same H3+via with fresh state before dropping the requested country
                                if (!isHandoffTimeout) {
                                    LogRepository.i(
                                        "SmartAuto",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.VIA_RETRY)
                                    )
                                    backend.rotatePsiphonState()
                                    val freshViaRes = runCandidateWithTraffic(
                                        candidate = candidate,
                                        attemptProfile = attemptProfile,
                                        useQuickCache = false,
                                        readinessTimeoutOverrideMs = candidateCapMs
                                    )
                                    if (freshViaRes is SmartCandidateResult.Success && !isCancelled()) {
                                        val elapsedSec = String.format(Locale.US, "%.1f", freshViaRes.connectElapsedMs / 1000.0)
                                        return finalizeSuccess(
                                            result = freshViaRes,
                                            profile = attemptProfile,
                                            attemptSpec = step,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            updatedNetworkScores = networkScores,
                                            compiledGeo = compiledGeo,
                                            smartAutoDecisionReason = "via_retry ${elapsedSec}s",
                                            smartAutoScore = 0.0,
                                            startOverallMs = startOverallMs,
                                            winnerSource = "scan",
                                            h3BlockedAppliedViaPsiphon = false
                                        )
                                    }
                                }

                                // Y1 (2): Try H2+Psiphon preserving the SAME requested country
                                if (!isCancelled()) {
                                    LogRepository.i(
                                        "SmartAuto",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.H2_PSIPHON)
                                    )
                                    val (h2PsiphonProfile, h2PsiphonStep) = CountryFallbackPolicy.buildH2PsiphonFallback(
                                        baseProfile = attemptProfile,
                                        baseStep = step,
                                        requestedCountry = requestedCc
                                    )
                                    val h2PsiphonCandidate = candidate.copy(
                                        route = RouteChain.AETHER_PSIPHON,
                                        masqueOverH2 = true
                                    )
                                    val h2Res = runCandidateWithTraffic(
                                        candidate = h2PsiphonCandidate,
                                        attemptProfile = h2PsiphonProfile,
                                        useQuickCache = false,
                                        readinessTimeoutOverrideMs = maxOf(candidateCapMs, RouteTimeoutBudgets.H2_PSIPHON_MS)
                                    )
                                    if (h2Res is SmartCandidateResult.Success && !isCancelled()) {
                                        val elapsedSec = String.format(Locale.US, "%.1f", h2Res.connectElapsedMs / 1000.0)
                                        return finalizeSuccess(
                                            result = h2Res,
                                            profile = h2PsiphonProfile,
                                            attemptSpec = h2PsiphonStep,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            updatedNetworkScores = networkScores,
                                            compiledGeo = compiledGeo,
                                            smartAutoDecisionReason = "h2_psiphon($requestedCc) ${elapsedSec}s",
                                            smartAutoScore = 0.0,
                                            startOverallMs = startOverallMs,
                                            winnerSource = "scan",
                                            h3BlockedAppliedViaPsiphon = true
                                        )
                                    }
                                }

                                // Y1 (3): Only if both country-preserving stages fail, fall back temporarily to Iran IP with notice
                                if (!isCancelled()) {
                                    val iranReason = CountryFallbackPolicy.classifyPsiphonFailureReason(
                                        reason = res.reason,
                                        isVerifyTrafficFailed = res.isVerifyTrafficFailed,
                                        helperWasSlowInSession = slowPsiphonInSession.getAndSet(false)
                                    ) ?: CountryFallbackPolicy.REASON_HELPER_TIMEOUT
                                    LogRepository.w(
                                        "SmartAuto",
                                        CountryFallbackPolicy.formatLogLine(requestedCc, CountryFallbackPolicy.Stage.IRAN, iranReason)
                                    )
                                    val plainCandidate = candidate.copy(
                                        route = RouteChain.AETHER,
                                        handshakeVia = ""
                                    )
                                    val plainProfile = attemptProfile.copy(
                                        routeChain = RouteChain.AETHER,
                                        psiphonRegion = "",
                                        exitCountry = "",
                                        legacyExitCountryH3 = ""
                                    )
                                    val plainStep = step.copy(
                                        suppressExitCountryH3 = true,
                                        usesPsiphon = false,
                                        handshakeVia = ""
                                    )
                                    when (
                                        val plainRes = runCandidateWithTraffic(
                                            candidate = plainCandidate,
                                            attemptProfile = plainProfile,
                                            useQuickCache = useQuick,
                                            readinessTimeoutOverrideMs = candidateCapMs
                                        )
                                    ) {
                                        is SmartCandidateResult.Success -> {
                                            if (isCancelled()) {
                                                return CoreProbeOutcome.Failure(
                                                    DropReason.USER_DISCONNECTED,
                                                    "Connection cancelled",
                                                    SuggestedFixAction.NONE
                                                )
                                            }
                                            val notice = CountryFallbackPolicy.formatIranFallbackNotice(requestedCc, isPersian = isUiPersian())
                                            LogRepository.w("ExitCountry", notice)
                                            val elapsedSec = String.format(Locale.US, "%.1f", plainRes.connectElapsedMs / 1000.0)
                                            val why = SmartAutoScorer.formatDecisionReason(
                                                winner = plainCandidate,
                                                modeLabel = "sequential ${elapsedSec}s · iran fallback",
                                                score = 0.0,
                                                alternativesTried = alternativesTried
                                            )
                                            return finalizeSuccess(
                                                result = plainRes,
                                                profile = plainProfile,
                                                attemptSpec = plainStep,
                                                networkKey = networkKey,
                                                networkOperatorKey = networkOperatorKey,
                                                updatedNetworkScores = networkScores,
                                                compiledGeo = compiledGeo,
                                                smartAutoDecisionReason = why,
                                                smartAutoScore = 0.0,
                                                startOverallMs = startOverallMs,
                                                winnerSource = if (useQuick) "cached" else "scan",
                                                h3BlockedAppliedViaPsiphon = false,
                                                fallbackNotice = notice,
                                                fallbackRequestedCountry = requestedCc
                                            )
                                        }
                                        is SmartCandidateResult.Failed -> {
                                            lastError = plainRes.reason
                                            lastDropReason = plainRes.dropReason
                                            lastSuggestedFix = plainRes.suggestedFix
                                            backend.stopAll(killOrphans = true)
                                        }
                                        else -> {
                                            backend.stopAll(killOrphans = true)
                                        }
                                    }
                                }
                            }
                        }

                        if (!isCancelled() && !res.isHandshakeViaFailed && requestedExit.isNotEmpty()) {
                            val normFailedCarrier = CountryFallbackPolicy.normalizeCarrierTag(
                                step.carrierTag(candidate.protocol, candidate.route)
                            )
                            triedCountryCarriersSmart.add(normFailedCarrier)
                            val rotReason = CountryFallbackPolicy.classifyPsiphonFailureReason(
                                reason = res.reason,
                                isVerifyTrafficFailed = res.isVerifyTrafficFailed,
                                helperWasSlowInSession = slowPsiphonInSession.getAndSet(false)
                            )
                            if (rotReason != null) {
                                skipCarriersInSmartRun.add(normFailedCarrier)
                                val allTried = triedCountryCarriersSmart + skipCarriersInSmartRun
                                val nextCarrier = if (
                                    rotReason == CountryFallbackPolicy.REASON_HELPER_SLOW &&
                                    CountryFallbackPolicy.CountryCarrier.H2_PSIPHON.tag !in allTried
                                ) {
                                    CountryFallbackPolicy.CountryCarrier.H2_PSIPHON
                                } else {
                                    CountryFallbackPolicy.nextUntriedCarrier(
                                        failedCarrierTag = normFailedCarrier,
                                        triedCarriers = allTried
                                    )
                                }
                                if (nextCarrier != null) {
                                    LogRepository.i(
                                        "SmartAuto",
                                        CountryFallbackPolicy.formatCarrierRotateLog(
                                            country = requestedExit,
                                            fromCarrier = normFailedCarrier,
                                            toCarrier = nextCarrier.tag,
                                            reason = rotReason
                                        )
                                    )
                                    onRotateCountryCarrier?.invoke(nextCarrier)
                                }
                            }
                        }

                        if (!isCancelled() && !candidate.masqueOverH2 && (res.isH3NoGateway || res.isVerifyTrafficFailed)) {
                            val nowBlockMs = nowMsProvider()
                            val usedHandshakeVia = InputValidators.normalizeExitCountry(attemptProfile.effectiveExitCountry).isNotEmpty()
                            if (usedHandshakeVia) {
                                h3ViaBlockedInThisRun = true
                                var updatedBlockedMap = settings.learnedMasqueCombos
                                runCatching {
                                    settingsRepo.updateSettings { s ->
                                        updatedBlockedMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.markHandshakeViaBlocked(
                                            existing = s.learnedMasqueCombos,
                                            key = networkOperatorKey,
                                            nowMs = nowBlockMs,
                                            source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                            evidence = if (res.isVerifyTrafficFailed) "verify_traffic_failed" else "no_gateway",
                                            logTag = "SmartAuto"
                                        )
                                        s.copy(learnedMasqueCombos = updatedBlockedMap)
                                    }
                                }
                                activeLearnedCombo = updatedBlockedMap[networkOperatorKey]
                                LogRepository.w(
                                    "SmartAuto",
                                    "H3+handshake-via failed (${if (res.isVerifyTrafficFailed) "verifyTunnelTraffic" else "no_gateway"}) on $networkOperatorKey; blocking H3+handshake-via for 30m"
                                )
                            } else {
                                h3BlockedInThisRun = true
                                var updatedBlockedMap = settings.learnedMasqueCombos
                                runCatching {
                                    settingsRepo.updateSettings { s ->
                                        updatedBlockedMap = app.novavpn.core.net.diag.NetworkKnowledgeStore.markPlainH3Blocked(
                                            existing = s.learnedMasqueCombos,
                                            key = networkOperatorKey,
                                            nowMs = nowBlockMs,
                                            source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                            evidence = if (res.isVerifyTrafficFailed) "verify_traffic_failed" else "no_gateway",
                                            logTag = "SmartAuto"
                                        )
                                        s.copy(learnedMasqueCombos = updatedBlockedMap)
                                    }
                                }
                                activeLearnedCombo = updatedBlockedMap[networkOperatorKey]
                                LogRepository.w(
                                    "SmartAuto",
                                    "H3 plain failed (${if (res.isVerifyTrafficFailed) "verifyTunnelTraffic" else "no_gateway"}) on $networkOperatorKey; blocking plain H3 only (H3+handshake-via remains eligible)"
                                )

                                // M1: If QUIC probe is open and handshake-via isn't blocked, retry immediately with --handshake-via before H2/WG.
                                if (cachedProf?.quicReachable == true && hasPsiphon && !h3ViaBlockedInThisRun && !isCancelled()) {
                                    val viaCountry = LearnedComboPolicy.effectiveHandshakeViaForRetry(activeProfileForRun, activeLearnedCombo, "US")
                                    val viaStep = step.copy(handshakeVia = viaCountry, usesPsiphon = true, suppressExitCountryH3 = false)
                                    val viaProfile = attemptProfile.copy(masqueOverH2 = false, exitCountry = viaCountry, legacyExitCountryH3 = "")
                                    val viaTimeout = SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS + AetherCommandBuilder.EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS
                                    LogRepository.i("SmartAuto", "Retrying H3 with --handshake-via $viaCountry on $networkOperatorKey (QUIC open, plain H3 failed)")
                                    onProbeProgress("Retrying H3 via Psiphon ($viaCountry)…")
                                    when (
                                        val viaRes = runCandidateWithTraffic(
                                            candidate = candidate.copy(handshakeVia = viaCountry),
                                            attemptProfile = viaProfile,
                                            useQuickCache = false,
                                            readinessTimeoutOverrideMs = viaTimeout,
                                            endpointOverride = viaStep.endpointOverride
                                        )
                                    ) {
                                        is SmartCandidateResult.Success -> {
                                            if (!isCancelled()) {
                                                val elapsedSec = String.format(Locale.US, "%.1f", viaRes.connectElapsedMs / 1000.0)
                                                networkScores = SmartAutoScorer.recordSuccess(
                                                    existing = networkScores,
                                                    candidate = candidate.copy(handshakeVia = viaCountry),
                                                    connectTimeMs = viaRes.connectElapsedMs,
                                                    probeLatencyMs = viaRes.pingMs ?: 120,
                                                    nowMs = nowMs
                                                )
                                                val scoreVal = SmartAutoScorer.computeScore(
                                                    networkScores.firstOrNull { candidate.matches(it) },
                                                    nowMs
                                                )
                                                val why = SmartAutoScorer.formatDecisionReason(
                                                    winner = candidate.copy(handshakeVia = viaCountry),
                                                    modeLabel = "H3+via($viaCountry) ${elapsedSec}s",
                                                    score = scoreVal,
                                                    alternativesTried = alternativesTried
                                                )
                                                return finalizeSuccess(
                                                    result = viaRes,
                                                    profile = viaProfile,
                                                    attemptSpec = viaStep,
                                                    networkKey = networkKey,
                                                    networkOperatorKey = networkOperatorKey,
                                                    updatedNetworkScores = networkScores,
                                                    compiledGeo = compiledGeo,
                                                    smartAutoDecisionReason = why,
                                                    smartAutoScore = scoreVal,
                                                    startOverallMs = startOverallMs,
                                                    winnerSource = "h3_handshake_via",
                                                    h3BlockedAppliedViaPsiphon = true
                                                )
                                            }
                                        }
                                        is SmartCandidateResult.Failed -> {
                                            lastError = viaRes.reason
                                            lastDropReason = viaRes.dropReason
                                            lastSuggestedFix = viaRes.suggestedFix
                                            backend.stopAll(killOrphans = true)
                                            h3ViaBlockedInThisRun = true
                                            runCatching {
                                                settingsRepo.updateSettings { s ->
                                                    val map = app.novavpn.core.net.diag.NetworkKnowledgeStore.markHandshakeViaBlocked(
                                                        existing = s.learnedMasqueCombos,
                                                        key = networkOperatorKey,
                                                        nowMs = nowMsProvider(),
                                                        source = app.novavpn.core.net.diag.DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                                                        evidence = "h3_via_retry_failed",
                                                        logTag = "SmartAuto"
                                                    )
                                                    s.copy(learnedMasqueCombos = map)
                                                }
                                            }
                                        }
                                        else -> backend.stopAll(killOrphans = true)
                                    }
                                }
                            }
                        }

                        if (isExitMismatch &&
                            !retriedWithoutExitCountry &&
                            consecutiveExitMismatchFailures >= 2 &&
                            InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry).isNotEmpty()
                        ) {
                            val req = InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry)
                            retriedWithoutExitCountry = true
                            activeProfileForRun = activeProfileForRun.copy(exitCountry = "", legacyExitCountryH3 = "")
                            val retryNotice = formatExitCountryAutoFallbackNotice(req)
                            val iranNotice = CountryFallbackPolicy.formatIranFallbackNotice(req, isPersian = isUiPersian())
                            LogRepository.w(
                                "SmartAuto",
                                CountryFallbackPolicy.formatLogLine(req, CountryFallbackPolicy.Stage.IRAN, "exit_mismatch")
                            )
                            LogRepository.w("SmartAuto", retryNotice)
                            onExitCountryFallbackNotice?.invoke(retryNotice)
                            onProbeProgress(retryNotice)
                            if (!isCancelled()) {
                                delayFn(RETRY_PAUSE_MS)
                                val fbCandidate = candidate.copy(route = RouteChain.AETHER, handshakeVia = "")
                                val fbProfile = attemptProfile.copy(
                                    routeChain = RouteChain.AETHER,
                                    psiphonRegion = "",
                                    exitCountry = "",
                                    legacyExitCountryH3 = ""
                                )
                                val fbStep = step.copy(suppressExitCountryH3 = true, usesPsiphon = false, handshakeVia = "")
                                val fbRes = runCandidateWithTraffic(
                                    candidate = fbCandidate,
                                    attemptProfile = fbProfile,
                                    useQuickCache = false,
                                    readinessTimeoutOverrideMs = SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS
                                )
                                when (fbRes) {
                                    is SmartCandidateResult.Success -> {
                                        if (isCancelled()) {
                                            return CoreProbeOutcome.Failure(
                                                DropReason.USER_DISCONNECTED,
                                                "Connection cancelled",
                                                SuggestedFixAction.NONE
                                            )
                                        }
                                        val elapsedSec = String.format(Locale.US, "%.1f", fbRes.connectElapsedMs / 1000.0)
                                        networkScores = SmartAutoScorer.recordSuccess(
                                            existing = networkScores,
                                            candidate = fbCandidate,
                                            connectTimeMs = fbRes.connectElapsedMs,
                                            probeLatencyMs = fbRes.pingMs ?: 120,
                                            nowMs = nowMs
                                        )
                                        val scoreVal = SmartAutoScorer.computeScore(
                                            networkScores.firstOrNull { fbCandidate.matches(it) },
                                            nowMs
                                        )
                                        val why = SmartAutoScorer.formatDecisionReason(
                                            winner = fbCandidate,
                                            modeLabel = "sequential ${elapsedSec}s · iran fallback",
                                            score = scoreVal,
                                            alternativesTried = alternativesTried
                                        )
                                        return finalizeSuccess(
                                            result = fbRes,
                                            profile = fbProfile,
                                            attemptSpec = fbStep,
                                            networkKey = networkKey,
                                            networkOperatorKey = networkOperatorKey,
                                            updatedNetworkScores = networkScores,
                                            compiledGeo = compiledGeo,
                                            smartAutoDecisionReason = why,
                                            smartAutoScore = scoreVal,
                                            startOverallMs = startOverallMs,
                                            winnerSource = "scan",
                                            fallbackNotice = iranNotice,
                                            fallbackRequestedCountry = req
                                        )
                                    }
                                    is SmartCandidateResult.MissingBinary -> {
                                        return CoreProbeOutcome.Failure(
                                            dropReason = DropReason.MISSING_BINARY,
                                            errorMessage = "Native binary missing: ${fbRes.binaryName} (${fbRes.expectedPath}).",
                                            suggestedFix = SuggestedFixAction.NONE
                                        )
                                    }
                                    is SmartCandidateResult.Failed -> {
                                        lastError = fbRes.reason
                                        lastDropReason = fbRes.dropReason
                                        lastSuggestedFix = fbRes.suggestedFix
                                        backend.stopAll(killOrphans = true)
                                    }
                                    is SmartCandidateResult.PortConflict -> {
                                        backend.stopAll(killOrphans = true)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (candidateFailed) {
                alternativesTried += if (exitCountryNotApplied) {
                    "${candidate.label} (exit country not applied)"
                } else {
                    "${candidate.label} (failed)"
                }
                if (!isCancelled() && isNetworkOnline()) {
                    networkScores = SmartAutoScorer.recordFailure(networkScores, candidate, nowMs)
                    if (candidate.protocol == AetherProtocol.WIREGUARD || candidate.protocol == AetherProtocol.WARP_IN_WARP) {
                        LearnedComboPolicy.markWgFailedInSession(networkOperatorKey, nowMsProvider())
                    }
                    if (activeVerifiedProfile != null && context != null &&
                        candidate.route == activeVerifiedProfile.chain &&
                        candidate.protocol == activeVerifiedProfile.protocol &&
                        candidate.masqueOverH2 == activeVerifiedProfile.masqueOverH2
                    ) {
                        app.novavpn.core.net.diag.VerifiedNetworkProfileStore.markNeedsReverify(context, verifiedScopeKey)
                    }
                    if (learnedCombo != null && MasqueFallbackLadder.usesMasqueLadder(candidate.route, candidate.protocol)) {
                        val learnedSpec = MasqueAttemptSpec(learnedCombo.sni, learnedCombo.masqueOverH2, learnedCombo.ipVersion)
                        if (step.matchesCombo(learnedSpec)) {
                            val scopedFailKey = app.novavpn.core.net.diag.NetworkKnowledgeStore.learnedComboKey(
                                key = networkOperatorKey,
                                requestedCountry = CountryFallbackPolicy.normalizeRequestedCountry(attemptProfile.effectiveExitCountry)
                            )
                            runCatching {
                                settingsRepo.updateSettings { s ->
                                    s.copy(
                                        learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordFailure(
                                            existing = s.learnedMasqueCombos,
                                            key = scopedFailKey,
                                            failedSpec = step
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                if (!isCancelled()) {
                    delayFn(RETRY_PAUSE_MS)
                }
            }
            return null
        }

        while (true) {
            val primaryIpVersion = initialAttemptSpec?.ipVersion?.takeIf { it == MasqueIpVersion.V4 || allowIpv6DataPlane }
                ?: usableLearnedForSmartAuto?.ipVersion?.takeIf { it == MasqueIpVersion.V4 || allowIpv6DataPlane }
                ?: MasqueFallbackLadder.baseIpVersion(activeProfileForRun).takeIf { it == MasqueIpVersion.V4 || allowIpv6DataPlane }
                ?: MasqueIpVersion.V4
            val requestedExitNorm = InputValidators.normalizeExitCountry(activeProfileForRun.effectiveExitCountry)
            val hasRequestedCountry = MasqueFallbackLadder.isTwoLetterCountryCode(requestedExitNorm)
            val pass1Steps = ranked.map { cand ->
                val isMasque = MasqueFallbackLadder.usesMasqueLadder(cand.route, cand.protocol)
                val stepUsesPsiphon = cand.route == RouteChain.AETHER_PSIPHON ||
                    (isMasque && cand.masqueOverH2 && hasRequestedCountry && hasPsiphon)
                val stepOpener = if (isMasque && !cand.masqueOverH2 && activeProfileForRun.opener.isBlank()) {
                    operatorPreset.preferredH3Openers.firstOrNull().orEmpty()
                } else {
                    ""
                }
                val baseStep = MasqueAttemptSpec(
                    sni = if (isMasque) primarySni else activeProfileForRun.masqueSni.trim(),
                    masqueOverH2 = cand.masqueOverH2,
                    ipVersion = if (isMasque) primaryIpVersion else MasqueFallbackLadder.baseIpVersion(activeProfileForRun),
                    useFreshScan = forceFreshAll,
                    usesPsiphon = stepUsesPsiphon || (!cand.masqueOverH2 && cand.handshakeVia.isNotBlank()),
                    opener = stepOpener,
                    handshakeVia = if (!cand.masqueOverH2) cand.handshakeVia else ""
                )
                val isH3ExitUnstable = isMasque && !cand.masqueOverH2 && cand.handshakeVia.isBlank() && requestedExitNorm.isNotEmpty() &&
                    LearnedComboPolicy.isComboUnstable(
                        unstableStats = activeLearnedCombo?.unstableComboStats.orEmpty(),
                        networkOperatorKey = networkOperatorKey,
                        carrier = baseStep.carrierTag(cand.protocol, cand.route),
                        sni = baseStep.sni,
                        exitCountry = requestedExitNorm,
                        nowMs = nowMs
                    )
                val step = if (isH3ExitUnstable) baseStep.copy(suppressExitCountryH3 = true) else baseStep
                val candProf = if (isMasque) {
                    step.applyToProfile(activeProfileForRun.copy(aetherProtocol = cand.protocol, tlsFragment = cand.tlsFragment))
                } else {
                    activeProfileForRun.copy(aetherProtocol = cand.protocol, masqueOverH2 = cand.masqueOverH2, tlsFragment = cand.tlsFragment)
                }
                Triple(cand, candProf, step)
            }

            val masqueH2Cand = ranked.firstOrNull { MasqueFallbackLadder.usesMasqueLadder(it.route, it.protocol) && it.masqueOverH2 }
            val masqueH3Cand = ranked.firstOrNull { MasqueFallbackLadder.usesMasqueLadder(it.route, it.protocol) && !it.masqueOverH2 }
            val extraLadderSteps = buildList {
                // On MCI: try remaining H3 openers/SNIs, then H2 IPv6 (www.chess.com) if global IPv6 exists, then H2 IPv4
                if (!h3BlockedInThisRun) {
                    masqueH3Cand?.let { cand ->
                        val h3UsesPsiphon = cand.route == RouteChain.AETHER_PSIPHON || (hasRequestedCountry && hasPsiphon && cand.handshakeVia.isBlank())
                        val h3Via = if (hasRequestedCountry && cand.route == RouteChain.AETHER && cand.handshakeVia.isNotBlank()) cand.handshakeVia else ""
                        val h3Openers = if (activeProfileForRun.opener.isBlank()) {
                            operatorPreset.preferredH3Openers.ifEmpty { listOf("") }
                        } else {
                            listOf(activeProfileForRun.opener.trim())
                        }
                        if (h3Openers.size > 1) {
                            h3Openers.drop(1).forEach { altOpener ->
                                val step = MasqueAttemptSpec(
                                    sni = primarySni,
                                    masqueOverH2 = false,
                                    ipVersion = MasqueIpVersion.V4,
                                    useFreshScan = forceFreshAll,
                                    usesPsiphon = h3UsesPsiphon || h3Via.isNotBlank(),
                                    opener = altOpener,
                                    handshakeVia = h3Via
                                )
                                add(Triple(cand, step.applyToProfile(activeProfileForRun.copy(aetherProtocol = cand.protocol, tlsFragment = cand.tlsFragment)), step))
                            }
                        }
                        extraFallbackSnis.forEach { sni ->
                            h3Openers.forEach { op ->
                                val step = MasqueAttemptSpec(
                                    sni = sni,
                                    masqueOverH2 = false,
                                    ipVersion = MasqueIpVersion.V4,
                                    useFreshScan = forceFreshAll,
                                    usesPsiphon = h3UsesPsiphon || h3Via.isNotBlank(),
                                    opener = op,
                                    handshakeVia = h3Via
                                )
                                add(Triple(cand, step.applyToProfile(activeProfileForRun.copy(aetherProtocol = cand.protocol, tlsFragment = cand.tlsFragment)), step))
                            }
                        }
                    }
                }
                // Always try all H2 IPv4 SNIs before any IPv6 attempt
                masqueH2Cand?.let { cand ->
                    val h2UsesPsiphon = cand.route == RouteChain.AETHER_PSIPHON || (hasRequestedCountry && hasPsiphon)
                    extraFallbackSnis.forEach { sni ->
                        val step = MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = true,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = forceFreshAll,
                            usesPsiphon = h2UsesPsiphon
                        )
                        add(Triple(cand, step.applyToProfile(activeProfileForRun.copy(aetherProtocol = cand.protocol, tlsFragment = cand.tlsFragment)), step))
                    }
                }
                // Only try IPv6 after all IPv4 options fail AND NetProfile verified v6 data-plane reachability
                if (operatorId == app.novavpn.domain.model.OperatorId.MCI && allowIpv6DataPlane && masqueH2Cand != null) {
                    val v6UsesPsiphon = masqueH2Cand.route == RouteChain.AETHER_PSIPHON || (hasRequestedCountry && hasPsiphon)
                    val v6Sni = operatorPreset.ipv6PreferredSni ?: "www.chess.com"
                    val v6Step = MasqueAttemptSpec(
                        sni = v6Sni,
                        masqueOverH2 = true,
                        ipVersion = MasqueIpVersion.V6,
                        useFreshScan = forceFreshAll,
                        usesPsiphon = v6UsesPsiphon
                    )
                    add(Triple(masqueH2Cand, v6Step.applyToProfile(activeProfileForRun.copy(aetherProtocol = masqueH2Cand.protocol, tlsFragment = masqueH2Cand.tlsFragment)), v6Step))
                }
                if (operatorId != app.novavpn.domain.model.OperatorId.MCI && allowIpv6DataPlane && masqueH2Cand != null) {
                    val v6UsesPsiphon = masqueH2Cand.route == RouteChain.AETHER_PSIPHON || (hasRequestedCountry && hasPsiphon)
                    listOf(MasqueIpVersion.DUAL, MasqueIpVersion.V6).forEach { ipVer ->
                        val step = MasqueAttemptSpec(
                            sni = activeProfileForRun.masqueSni.trim(),
                            masqueOverH2 = true,
                            ipVersion = ipVer,
                            useFreshScan = forceFreshAll,
                            usesPsiphon = v6UsesPsiphon
                        )
                        add(Triple(masqueH2Cand, step.applyToProfile(activeProfileForRun.copy(aetherProtocol = masqueH2Cand.protocol, tlsFragment = masqueH2Cand.tlsFragment)), step))
                    }
                }
            }

            var initialStepPrepended: Triple<SmartAutoCandidate, VpnProfile, MasqueAttemptSpec>? = null
            if (!forceFreshAll || initialAttemptSpec != null) {
                initialAttemptSpec?.let { initSpec ->
                    val targetRoute = if (initSpec.usesPsiphon) RouteChain.AETHER_PSIPHON else RouteChain.AETHER
                    val matchingCand = ranked.firstOrNull {
                        it.route == targetRoute &&
                            it.masqueOverH2 == initSpec.masqueOverH2 &&
                            (initSpec.protocolOverride == null || it.protocol == initSpec.protocolOverride)
                    } ?: SmartAutoCandidate(
                        route = targetRoute,
                        protocol = initSpec.protocolOverride ?: activeProfileForRun.aetherProtocol,
                        masqueOverH2 = initSpec.masqueOverH2,
                        tlsFragment = activeProfileForRun.tlsFragment
                    )
                    val resolvedStep = if (initSpec.sni.isBlank()) {
                        initSpec.copy(sni = primarySni)
                    } else {
                        initSpec
                    }
                    val initProf = resolvedStep.applyToProfile(
                        activeProfileForRun.copy(aetherProtocol = matchingCand.protocol, tlsFragment = matchingCand.tlsFragment)
                    )
                    initialStepPrepended = Triple(matchingCand, initProf, resolvedStep)
                }
            }
            if (initialStepPrepended == null && smartManualIgnoresMark && !forceFreshAll) {
                val h3Entry = pass1Steps.firstOrNull { (c, _, _) ->
                    MasqueFallbackLadder.usesMasqueLadder(c.route, c.protocol) && !c.masqueOverH2
                }
                if (h3Entry != null) {
                    initialStepPrepended = h3Entry
                } else {
                    val h3Cand = SmartAutoCandidate(
                        route = RouteChain.AETHER,
                        protocol = AetherProtocol.MASQUE,
                        masqueOverH2 = false,
                        tlsFragment = activeProfileForRun.tlsFragment
                    )
                    val h3Step = MasqueAttemptSpec(
                        sni = primarySni,
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = true
                    )
                    val h3Prof = h3Step.applyToProfile(
                        activeProfileForRun.copy(
                            routeChain = RouteChain.AETHER,
                            aetherProtocol = AetherProtocol.MASQUE,
                            masqueOverH2 = false
                        )
                    )
                    initialStepPrepended = Triple(h3Cand, h3Prof, h3Step)
                }
            }

            val rawAllAttempts = buildList {
                initialStepPrepended?.let { add(it) }
                pass1Steps.forEach { entry ->
                    if (initialStepPrepended == null ||
                        entry.first != initialStepPrepended!!.first ||
                        !entry.third.matchesCombo(initialStepPrepended!!.third)
                    ) {
                        add(entry)
                    }
                }
                addAll(extraLadderSteps)
            }
            val normSmartPref = preferredFirstCarrier?.let { CountryFallbackPolicy.normalizeCarrierTag(it) }.orEmpty()
            val allAttempts = if (initialStepPrepended == null && normSmartPref.isNotEmpty() && hasRequestedCountry) {
                val (prefList, otherList) = rawAllAttempts.partition { (cand, _, step) ->
                    CountryFallbackPolicy.normalizeCarrierTag(step.carrierTag(cand.protocol, cand.route)) == normSmartPref
                }
                if (prefList.isNotEmpty()) prefList + otherList else rawAllAttempts
            } else {
                rawAllAttempts
            }
            val totalPlanned = allAttempts.size.coerceAtLeast(1).coerceAtMost(MAX_ATTEMPTS_WITHOUT_PROGRESS)
            val remainingSmartAttempts = allAttempts.toMutableList()
            var smartIdx = -1
            while (remainingSmartAttempts.isNotEmpty()) {
                val entry = remainingSmartAttempts.removeAt(0)
                smartIdx++
                val (cand, candProf, step) = entry
                if (hasRequestedCountry && MasqueFallbackLadder.usesMasqueLadder(cand.route, cand.protocol)) {
                    val normEntryCarrier = CountryFallbackPolicy.normalizeCarrierTag(step.carrierTag(cand.protocol, cand.route))
                    if (normEntryCarrier in skipCarriersInSmartRun) {
                        continue
                    }
                }
                val elapsedSmartMs = (elapsedMsProvider() - smartLadderStartMs).coerceAtLeast(0L)
                val effectiveSmartDurationCapMs = if (hasRequestedCountry) COUNTRY_REQUEST_LADDER_CAP_MS else MAX_LADDER_DURATION_MS
                if (!hadBeenConnectedOnce &&
                    (attemptsWithoutProgress >= MAX_ATTEMPTS_WITHOUT_PROGRESS || elapsedSmartMs >= effectiveSmartDurationCapMs)
                ) {
                    val capMsg = "SmartAuto stopped after $attemptsWithoutProgress attempts (${elapsedSmartMs / 1000}s); run auto-diagnostics"
                    LogRepository.w("SmartAuto", capMsg)
                    return CoreProbeOutcome.Failure(
                        dropReason = DropReason.CONNECT_TIMEOUT,
                        errorMessage = capMsg,
                        suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                    )
                }
                val isForcedInitial = smartIdx == 0 && (initialStepPrepended != null || smartManualIgnoresMark)
                val isPlainH3Step = MasqueFallbackLadder.usesMasqueLadder(cand.route, cand.protocol) &&
                    !cand.masqueOverH2 && step.handshakeVia.isBlank()
                val isViaH3Step = MasqueFallbackLadder.usesMasqueLadder(cand.route, cand.protocol) &&
                    !cand.masqueOverH2 && step.handshakeVia.isNotBlank()
                if (!isForcedInitial && ((isPlainH3Step && h3BlockedInThisRun) || (isViaH3Step && h3ViaBlockedInThisRun))) {
                    continue
                }
                val outcome = runCandidateAttempt(cand, candProf, step, smartIdx + 1, totalPlanned) { nextCarrier ->
                    val (matching, others) = remainingSmartAttempts.partition { (c, _, s) ->
                        CountryFallbackPolicy.normalizeCarrierTag(s.carrierTag(c.protocol, c.route)) == nextCarrier.tag
                    }
                    remainingSmartAttempts.clear()
                    if (matching.isNotEmpty()) {
                        remainingSmartAttempts.addAll(matching)
                        remainingSmartAttempts.addAll(others)
                    } else if (hasRequestedCountry) {
                        val synSpec = specForCountryCarrier(
                            carrier = nextCarrier,
                            sni = primarySni,
                            ipVersion = MasqueIpVersion.V4,
                            requestedCountry = requestedExitNorm
                        )
                        val synRoute = if (synSpec.usesPsiphon && synSpec.handshakeVia.isBlank()) RouteChain.AETHER_PSIPHON else RouteChain.AETHER
                        val synCand = SmartAutoCandidate(
                            route = synRoute,
                            protocol = AetherProtocol.MASQUE,
                            masqueOverH2 = synSpec.masqueOverH2,
                            tlsFragment = activeProfileForRun.tlsFragment,
                            handshakeVia = synSpec.handshakeVia
                        )
                        val synProf = synSpec.applyToProfile(activeProfileForRun.copy(aetherProtocol = synCand.protocol))
                        remainingSmartAttempts.add(Triple(synCand, synProf, synSpec))
                        remainingSmartAttempts.addAll(others)
                    } else {
                        remainingSmartAttempts.addAll(others)
                    }
                }
                if (outcome != null) return outcome
            }

            if (isCancelled()) {
                return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
            }

            if (!hadBeenConnectedOnce && !didSmartFullResetRetry &&
                LearnedComboPolicy.recordFullLadderFailure(networkOperatorKey)
            ) {
                didSmartFullResetRetry = true
                h3BlockedInThisRun = false
                activeLearnedCombo = null
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearKey(
                                existing = s.learnedMasqueCombos,
                                key = networkOperatorKey,
                                reason = app.novavpn.core.net.diag.NetworkKnowledgeStore.REASON_SELF_HEAL,
                                logTag = "SmartAuto"
                            )
                        )
                    }
                }
                forceFreshAll = true
                continue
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
        attemptSpec: MasqueAttemptSpec,
        networkKey: String,
        networkOperatorKey: String,
        updatedNetworkScores: List<SmartAutoRouteScore>,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        smartAutoDecisionReason: String,
        smartAutoScore: Double,
        startOverallMs: Long,
        winnerSource: String,
        h3BlockedAppliedViaPsiphon: Boolean = false,
        fallbackNotice: String? = null,
        fallbackRequestedCountry: String? = null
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
        val isMasque = MasqueFallbackLadder.usesMasqueLadder(result.route, candidateProfile.aetherProtocol)

        val simSubId = context?.let { NetworkProfiler.readActiveDataSimSubId(it) }
        val activeTransport = context?.let { NetworkProfiler.readActiveTransportLabel(it) }.orEmpty()
        var latestSettings = AppSettings()
        val reqExitCheck = fallbackRequestedCountry?.takeIf { it.isNotBlank() }
            ?: CountryFallbackPolicy.normalizeRequestedCountry(candidateProfile.effectiveExitCountry)
        val actualExitCheck = result.detectedExitCountry?.trim()?.uppercase().orEmpty()
        val exitMatchesOrUnrequested = CountryFallbackPolicy.shouldAllowSaveForRequestedCountry(
            requestedCountry = reqExitCheck,
            actualExitCountry = actualExitCheck
        )
        runCatching {
            settingsRepo.updateSettings { s ->
                val nextCombos = if (isMasque && exitMatchesOrUnrequested) {
                    val savedVia = if (!attemptSpec.masqueOverH2) {
                        InputValidators.normalizeExitCountry(attemptSpec.handshakeVia.ifBlank { candidateProfile.effectiveExitCountry })
                    } else {
                        ""
                    }
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordSuccess(
                        existing = s.learnedMasqueCombos,
                        key = networkOperatorKey,
                        spec = attemptSpec.copy(handshakeVia = savedVia),
                        nowMs = nowEpochMs,
                        simSubId = simSubId,
                        transport = activeTransport,
                        logTag = "SmartAuto",
                        requestedCountry = reqExitCheck
                    )
                } else {
                    if (isMasque && !exitMatchesOrUnrequested) {
                        LogRepository.w(
                            "ExitCountry",
                            "Skipping SmartAuto learned save due to exit mismatch: requested=$reqExitCheck actual=$actualExitCheck"
                        )
                    }
                    s.learnedMasqueCombos
                }
                if (candidateProfile.masqueOverH2) {
                    LearnedComboPolicy.clearH2Suspicious(networkOperatorKey, attemptSpec.ipVersion)
                }
                if (candidateProfile.aetherProtocol == AetherProtocol.WIREGUARD ||
                    candidateProfile.aetherProtocol == AetherProtocol.WARP_IN_WARP
                ) {
                    LearnedComboPolicy.clearWgFailuresInSession(networkOperatorKey)
                    LearnedComboPolicy.clearWgSuspicious(networkOperatorKey)
                }
                val lastGoodKey = LastGoodConnectionPolicy.networkKey(networkOperatorKey, activeTransport, reqExitCheck)
                val nextLastGood = if (exitMatchesOrUnrequested) {
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.recordLastGoodSuccess(
                        existing = s.lastGoodConnections,
                        key = lastGoodKey,
                        entry = LastGoodConnectionPolicy.buildEntry(
                            route = result.route,
                            profile = candidateProfile,
                            attemptSpec = attemptSpec,
                            gatewayEndpoint = activeEp,
                            nowMs = nowEpochMs
                        ),
                        nowMs = nowEpochMs
                    )
                } else {
                    LogRepository.w(
                        "ExitCountry",
                        "Skipping LastGoodConnection save due to mismatch: requested=$reqExitCheck actual=$actualExitCheck"
                    )
                    s.lastGoodConnections
                }
                s.copy(
                    learnedMasqueCombos = nextCombos,
                    lastGoodConnections = nextLastGood,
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
        if (isMasque) {
            val smartSuccessCarrier = attemptSpec.carrierTag(candidateProfile.aetherProtocol, result.route)
            val smartSuccessCc = actualExitCheck.ifEmpty {
                if (!fallbackRequestedCountry.isNullOrBlank()) "IR" else reqExitCheck
            }
            app.novavpn.core.net.diag.NetworkKnowledgeStore.recordCarrierNetworkSuccess(
                networkKey = networkOperatorKey,
                country = smartSuccessCc,
                carrier = smartSuccessCarrier,
                nowMs = nowEpochMs
            )
            if (exitMatchesOrUnrequested) {
                AutoSelectPolicy.recordCandidateOutcome(
                    key = AutoSelectPolicy.CandidateKey(
                        networkKey = networkOperatorKey,
                        requestedCountry = reqExitCheck,
                        carrier = smartSuccessCarrier,
                        sni = attemptSpec.sni.ifEmpty { "default" },
                        handshakeVia = attemptSpec.handshakeVia,
                        ipVersion = attemptSpec.ipVersion.logTag,
                        variant = listOfNotNull(
                            attemptSpec.opener.takeIf { it.isNotBlank() },
                            attemptSpec.protocolOverride?.name,
                            if (attemptSpec.suppressExitCountryH3) "noexit" else null
                        ).joinToString(",")
                    ),
                    ok = true,
                    durationMs = result.connectElapsedMs,
                    nowMs = nowEpochMs
                )
                val viaLog = if (!attemptSpec.masqueOverH2) {
                    InputValidators.normalizeExitCountry(attemptSpec.handshakeVia.ifBlank { candidateProfile.effectiveExitCountry }).ifBlank { "none" }
                } else "none"
                LogRepository.i(
                    "SmartAuto",
                    "learned: sni=${attemptSpec.sni.ifEmpty { "default" }} carrier=$smartSuccessCarrier handshakeVia=$viaLog ip=${attemptSpec.ipVersion.logTag} net=$networkOperatorKey country=${reqExitCheck.ifEmpty { "NONE" }}"
                )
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

        val smartPsiphonSlow = app.novavpn.core.process.PsiphonHealthTracker.isSlow(networkOperatorKey, reqExitCheck) ||
            app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonSlow(networkOperatorKey, reqExitCheck, nowEpochMs)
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
            winnerLabel = "${result.route.name}/$carrierDesc/$winnerSource",
            sessionProfile = candidateProfile,
            sessionAttemptSpec = attemptSpec,
            h3BlockedAppliedViaPsiphon = h3BlockedAppliedViaPsiphon,
            activeMasqueOverH2 = candidateProfile.masqueOverH2,
            detectedEndpoint = result.detectedEndpoint,
            detectedExitCountry = result.detectedExitCountry?.takeIf { it.isNotBlank() }
                ?: if (!fallbackRequestedCountry.isNullOrBlank()) "IR" else null,
            exitCountryFallbackNotice = fallbackNotice,
            exitCountryFallbackRequested = fallbackRequestedCountry,
            psiphonSlow = smartPsiphonSlow
        )
    }

    private suspend fun startAndAwaitFirefoxCore(
        coreManager: CoreProcessManager,
        ctx: Context,
        settings: AppSettings,
        profile: VpnProfile,
        fxSettings: FirefoxSettings,
        bindHost: String,
        requestedSocksPort: Int,
        requestedHttpPort: Int?,
        upstream: String?,
        candidate: SmartAutoCandidate,
        route: RouteChain,
        usedAttemptPorts: MutableSet<Int>,
        workDir: File,
        nativeDir: File,
        stopExistingFirst: Boolean,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        attemptStartMs: Long,
        detectedEndpoint: String?
    ): SmartCandidateResult {
        Fx.prepareForSession()
        if (stopExistingFirst) {
            coreManager.stopAll(killOrphans = true)
        }
        var effectivePort = requestedSocksPort
        val fixedProxyPort = settings.vpnMode == VpnMode.PROXY_ONLY && settings.customPortsFixed
        if (!Fx.waitUntilPortFree(bindHost, effectivePort, 3_000L)) {
            if (fixedProxyPort) {
                Fx.clearSessionAndRelease()
                if (!stopExistingFirst) coreManager.stopAll(killOrphans = true)
                return SmartCandidateResult.PortConflict(effectivePort)
            }
            effectivePort = Fx.resolveDedicatedSessionPort(
                appSocksPort = settings.localSocksPort,
                appHttpPort = settings.localHttpPort,
                excluded = usedAttemptPorts + effectivePort
            )
            usedAttemptPorts += effectivePort
            if (!Fx.waitUntilPortFree(bindHost, effectivePort, 3_000L)) {
                Fx.clearSessionAndRelease()
                if (!stopExistingFirst) coreManager.stopAll(killOrphans = true)
                return SmartCandidateResult.PortConflict(effectivePort)
            }
        }
        val effectiveHttpPort = if (requestedHttpPort != null) effectivePort else null
        val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
        val fx = FirefoxCore(ctx) { code ->
            coreManager.notifyExternalUnexpectedExit(code, "libfxcore.so")
        }
        val dataDir = Fx.dataDir(ctx).apply { mkdirs() }
        val useCoreTun = settings.vpnMode != VpnMode.PROXY_ONLY
        val fxArgs = FirefoxCore.buildArgs(
            nativeLibDir = nativeDir.absolutePath,
            dataDir = dataDir,
            listenAddress = "$bindHost:$effectivePort",
            settings = fxSettings,
            off = false,
            upstream = upstream,
            useTun = useCoreTun,
            tunMtu = profile.mtu
        )
        val pollTrace = mutableListOf<String>()

        fun logFailureDiagnostics(finalReason: String) {
            val redactedArgs = fxArgs.drop(1).joinToString(" ") { InputValidators.redactSensitiveForLog(it) }
            val aetherVer = if (upstream != null) app.novavpn.core.process.AetherCoreAdapter.displayVersion() else "direct"
            val traceStr = if (pollTrace.isEmpty()) "none" else pollTrace.takeLast(12).joinToString(" -> ")
            LogRepository.w(
                "FirefoxStart",
                "Connect failed: reason=$finalReason | mode=${fxSettings.mode}, country=${fxSettings.country.ifBlank { "auto" }}, " +
                    "transport=${fxSettings.transport}, ipVersion=${fxSettings.ipVersion}, viaAether=${fxSettings.viaAether}, " +
                    "useTun=$useCoreTun, aether=$aetherVer, args=[$redactedArgs], pollTrace=[$traceStr]"
            )
        }

        // Direct attempt with Aether fallback uses a 25s cap so chained fallback happens promptly.
        val readinessTimeoutMs = if (upstream == null && fxSettings.fxFallback) {
            app.novavpn.core.firefox.FirefoxVpnConfig.DIRECT_ATTEMPT_CAP_MS
        } else {
            AetherCommandBuilder.FIREFOX_READINESS_TIMEOUT_MS
        }

        try {
            fx.start(
                fxSettings = fxSettings,
                off = false,
                upstream = upstream,
                listenAddress = "$bindHost:$effectivePort",
                useTun = useCoreTun,
                tunMtu = profile.mtu
            )
            Fx.registerSession(fx)
            coreManager.attachExternalHandle(fx)
            val initCm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            val initCaps = ConnectivityHelper.underlyingNetworkCapabilities(initCm)
            if (initCaps == null || !ConnectivityHelper.isNotSuspended(initCaps)) {
                fx.sendControl("NET 0")
            }

            val fxBackoffsMs = longArrayOf(3_000L, 6_000L, 12_000L)
            var currentFx = fx
            var retryIdx = 0
            while (true) {
                if (!currentFx.awaitApi(minOf(20_000L, readinessTimeoutMs))) {
                    logFailureDiagnostics("awaitApi timed out or exited")
                    Fx.clearSessionAndRelease()
                    coreManager.stopAll(killOrphans = true)
                    return SmartCandidateResult.Failed(candidate, ctx.getString(R.string.fx_core_failed))
                }

                onProbeProgress(FirefoxCore.stageProgressMessage(ctx, null, upstream != null))
                val apiReadyAtMs = elapsedMsProvider()
                val deadline = apiReadyAtMs + readinessTimeoutMs
                var lastStageLabel = ""
                var needsBackoffRestart = false
                while (elapsedMsProvider() < deadline) {
                    if (isCancelled()) {
                        Fx.clearSessionAndRelease()
                        coreManager.stopAll(killOrphans = true)
                        return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED, SuggestedFixAction.NONE)
                    }
                    if (!currentFx.alive || currentFx.proxyOffAgainDetected) {
                        if (retryIdx < fxBackoffsMs.size) {
                            needsBackoffRestart = true
                            break
                        }
                        logFailureDiagnostics(
                            if (currentFx.proxyOffAgainDetected) "proxy is off again after ${fxBackoffsMs.size} retries"
                            else "libfxcore exited during startup"
                        )
                        Fx.clearSessionAndRelease()
                        coreManager.stopAll(killOrphans = true)
                        return SmartCandidateResult.Failed(candidate, ctx.getString(R.string.fx_core_failed))
                    }
                    val snap = currentFx.statusSnapshot()
                    if (snap != null) {
                        val traceItem = "${snap.phase}/${snap.stateCode.ifBlank { "-" }}/exit=${snap.exitCountry.ifBlank { "-" }}"
                        if (pollTrace.lastOrNull() != traceItem) {
                            pollTrace += traceItem
                        }
                        val stageLabel = FirefoxCore.stageProgressMessage(ctx, snap, upstream != null)
                        if (stageLabel != lastStageLabel) {
                            lastStageLabel = stageLabel
                            onProbeProgress(stageLabel)
                        }
                        val fatalMsg = FirefoxCore.fatalStatusMessage(ctx, snap)
                        if (fatalMsg != null) {
                            LogRepository.w(
                                "FirefoxStart",
                                "Fatal Firefox /status code=${snap.stateCode.ifBlank { snap.connectFailure }}: $fatalMsg"
                            )
                            logFailureDiagnostics("fatal status: ${snap.stateCode}/${snap.connectFailure}")
                            Fx.clearSessionAndRelease()
                            coreManager.stopAll(killOrphans = true)
                            return SmartCandidateResult.Failed(
                                candidate = candidate,
                                reason = fatalMsg,
                                dropReason = DropReason.INVALID_CONFIG,
                                suggestedFix = SuggestedFixAction.NONE
                            )
                        }
                        // Ready signal = /status (phase=running && !connect_pending && proxy!=null) AND SOCKS port open.
                        // In VPN mode, also await FXCORE_TUN (core-owned tun2socks.yml) and request DIRECT_APPS.
                        if (snap.isReadyForConnect &&
                            CoreProcessManager.isTcpPortAccepting(probeHost, effectivePort)
                        ) {
                            var extTunPath: String? = null
                            var extTunMtu = profile.mtu
                            var fxDirectApps: List<String> = emptyList()
                            if (useCoreTun) {
                                val tunAwaitStart = elapsedMsProvider()
                                val tunCfg = currentFx.awaitTunConfig(10_000L)
                                if (tunCfg == null) {
                                    LogRepository.w(
                                        "FirefoxTun",
                                        "FXCORE_TUN not received within 10s (elapsed=${elapsedMsProvider() - tunAwaitStart}ms)"
                                    )
                                    Fx.clearSessionAndRelease()
                                    coreManager.stopAll(killOrphans = true)
                                    return SmartCandidateResult.Failed(
                                        candidate,
                                        ctx.getString(R.string.fx_core_failed),
                                        DropReason.TUN_START_FAILED
                                    )
                                }
                                extTunPath = tunCfg.configPath
                                extTunMtu = tunCfg.mtu
                                fxDirectApps = currentFx.requestDirectApps(1_500L)
                                LogRepository.i(
                                    "FirefoxTun",
                                    "Core TUN config ready mtu=$extTunMtu directApps=${fxDirectApps.size} elapsed=${elapsedMsProvider() - tunAwaitStart}ms"
                                )
                            }
                            val elapsed = (elapsedMsProvider() - attemptStartMs).coerceAtLeast(1L)
                            LogRepository.i(
                                "FirefoxStart",
                                "Firefox ready (${route.name}, upstream=${upstream ?: "direct"}, useTun=$useCoreTun) in ${elapsed}ms"
                            )
                            fxWarmupJob?.cancel()
                            fxWarmupJob = warmupScope.launch {
                                runCatching {
                                    currentFx.accounts()?.let { list ->
                                        FxUsage.record(ctx, list, fxSettings.alertPercent, fxSettings.alertPercent > 0)
                                    }
                                }
                                if (fxSettings.mode == FirefoxSettings.MODE_FAST) {
                                    runCatching {
                                        currentFx.locations().first?.let { locs ->
                                            app.novavpn.core.firefox.FxLocationCache.save(ctx, locs)
                                        }
                                    }
                                }
                            }
                            val plan = BuiltLaunchPlan(
                                effectiveRoute = route,
                                stages = listOf(
                                    app.novavpn.core.process.LaunchStage(
                                        adapter = app.novavpn.core.process.AetherCoreAdapter,
                                        args = fxArgs,
                                        preflightBinaries = listOf(File(nativeDir, "libfxcore.so")),
                                        readinessTimeoutMs = readinessTimeoutMs,
                                        readinessStrategy = app.novavpn.core.process.ReadinessStrategy.FIREFOX
                                    )
                                ),
                                finalSocksPort = effectivePort,
                                finalHttpPort = effectiveHttpPort,
                                internalChainPort = FirefoxCore.parseUpstreamPort(upstream),
                                sessionAuth = null,
                                generatedConfigFiles = emptyList(),
                                workDir = workDir,
                                externalHevConfigPath = extTunPath,
                                externalHevMtu = extTunMtu,
                                firefoxDirectApps = fxDirectApps
                            )
                            return SmartCandidateResult.Success(
                                candidate = candidate,
                                route = route,
                                plan = plan,
                                socksPort = effectivePort,
                                httpPort = effectiveHttpPort,
                                auth = null,
                                detectedEndpoint = detectedEndpoint,
                                connectElapsedMs = elapsed,
                                pingMs = null,
                                usedSavedEndpoint = false,
                                usedQuickCache = false,
                                effectiveProfile = profile
                            )
                        }
                    }
                    delayFn(250L)
                }

                if (needsBackoffRestart) {
                    val waitMs = fxBackoffsMs[retryIdx++]
                    LogRepository.w(
                        "FirefoxStart",
                        "fxcore reported 'proxy is off again'; restarting only fxcore in ${waitMs / 1000}s (attempt $retryIdx/${fxBackoffsMs.size}, keepAether=${upstream != null})"
                    )
                    coreManager.stopExternalHandleOnly()
                    delayFn(waitMs)
                    if (isCancelled()) {
                        coreManager.stopAll(killOrphans = true)
                        return SmartCandidateResult.Failed(candidate, "Connection cancelled", DropReason.USER_DISCONNECTED, SuggestedFixAction.NONE)
                    }
                    Fx.waitUntilPortFree(bindHost, effectivePort, 3_000L)
                    currentFx = FirefoxCore(ctx) { code ->
                        coreManager.notifyExternalUnexpectedExit(code, "libfxcore.so")
                    }
                    currentFx.start(
                        fxSettings = fxSettings,
                        off = false,
                        upstream = upstream,
                        listenAddress = "$bindHost:$effectivePort",
                        useTun = useCoreTun,
                        tunMtu = profile.mtu
                    )
                    Fx.registerSession(currentFx)
                    coreManager.attachExternalHandle(currentFx)
                    continue
                }

                val timeoutMsg = ctx.getString(R.string.fx_err_timeout)
                logFailureDiagnostics("readiness timeout (${readinessTimeoutMs}ms)")
                Fx.clearSessionAndRelease()
                coreManager.stopAll(killOrphans = true)
                return SmartCandidateResult.Failed(candidate, timeoutMsg, DropReason.CONNECT_TIMEOUT)
            }
            @Suppress("UNREACHABLE_CODE")
            return SmartCandidateResult.Failed(candidate, ctx.getString(R.string.fx_core_failed))
        } catch (e: Exception) {
            logFailureDiagnostics("exception: ${e.message}")
            Fx.clearSessionAndRelease()
            coreManager.stopAll(killOrphans = true)
            return SmartCandidateResult.Failed(candidate, e.message ?: ctx.getString(R.string.fx_core_failed))
        }
    }

    internal suspend fun runFirefoxWithFallback(
        backend: SingleRouteBackend,
        profile: VpnProfile,
        fxSettings: FirefoxSettings,
        networkKey: String,
        useFreshScan: Boolean,
        hadBeenConnectedOnce: Boolean,
        compiledGeo: GeoDatParser.CompiledProfileGeoRules,
        isNetworkOnline: () -> Boolean,
        waitForOnline: suspend () -> Unit,
        isCancelled: () -> Boolean,
        onProbeProgress: (String) -> Unit,
        verifyHttpsAfterCoreStart: Boolean
    ): CoreProbeOutcome {
        var attemptFresh = useFreshScan
        while (true) {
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

            suspend fun tryRoute(targetRoute: RouteChain, targetProfile: VpnProfile): SmartCandidateResult {
                val netProfile = runCatching {
                    app.novavpn.ServiceLocator.networkProfiler.cached(networkKey)
                }.getOrNull()
                val dnsBlocked = netProfile != null && (!netProfile.dohReachable || netProfile.dnsPoisoned)
                val label = when {
                    targetRoute == RouteChain.AETHER_FIREFOX ->
                        context?.getString(R.string.fx_stage_aether) ?: "Trying Firefox via Aether…"
                    dnsBlocked ->
                        context?.getString(R.string.fx_stage_mozilla_dns_blocked)
                            ?: "در حال اتصال به Mozilla (DNS مسدود است، کمی طول می‌کشد)"
                    else ->
                        context?.getString(R.string.fx_stage_mozilla) ?: "Connecting to Mozilla…"
                }
                onProbeProgress(label)
                LogRepository.i("FirefoxStart", "Starting Firefox attempt route=${targetRoute.name} (freshScan=$attemptFresh, dnsBlocked=$dnsBlocked)")
                val attemptResult = backend.runAttemptWithSpec(useFreshScan = attemptFresh, attemptProfile = targetProfile)
                return if (attemptResult is SmartCandidateResult.Success) {
                    verifyCandidateTraffic(
                        result = attemptResult,
                        enabled = verifyHttpsAfterCoreStart,
                        isCancelled = isCancelled,
                        stopAttempt = { backend.stopAll(killOrphans = true) }
                    )
                } else {
                    attemptResult
                }
            }

            suspend fun successToOutcome(res: SmartCandidateResult.Success): CoreProbeOutcome.Ready {
                val routeUsed = res.route
                val effectiveFx = if (routeUsed == RouteChain.AETHER_FIREFOX) {
                    fxSettings.copy(viaAether = true, transport = "h2")
                } else {
                    fxSettings.copy(viaAether = false)
                }
                val carrierDesc = describeCarrier(routeUsed, res.effectiveProfile ?: profile, effectiveFx)
                runCatching {
                    settingsRepo.updateSettings { s ->
                        s.copy(
                            lastSuccessfulNetworkKey = networkKey,
                            lastConnectFailed = false,
                            lastConnectError = "",
                            lastCoreReadyMs = res.connectElapsedMs
                        )
                    }
                }
                return CoreProbeOutcome.Ready(
                    route = routeUsed,
                    plan = res.plan,
                    socksPort = res.socksPort,
                    httpPort = res.httpPort,
                    auth = res.auth,
                    initialPingMs = null,
                    compiledGeoRules = compiledGeo,
                    carrierLabel = carrierDesc,
                    usedSavedEndpoint = false,
                    usedQuickCache = res.usedQuickCache,
                    winningCandidate = routeUsed.name,
                    cachedStatus = "skipped",
                    hedgeStatus = "no",
                    scanMs = res.connectElapsedMs,
                    validationMs = 0L,
                    winnerLabel = "${routeUsed.name}/$carrierDesc/${if (routeUsed == RouteChain.AETHER_FIREFOX) "aether" else "direct"}",
                    sessionProfile = res.effectiveProfile ?: profile.copy(routeChain = routeUsed),
                    sessionAttemptSpec = null,
                    activeMasqueOverH2 = if (routeUsed == RouteChain.AETHER_FIREFOX) true else null,
                    detectedEndpoint = res.detectedEndpoint,
                    externalHevConfigPath = res.plan.externalHevConfigPath,
                    externalHevMtu = res.plan.externalHevMtu,
                    firefoxDirectApps = res.plan.firefoxDirectApps,
                    detectedExitCountry = res.detectedExitCountry
                )
            }

            fun isFatalFailure(res: SmartCandidateResult): Boolean = when (res) {
                is SmartCandidateResult.MissingBinary,
                is SmartCandidateResult.PortConflict -> true
                is SmartCandidateResult.Failed ->
                    res.dropReason == DropReason.USER_DISCONNECTED || res.dropReason == DropReason.INVALID_CONFIG
                else -> false
            }

            fun failureToOutcome(res: SmartCandidateResult): CoreProbeOutcome.Failure = when (res) {
                is SmartCandidateResult.MissingBinary -> CoreProbeOutcome.Failure(
                    DropReason.MISSING_BINARY,
                    "Native binary missing: ${res.binaryName} (${res.expectedPath}).",
                    SuggestedFixAction.NONE
                )
                is SmartCandidateResult.PortConflict -> {
                    val nextFree = findNextFreeLoopbackPort(res.port + 1)
                    val suggestion = nextFree?.let { " (پورت آزاد پیشنهادی: $it)" }.orEmpty()
                    CoreProbeOutcome.Failure(
                        DropReason.PORT_CONFLICT,
                        "پورت ${res.port} اشغال است$suggestion",
                        SuggestedFixAction.NONE
                    )
                }
                is SmartCandidateResult.Failed -> CoreProbeOutcome.Failure(
                    res.dropReason,
                    res.reason,
                    res.suggestedFix
                )
                is SmartCandidateResult.Success -> error("Unexpected Success in failureToOutcome")
            }

            var finalResult: SmartCandidateResult
            if (!fxSettings.viaAether) {
                val directProfile = profile.copy(routeChain = RouteChain.FIREFOX)
                val directRes = tryRoute(RouteChain.FIREFOX, directProfile)
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                }
                if (directRes is SmartCandidateResult.Success) {
                    return successToOutcome(directRes)
                }
                if (isFatalFailure(directRes)) {
                    return failureToOutcome(directRes)
                }
                if (fxSettings.fxFallback) {
                    LogRepository.i("FirefoxStart", "Mozilla could not be reached directly: trying through Aether")
                    onProbeProgress(context?.getString(R.string.fx_fallback_trying) ?: "Trying through Aether…")
                    val aetherProfile = profile.copy(
                        routeChain = RouteChain.AETHER_FIREFOX,
                        aetherProtocol = AetherProtocol.MASQUE,
                        masqueOverH2 = true
                    )
                    val chainedRes = tryRoute(RouteChain.AETHER_FIREFOX, aetherProfile)
                    if (isCancelled()) {
                        return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                    }
                    if (chainedRes is SmartCandidateResult.Success) {
                        return successToOutcome(chainedRes)
                    }
                    finalResult = chainedRes
                } else {
                    finalResult = directRes
                }
            } else {
                val aetherProfile = profile.copy(
                    routeChain = RouteChain.AETHER_FIREFOX,
                    aetherProtocol = AetherProtocol.MASQUE,
                    masqueOverH2 = true
                )
                val chainedRes = tryRoute(RouteChain.AETHER_FIREFOX, aetherProfile)
                if (isCancelled()) {
                    return CoreProbeOutcome.Failure(DropReason.USER_DISCONNECTED, "Connection cancelled", SuggestedFixAction.NONE)
                }
                if (chainedRes is SmartCandidateResult.Success) {
                    return successToOutcome(chainedRes)
                }
                finalResult = chainedRes
            }

            if (isFatalFailure(finalResult)) {
                return failureToOutcome(finalResult)
            }
            if (!hadBeenConnectedOnce) {
                return failureToOutcome(finalResult)
            }
            // Retry cycle: keep waiting 20s and next attempt starts with Direct again!
            onProbeProgress("Retrying in 20s…")
            attemptFresh = true
            delayFn(KEEP_TRYING_WAIT_MS)
        }
    }

    companion object {
        const val ATTEMPTS_PER_CYCLE = 3
        const val MAX_ATTEMPTS_WITHOUT_PROGRESS = 8
        const val MAX_LADDER_DURATION_MS = 60_000L
        const val COUNTRY_REQUEST_LADDER_CAP_MS = 60_000L
        const val RETRY_PAUSE_MS = 1_000L
        const val KEEP_TRYING_WAIT_MS = 20_000L
        const val SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS = 90_000L
        const val H3_NOT_VIABLE_CAP_MS = 10_000L
        const val SNI_SCAN_NO_GATEWAY_TIMEOUT_MS = 12_000L
        const val PRE_PROFILE_LINK_WAIT_MS = 10_000L
        const val PRE_PROFILE_TIMEOUT_MS = 4_000L
        private val portRng = SecureRandom()

        fun allocateRandomLocalPort(excluded: Set<Int> = emptySet()): Int {
            repeat(64) {
                val p = 20000 + portRng.nextInt(30000)
                if (p !in excluded) return p
            }
            return (20000..49999).firstOrNull { it !in excluded } ?: 24808
        }

        internal fun describeCarrier(
            route: RouteChain,
            profile: VpnProfile,
            fxSettings: FirefoxSettings? = null
        ): String {
            if (route == RouteChain.PSIPHON_ONLY) return "PSIPHON"
            if (route == RouteChain.TOR_ONLY) return "TOR"
            if (route == RouteChain.FIREFOX) {
                val tx = (fxSettings?.transport ?: FirefoxSettings.DEFAULT_TRANSPORT).trim().uppercase(Locale.US)
                return "FIREFOX/$tx"
            }
            if (route == RouteChain.AETHER_FIREFOX) return "AETHER+FIREFOX/H2"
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

        private const val MAX_RECENT_CONNECTS = 10
        private val recentConnectLock = Any()
        private val recentConnectBuffer = ArrayDeque<String>(MAX_RECENT_CONNECTS)

        fun recordConnectSummary(summary: String) {
            if (summary.isBlank()) return
            synchronized(recentConnectLock) {
                recentConnectBuffer.addFirst(summary)
                while (recentConnectBuffer.size > MAX_RECENT_CONNECTS) {
                    recentConnectBuffer.removeLast()
                }
            }
        }

        fun recentConnectSummaries(): List<String> = synchronized(recentConnectLock) {
            recentConnectBuffer.toList()
        }

        fun lastConnectSummary(): String? = synchronized(recentConnectLock) {
            recentConnectBuffer.firstOrNull()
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
            aetherArgs: List<String> = emptyList(),
            aetherVersion: String = ""
        ): String {
            val verPart = if (aetherVersion.isNotBlank()) ", aether=$aetherVersion" else ""
            val base = "route=${route.name}, carrier=$carrier, savedEndpoint=$usedSavedEndpoint, quickCache=$usedQuickCache, winner=$winningCandidate, timeMs=$timeToConnectedMs$verPart"
            recordConnectSummary("$base (ok)")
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
            val lastGoodMs = probeMeta?.lastGoodMs ?: 0L
            val profileScanMs = probeMeta?.profileScanMs ?: 0L
            val freshScanMs = probeMeta?.freshScanMs ?: 0L
            val probeMs = probeMeta?.probeMs ?: 0L
            val budgetExt = probeMeta?.budgetExtended ?: false
            val winner = probeMeta?.winnerLabel ?: "${route.name}/$carrier/scan"
            return "ConnectBreakdown: cached=$cached, hedge=$hedge, scan=${scan}ms, validation=${validation}ms, " +
                "lastGoodMs=${lastGoodMs}ms, profileScanMs=${profileScanMs}ms, freshScanMs=${freshScanMs}ms, probeMs=${probeMs}ms, budgetExtended=$budgetExt, " +
                "winner=$winner, total=${totalMs}ms, engine=$engineTag, engineStartMs=${engineStartMs}ms$extraSuffix"
        }
    }
}
