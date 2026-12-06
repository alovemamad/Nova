package app.novavpn.core.reconnect

import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AutoHealDecision
import app.novavpn.domain.model.AutoHealSensitivity
import app.novavpn.domain.model.ReconnectRequirement
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.service.PhysicalNetworkSnapshot
import java.util.Locale

enum class WatchdogTrigger {
    NONE,
    RECOVER_DEAD,
    OPTIMIZE_QUALITY
}

data class ProbeResultDecision(
    val trigger: WatchdogTrigger,
    val baselineMs: Int? = null,
    val failureRatePct: Int = 0,
    val skipReason: String? = null
)

/**
 * Pure JVM policy + state tracker for connection health probes, dead-tunnel recovery
 * (2 failed probes or 1 fast signal + 1 failed probe), rolling quality baseline,
 * and TX-up/RX-0 stall detection.
 */
class AutoHealPolicy(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val recentProbes = ArrayDeque<Pair<Boolean, Int?>>(QUALITY_WINDOW)
    private val decisions = ArrayDeque<AutoHealDecision>(MAX_DECISIONS)

    var consecutiveFailures: Int = 0
        private set
    var fastSignalReceived: Boolean = false
        private set
    var consecutiveHighLatency: Int = 0
        private set

    private var lastLadderRunAtMs: Long = Long.MIN_VALUE / 4
    private var lastQualityLadderRunAtMs: Long = Long.MIN_VALUE / 4
    private var stallStartedAtMs: Long = 0L
    private var prevTxBytes: Long = -1L
    private var prevRxBytes: Long = -1L

    fun reset() {
        consecutiveFailures = 0
        fastSignalReceived = false
        consecutiveHighLatency = 0
        stallStartedAtMs = 0L
        prevTxBytes = -1L
        prevRxBytes = -1L
        recentProbes.clear()
    }

    fun recentDecisions(): List<AutoHealDecision> = decisions.toList()

    fun recordDecision(
        reason: String,
        stepTaken: String,
        outcome: String,
        latencyMs: Int? = null
    ): List<AutoHealDecision> {
        if (decisions.size >= MAX_DECISIONS) {
            decisions.removeFirst()
        }
        decisions.addLast(
            AutoHealDecision(
                timestampMs = nowMs(),
                reason = reason,
                stepTaken = stepTaken,
                outcome = outcome,
                latencyMs = latencyMs
            )
        )
        return decisions.toList()
    }

    /**
     * Fast signal from core/engine stdout or unexpected exit: marks fast-signal flag
     * so the next probe failure immediately trips recovery (no waiting for 2nd timed interval).
     */
    fun onFastSignal(reason: String) {
        fastSignalReceived = true
    }

    fun onTrafficBytes(
        txBytes: Long,
        rxBytes: Long,
        enabled: Boolean,
        connectInProgress: Boolean,
        isPaused: Boolean,
        isScreenOn: Boolean
    ): WatchdogTrigger {
        if (!enabled || connectInProgress || isPaused) {
            stallStartedAtMs = 0L
            prevTxBytes = txBytes
            prevRxBytes = rxBytes
            return WatchdogTrigger.NONE
        }
        val now = nowMs()
        if (prevTxBytes < 0L || rxBytes > prevRxBytes || txBytes < prevTxBytes || rxBytes < prevRxBytes) {
            stallStartedAtMs = 0L
            prevTxBytes = txBytes
            prevRxBytes = rxBytes
            return WatchdogTrigger.NONE
        }
        val txGrew = txBytes > prevTxBytes
        val rxFlat = rxBytes == prevRxBytes
        prevTxBytes = txBytes
        prevRxBytes = rxBytes

        if (txGrew && rxFlat) {
            if (stallStartedAtMs == 0L) {
                stallStartedAtMs = now
            } else if (now - stallStartedAtMs >= STALL_THRESHOLD_MS) {
                if (!isScreenOn) {
                    return WatchdogTrigger.NONE
                }
                if (now - lastQualityLadderRunAtMs >= QUALITY_LADDER_COOLDOWN_MS &&
                    now - lastLadderRunAtMs >= DEAD_LADDER_COOLDOWN_MS
                ) {
                    lastQualityLadderRunAtMs = now
                    stallStartedAtMs = 0L
                    return WatchdogTrigger.OPTIMIZE_QUALITY
                }
            }
        } else if (!rxFlat) {
            stallStartedAtMs = 0L
        }
        return WatchdogTrigger.NONE
    }

    fun onProbeResult(
        success: Boolean,
        latencyMs: Int?,
        enabled: Boolean,
        connectInProgress: Boolean,
        isPaused: Boolean,
        isScreenOn: Boolean
    ): ProbeResultDecision {
        if (!enabled || connectInProgress || isPaused) {
            return ProbeResultDecision(WatchdogTrigger.NONE, skipReason = "inactive_or_connecting")
        }
        val now = nowMs()
        if (recentProbes.size >= QUALITY_WINDOW) {
            recentProbes.removeFirst()
        }
        recentProbes.addLast(success to if (success) latencyMs else null)

        val baseline = computeMedianBaselineMs()
        val failCount = recentProbes.count { !it.first }
        val failureRatePct = if (recentProbes.isEmpty()) 0 else (failCount * 100) / recentProbes.size

        if (!success) {
            consecutiveFailures++
            consecutiveHighLatency = 0
            val shouldRecoverDead = consecutiveFailures >= 2 || (fastSignalReceived && consecutiveFailures >= 1)
            if (shouldRecoverDead) {
                return if (now - lastLadderRunAtMs >= DEAD_LADDER_COOLDOWN_MS) {
                    lastLadderRunAtMs = now
                    consecutiveFailures = 0
                    fastSignalReceived = false
                    ProbeResultDecision(
                        trigger = WatchdogTrigger.RECOVER_DEAD,
                        baselineMs = baseline,
                        failureRatePct = failureRatePct
                    )
                } else {
                    ProbeResultDecision(
                        trigger = WatchdogTrigger.NONE,
                        baselineMs = baseline,
                        failureRatePct = failureRatePct,
                        skipReason = "rate_limited_60s"
                    )
                }
            }
            return ProbeResultDecision(
                trigger = WatchdogTrigger.NONE,
                baselineMs = baseline,
                failureRatePct = failureRatePct
            )
        }

        // Probe succeeded
        consecutiveFailures = 0
        fastSignalReceived = false
        stallStartedAtMs = 0L

        if (latencyMs != null && baseline != null && recentProbes.count { it.first && it.second != null } >= 3) {
            val degradedLimit = maxOf(baseline * 3, baseline + 1200)
            if (latencyMs > degradedLimit) {
                consecutiveHighLatency++
            } else {
                consecutiveHighLatency = 0
            }
        } else {
            consecutiveHighLatency = 0
        }

        val highFailRate = recentProbes.size >= QUALITY_WINDOW && failureRatePct >= 40
        val sustainedLatencySpike = consecutiveHighLatency >= 3

        if (highFailRate || sustainedLatencySpike) {
            if (!isScreenOn) {
                return ProbeResultDecision(
                    trigger = WatchdogTrigger.NONE,
                    baselineMs = baseline,
                    failureRatePct = failureRatePct,
                    skipReason = "screen_off_quality_skip"
                )
            }
            if (now - lastQualityLadderRunAtMs >= QUALITY_LADDER_COOLDOWN_MS &&
                now - lastLadderRunAtMs >= DEAD_LADDER_COOLDOWN_MS
            ) {
                lastQualityLadderRunAtMs = now
                consecutiveHighLatency = 0
                recentProbes.clear()
                return ProbeResultDecision(
                    trigger = WatchdogTrigger.OPTIMIZE_QUALITY,
                    baselineMs = baseline,
                    failureRatePct = failureRatePct
                )
            }
            return ProbeResultDecision(
                trigger = WatchdogTrigger.NONE,
                baselineMs = baseline,
                failureRatePct = failureRatePct,
                skipReason = "quality_rate_limited_90s"
            )
        }

        return ProbeResultDecision(
            trigger = WatchdogTrigger.NONE,
            baselineMs = baseline,
            failureRatePct = failureRatePct
        )
    }

    private fun computeMedianBaselineMs(): Int? {
        val sorted = recentProbes.mapNotNull { (ok, ms) -> if (ok) ms else null }.sorted()
        if (sorted.isEmpty()) return null
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
    }

    companion object {
        const val DEAD_LADDER_COOLDOWN_MS = 60_000L
        const val QUALITY_LADDER_COOLDOWN_MS = 90_000L
        const val STALL_THRESHOLD_MS = 8_000L
        const val PROBE_TIMEOUT_MS = 4_000L
        const val QUALITY_WINDOW = 10
        const val MAX_DECISIONS = 5

        fun probeIntervalMs(
            sensitivity: AutoHealSensitivity,
            isScreenOn: Boolean,
            isPaused: Boolean
        ): Long? {
            if (isPaused) return null
            return when (sensitivity) {
                AutoHealSensitivity.NORMAL -> if (isScreenOn) 20_000L else 90_000L
                AutoHealSensitivity.AGGRESSIVE -> if (isScreenOn) 12_000L else 60_000L
                AutoHealSensitivity.BATTERY_SAVER -> if (isScreenOn) 30_000L else 120_000L
            }
        }
    }
}

sealed class TunFailoverDecision {
    data class SwitchTo(
        val targetEngine: TunEngineType,
        val reason: String,
        val toastMessage: String,
        val lockedForSession: Boolean
    ) : TunFailoverDecision()

    data class KeepCurrent(val skipReason: String) : TunFailoverDecision()
}

/**
 * Pure session policy for TUN engine failover (`sing-box <-> hev`):
 * - Max 1 auto-switch per 60s
 * - After 2 failures of one engine in 10 minutes, locks session to the other working engine
 * - Honors manual engine preference first before falling back
 */
class TunFailoverTracker(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val failuresByEngine = mutableMapOf<TunEngineType, MutableList<Long>>()
    private var lastAutoSwitchAtMs: Long = Long.MIN_VALUE / 4

    var sessionLockedEngine: TunEngineType? = null
        private set

    fun resetSession() {
        failuresByEngine.clear()
        lastAutoSwitchAtMs = Long.MIN_VALUE / 4
        sessionLockedEngine = null
    }

    fun effectivePreferenceForSession(
        userPreference: TunEnginePreference,
        singBoxAvailable: Boolean
    ): TunEnginePreference {
        val locked = sessionLockedEngine ?: return userPreference
        return when (locked) {
            TunEngineType.HEV_SOCKS5_TUNNEL ->
                if (userPreference == TunEnginePreference.HEV_SOCKS5_TCP_ONLY) {
                    TunEnginePreference.HEV_SOCKS5_TCP_ONLY
                } else {
                    TunEnginePreference.HEV_SOCKS5_ONLY
                }
            TunEngineType.SING_BOX_LIBBOX ->
                if (singBoxAvailable) TunEnginePreference.SINGBOX_ONLY else userPreference
            TunEngineType.NONE -> userPreference
        }
    }

    fun recordFailureAndDecideSwitch(
        failingEngine: TunEngineType,
        singBoxAvailable: Boolean,
        reason: String
    ): TunFailoverDecision {
        if (failingEngine == TunEngineType.NONE) {
            return TunFailoverDecision.KeepCurrent("no_active_engine")
        }
        val other = when (failingEngine) {
            TunEngineType.SING_BOX_LIBBOX -> TunEngineType.HEV_SOCKS5_TUNNEL
            TunEngineType.HEV_SOCKS5_TUNNEL ->
                if (singBoxAvailable) TunEngineType.SING_BOX_LIBBOX else return TunFailoverDecision.KeepCurrent("singbox_unavailable")
            TunEngineType.NONE -> return TunFailoverDecision.KeepCurrent("no_active_engine")
        }

        val now = nowMs()
        val list = failuresByEngine.getOrPut(failingEngine) { mutableListOf() }
        list.removeAll { now - it > FAILURE_WINDOW_MS }
        list.add(now)

        val shouldLockOther = list.size >= 2
        if (shouldLockOther) {
            sessionLockedEngine = other
        }

        if (now - lastAutoSwitchAtMs < SWITCH_COOLDOWN_MS) {
            return TunFailoverDecision.KeepCurrent("auto_switch_cooldown_60s")
        }

        lastAutoSwitchAtMs = now
        val failingLabel = engineFriendlyName(failingEngine)
        val otherLabel = engineFriendlyName(other)
        return TunFailoverDecision.SwitchTo(
            targetEngine = other,
            reason = reason,
            toastMessage = "$failingLabel failed, switched to $otherLabel",
            lockedForSession = shouldLockOther
        )
    }

    companion object {
        const val SWITCH_COOLDOWN_MS = 60_000L
        const val FAILURE_WINDOW_MS = 10 * 60_000L

        fun engineFriendlyName(type: TunEngineType): String = when (type) {
            TunEngineType.SING_BOX_LIBBOX -> "sing-box"
            TunEngineType.HEV_SOCKS5_TUNNEL -> "hev-socks5-tunnel"
            TunEngineType.NONE -> "none"
        }
    }
}

object SettingsReconnectPolicy {

    /**
     * Pure classifier determining whether a change in [AppSettings] or active [VpnProfile]
     * requires restarting nothing (`NONE`), only the TUN engine (`RESTART_TUN_ONLY`),
     * or the core + TUN (`RESTART_CORE`).
     */
    fun requiresReconnect(
        oldSettings: AppSettings,
        newSettings: AppSettings,
        oldProfile: VpnProfile? = null,
        newProfile: VpnProfile? = null,
        activeSessionPsiphonRegion: String? = null
    ): ReconnectRequirement {
        if (oldSettings.vpnMode != newSettings.vpnMode ||
            oldSettings.activeProfileId != newSettings.activeProfileId ||
            oldSettings.localSocksPort != newSettings.localSocksPort ||
            oldSettings.localHttpPort != newSettings.localHttpPort ||
            oldSettings.shareProxyOnLan != newSettings.shareProxyOnLan ||
            oldSettings.preferLastGoodGateway != newSettings.preferLastGoodGateway ||
            oldSettings.excludedGeoRules != newSettings.excludedGeoRules ||
            oldSettings.disableAllGeoDirectRules != newSettings.disableAllGeoDirectRules ||
            oldSettings.useFullIranDatDirectList != newSettings.useFullIranDatDirectList ||
            oldSettings.applyGeoDirectOnChainedRoutes != newSettings.applyGeoDirectOnChainedRoutes
        ) {
            return ReconnectRequirement.RESTART_CORE
        }

        if (oldProfile != null && newProfile != null && oldProfile != newProfile) {
            val oldReg = oldProfile.psiphonRegion.trim().uppercase()
            val newReg = newProfile.psiphonRegion.trim().uppercase()
            val activeReg = activeSessionPsiphonRegion?.trim()?.uppercase()
            val psiphonRegionChangedForCore = oldReg != newReg &&
                (activeReg.isNullOrEmpty() || newReg != activeReg)

            val coreChanged =
                oldProfile.routeChain != newProfile.routeChain ||
                    oldProfile.aetherProtocol != newProfile.aetherProtocol ||
                    oldProfile.obfuscation != newProfile.obfuscation ||
                    oldProfile.masqueOverH2 != newProfile.masqueOverH2 ||
                    oldProfile.tlsFragment != newProfile.tlsFragment ||
                    oldProfile.customEndpoint != newProfile.customEndpoint ||
                    oldProfile.upstreamProxyUri != newProfile.upstreamProxyUri ||
                    psiphonRegionChangedForCore ||
                    oldProfile.torUseBridges != newProfile.torUseBridges ||
                    oldProfile.torBridges != newProfile.torBridges ||
                    oldProfile.scanLevel != newProfile.scanLevel ||
                    oldProfile.ipv4Enabled != newProfile.ipv4Enabled ||
                    oldProfile.ipv6Enabled != newProfile.ipv6Enabled ||
                    oldProfile.dnsMode != newProfile.dnsMode ||
                    oldProfile.customDnsPrimary != newProfile.customDnsPrimary ||
                    oldProfile.customDnsSecondary != newProfile.customDnsSecondary ||
                    oldProfile.directRules != newProfile.directRules ||
                    oldProfile.blockRules != newProfile.blockRules ||
                    oldProfile.extraCoreArgs != newProfile.extraCoreArgs
            if (coreChanged) {
                return ReconnectRequirement.RESTART_CORE
            }

            val tunProfileChanged =
                oldProfile.mtu != newProfile.mtu ||
                    oldProfile.tcpBufferKb != newProfile.tcpBufferKb ||
                    oldProfile.validateSecs != newProfile.validateSecs
            if (tunProfileChanged) {
                return ReconnectRequirement.RESTART_TUN_ONLY
            }
        }

        val tunSettingsChanged =
            oldSettings.tunEnginePreference != newSettings.tunEnginePreference ||
                oldSettings.splitTunnelMode != newSettings.splitTunnelMode ||
                oldSettings.splitTunnelPackages != newSettings.splitTunnelPackages ||
                oldSettings.blockIpv6Leak != newSettings.blockIpv6Leak ||
                oldSettings.debugConnections != newSettings.debugConnections
        if (tunSettingsChanged) {
            return ReconnectRequirement.RESTART_TUN_ONLY
        }

        return ReconnectRequirement.NONE
    }
}

sealed class NetworkIdentityAction {
    data object NoOp : NetworkIdentityAction()
    data object EnterWaitingForNetwork : NetworkIdentityAction()
    data class ScheduleIdentityConfirm(val delayMs: Long) : NetworkIdentityAction()
    data class TriggerReconnect(val reason: String) : NetworkIdentityAction()
}

/**
 * Tracks real physical network identity `(networkHandle, transport, interfaceName)`.
 * Ignores DNS/signal/capability churn on the SAME physical link, requires >= 1500ms stability
 * on an actually different validated network, and transitions smoothly through "Waiting for network".
 */
class NetworkIdentityPolicy(
    private val elapsedMs: () -> Long = { System.currentTimeMillis() }
) {
    private var lastValidated: PhysicalNetworkSnapshot? = null
    private var waitingForNetwork: Boolean = false
    private var pendingCandidate: PhysicalNetworkSnapshot? = null
    private var pendingSinceMs: Long = 0L

    fun onConnected(snapshot: PhysicalNetworkSnapshot?) {
        if (snapshot != null && snapshot.isPresent) {
            lastValidated = snapshot
        }
        waitingForNetwork = false
        pendingCandidate = null
        pendingSinceMs = 0L
    }

    fun reset() {
        lastValidated = null
        waitingForNetwork = false
        pendingCandidate = null
        pendingSinceMs = 0L
    }

    fun onNetworkLost(hasAnyRemainingInternet: Boolean): NetworkIdentityAction {
        if (hasAnyRemainingInternet) {
            return NetworkIdentityAction.NoOp
        }
        pendingCandidate = null
        pendingSinceMs = 0L
        return if (!waitingForNetwork) {
            waitingForNetwork = true
            NetworkIdentityAction.EnterWaitingForNetwork
        } else {
            NetworkIdentityAction.NoOp
        }
    }

    fun onNetworkEvaluated(
        current: PhysicalNetworkSnapshot?,
        isValidated: Boolean
    ): NetworkIdentityAction {
        if (current == null || !current.isPresent) {
            return NetworkIdentityAction.NoOp
        }
        val baseline = lastValidated
        if (waitingForNetwork) {
            if (!isValidated) return NetworkIdentityAction.NoOp
            lastValidated = current
            waitingForNetwork = false
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.TriggerReconnect("validated_network_returned")
        }

        if (baseline == null || !baseline.isPresent) {
            if (isValidated) {
                lastValidated = current
            }
            return NetworkIdentityAction.NoOp
        }

        // Same physical link (same networkHandle + transport + interfaceName): do NOT restart on churn!
        if (baseline.hasSameIdentity(current)) {
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.NoOp
        }

        if (!isValidated) {
            return NetworkIdentityAction.NoOp
        }

        val now = elapsedMs()
        val tracked = pendingCandidate
        if (tracked == null || !tracked.hasSameIdentity(current)) {
            pendingCandidate = current
            pendingSinceMs = now
            return NetworkIdentityAction.ScheduleIdentityConfirm(IDENTITY_CHANGE_SETTLE_MS)
        }

        val heldFor = now - pendingSinceMs
        if (heldFor >= IDENTITY_CHANGE_SETTLE_MS) {
            lastValidated = current
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.TriggerReconnect(
                String.format(Locale.US, "physical_network_changed:%s->%s", baseline.transport, current.transport)
            )
        }

        return NetworkIdentityAction.ScheduleIdentityConfirm(IDENTITY_CHANGE_SETTLE_MS - heldFor)
    }

    companion object {
        const val IDENTITY_CHANGE_SETTLE_MS = 1_500L
    }
}

data class FinishedSession(
    val startedAtWallMs: Long,
    val durationSec: Long,
    val routeChain: RouteChain,
    val tunEngine: TunEngineType
)

/**
 * Monotonic duration tracker ensuring EVERY connection path creates ONE SessionRecord
 * >= 2 seconds without splitting or losing records across Pause/Resume or TUN engine switches.
 */
class SessionDurationTracker(
    private val elapsedMs: () -> Long = { System.currentTimeMillis() },
    private val wallMs: () -> Long = { System.currentTimeMillis() }
) {
    private var startElapsedMs: Long = 0L
    private var startWallMs: Long = 0L
    private var activeRoute: RouteChain = RouteChain.SMART_AUTO
    private var activeEngine: TunEngineType = TunEngineType.NONE
    private var pausedAtElapsedMs: Long = 0L
    private var accumulatedPausedMs: Long = 0L

    val isActive: Boolean
        get() = startElapsedMs > 0L

    val startedAtWall: Long
        get() = startWallMs

    fun onConnected(
        routeChain: RouteChain,
        tunEngine: TunEngineType
    ) {
        activeRoute = routeChain
        activeEngine = tunEngine
        val nowElapsed = elapsedMs()
        if (startElapsedMs == 0L) {
            startElapsedMs = nowElapsed
            startWallMs = wallMs()
            accumulatedPausedMs = 0L
            pausedAtElapsedMs = 0L
        } else if (pausedAtElapsedMs > 0L) {
            accumulatedPausedMs += (nowElapsed - pausedAtElapsedMs).coerceAtLeast(0L)
            pausedAtElapsedMs = 0L
        }
    }

    fun onEngineSwitched(tunEngine: TunEngineType) {
        if (tunEngine != TunEngineType.NONE) {
            activeEngine = tunEngine
        }
    }

    fun onPaused() {
        if (startElapsedMs > 0L && pausedAtElapsedMs == 0L) {
            pausedAtElapsedMs = elapsedMs()
        }
    }

    fun currentUptimeSeconds(): Long {
        if (startElapsedMs <= 0L) return 0L
        val endRef = if (pausedAtElapsedMs > 0L) pausedAtElapsedMs else elapsedMs()
        val activeMs = (endRef - startElapsedMs - accumulatedPausedMs).coerceAtLeast(0L)
        return activeMs / 1000L
    }

    fun finishAndReset(): FinishedSession? {
        if (startElapsedMs <= 0L) return null
        val durationSec = currentUptimeSeconds()
        val wallStart = startWallMs
        val route = activeRoute
        val engine = activeEngine
        clear()
        if (durationSec < MIN_RECORDED_DURATION_SEC) return null
        return FinishedSession(
            startedAtWallMs = wallStart,
            durationSec = durationSec,
            routeChain = route,
            tunEngine = engine
        )
    }

    fun clear() {
        startElapsedMs = 0L
        startWallMs = 0L
        pausedAtElapsedMs = 0L
        accumulatedPausedMs = 0L
    }

    companion object {
        const val MIN_RECORDED_DURATION_SEC = 2L
    }
}
