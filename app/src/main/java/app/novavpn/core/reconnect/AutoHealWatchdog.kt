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
 * 8VPN-aligned connection monitor policy:
 * - Regular routes: 8s timeout, default 5s interval, 3 consecutive failed probes with no RX bytes arriving
 * - Slow routes (Psiphon/Tor): 25s timeout, min 8s interval, min 5 consecutive failed probes, any RX within 20s counts alive
 * - Never triggers quality/latency/single-probe restarts.
 */
class AutoHealPolicy(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private val decisions = ArrayDeque<AutoHealDecision>(MAX_DECISIONS)

    var consecutiveFailures: Int = 0
        private set

    fun reset() {
        consecutiveFailures = 0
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

    fun onFastSignal(reason: String) {
        // Ignored: 8VPN never tears down a tunnel on log hints or single-probe failures.
    }

    fun onTrafficBytes(
        txBytes: Long,
        rxBytes: Long,
        enabled: Boolean,
        connectInProgress: Boolean,
        isPaused: Boolean,
        isScreenOn: Boolean
    ): WatchdogTrigger = WatchdogTrigger.NONE

    fun onProbeResult(
        success: Boolean,
        latencyMs: Int?,
        enabled: Boolean,
        connectInProgress: Boolean,
        isPaused: Boolean,
        isScreenOn: Boolean,
        failureLimit: Int = DEFAULT_FAILURE_LIMIT,
        rxGrew: Boolean = false
    ): ProbeResultDecision {
        if (!enabled || connectInProgress || isPaused) {
            return ProbeResultDecision(WatchdogTrigger.NONE, skipReason = "inactive_or_connecting")
        }

        if (success) {
            consecutiveFailures = 0
            return ProbeResultDecision(
                trigger = WatchdogTrigger.NONE,
                baselineMs = latencyMs,
                failureRatePct = 0
            )
        }

        if (rxGrew) {
            consecutiveFailures = 0
            return ProbeResultDecision(
                trigger = WatchdogTrigger.NONE,
                baselineMs = null,
                failureRatePct = 0,
                skipReason = "data_flowing"
            )
        }

        consecutiveFailures++
        val threshold = failureLimit.coerceAtLeast(1)
        return if (consecutiveFailures >= threshold) {
            consecutiveFailures = 0
            ProbeResultDecision(
                trigger = WatchdogTrigger.RECOVER_DEAD,
                baselineMs = null,
                failureRatePct = 100
            )
        } else {
            ProbeResultDecision(
                trigger = WatchdogTrigger.NONE,
                baselineMs = null,
                failureRatePct = (consecutiveFailures * 100) / threshold
            )
        }
    }

    companion object {
        const val DEFAULT_FAILURE_LIMIT = 3
        const val PROBE_TIMEOUT_MS = 8_000L
        const val SLOW_PROBE_TIMEOUT_MS = 25_000L
        const val SLOW_ALIVE_DATA_WINDOW_MS = 20_000L
        const val SLOW_MIN_PROBE_INTERVAL_MS = 8_000L
        const val SLOW_MIN_FAILURE_LIMIT = 5
        const val MAX_DECISIONS = 5

        fun isSlowRoute(route: RouteChain): Boolean = route in setOf(
            RouteChain.PSIPHON_ONLY,
            RouteChain.AETHER_PSIPHON,
            RouteChain.PSIPHON_REVERSE,
            RouteChain.TOR_ONLY,
            RouteChain.AETHER_TOR,
            RouteChain.TOR_REVERSE
        )

        fun monitorProbeTimeoutMs(route: RouteChain): Long =
            if (isSlowRoute(route)) SLOW_PROBE_TIMEOUT_MS else PROBE_TIMEOUT_MS

        fun monitorFailureThreshold(route: RouteChain, profileFailureLimit: Int): Int {
            val base = profileFailureLimit.coerceAtLeast(1)
            return if (isSlowRoute(route)) maxOf(base, SLOW_MIN_FAILURE_LIMIT) else base
        }

        fun monitorProbeIntervalMs(route: RouteChain, profileIntervalSec: Int): Long {
            val baseMs = profileIntervalSec.coerceAtLeast(1) * 1000L
            return if (isSlowRoute(route)) maxOf(baseMs, SLOW_MIN_PROBE_INTERVAL_MS) else baseMs
        }

        fun monitorAliveWindowMs(route: RouteChain): Long =
            if (isSlowRoute(route)) SLOW_ALIVE_DATA_WINDOW_MS else 0L

        fun probeIntervalMs(
            sensitivity: AutoHealSensitivity,
            isScreenOn: Boolean,
            isPaused: Boolean
        ): Long? {
            if (isPaused) return null
            return 5_000L
        }
    }
}

object DropCarrierPolicy {
    fun nextMasqueOverH2OnDrop(
        currentMasqueOverH2: Boolean,
        protocol: app.novavpn.domain.model.AetherProtocol,
        route: RouteChain
    ): Boolean? {
        if (route == RouteChain.PSIPHON_REVERSE ||
            route == RouteChain.TOR_REVERSE ||
            route == RouteChain.PSIPHON_ONLY ||
            route == RouteChain.TOR_ONLY ||
            route == RouteChain.FIREFOX
        ) {
            return null
        }
        return when (protocol) {
            app.novavpn.domain.model.AetherProtocol.MASQUE,
            app.novavpn.domain.model.AetherProtocol.MASQUE_IN_MASQUE -> !currentMasqueOverH2
            else -> null
        }
    }
}

object StallDetector {
    const val STALL_NO_RX_MS = 15_000L
    const val STALL_PROBE_FAILURES = 2

    fun shouldTriggerStall(
        nowMs: Long,
        lastRxAtMs: Long,
        consecutiveProbeFailures: Int
    ): Boolean {
        val elapsedNoRxMs = (nowMs - lastRxAtMs).coerceAtLeast(0L)
        return elapsedNoRxMs >= STALL_NO_RX_MS && consecutiveProbeFailures >= STALL_PROBE_FAILURES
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
        newProfile: VpnProfile? = null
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
            val coreChanged =
                oldProfile.routeChain != newProfile.routeChain ||
                    oldProfile.aetherProtocol != newProfile.aetherProtocol ||
                    oldProfile.obfuscation != newProfile.obfuscation ||
                    oldProfile.masqueOverH2 != newProfile.masqueOverH2 ||
                    oldProfile.masqueSni != newProfile.masqueSni ||
                    oldProfile.masqueSniList != newProfile.masqueSniList ||
                    oldProfile.tlsFragment != newProfile.tlsFragment ||
                    oldProfile.customEndpoint != newProfile.customEndpoint ||
                    oldProfile.upstreamProxyUri != newProfile.upstreamProxyUri ||
                    oldProfile.psiphonRegion != newProfile.psiphonRegion ||
                    oldProfile.exitCountryH3 != newProfile.exitCountryH3 ||
                    oldProfile.goolNat64 != newProfile.goolNat64 ||
                    oldProfile.opener != newProfile.opener ||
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
    private val elapsedMs: () -> Long = { System.currentTimeMillis() },
    private val settleMs: Long = 0L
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

        if (settleMs <= 0L) {
            lastValidated = current
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.TriggerReconnect(
                String.format(Locale.US, "physical_network_changed:%s->%s", baseline.transport, current.transport)
            )
        }

        val now = elapsedMs()
        val tracked = pendingCandidate
        if (tracked == null || !tracked.hasSameIdentity(current)) {
            pendingCandidate = current
            pendingSinceMs = now
            return NetworkIdentityAction.ScheduleIdentityConfirm(settleMs)
        }

        val heldFor = now - pendingSinceMs
        if (heldFor >= settleMs) {
            lastValidated = current
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.TriggerReconnect(
                String.format(Locale.US, "physical_network_changed:%s->%s", baseline.transport, current.transport)
            )
        }

        return NetworkIdentityAction.ScheduleIdentityConfirm(settleMs - heldFor)
    }

    /**
     * Evaluates a capability update alongside a [NetworkLinkTracker.Event].
     * When [linkEvent] is [NetworkLinkTracker.Event.LinkRecovered], bypasses the
     * same-handle `NoOp` guard so suspended/lost links returning on the same handle
     * still trigger a quick reconnect.
     */
    fun evaluateWithLinkTracker(
        current: PhysicalNetworkSnapshot?,
        isValidated: Boolean,
        linkEvent: NetworkLinkTracker.Event
    ): NetworkIdentityAction {
        if (linkEvent is NetworkLinkTracker.Event.LinkRecovered &&
            current != null &&
            current.isPresent &&
            isValidated
        ) {
            lastValidated = current
            waitingForNetwork = false
            pendingCandidate = null
            pendingSinceMs = 0L
            return NetworkIdentityAction.TriggerReconnect("link_recovered:${linkEvent.reason}")
        }
        return onNetworkEvaluated(current, isValidated)
    }

    companion object {
        const val IDENTITY_CHANGE_SETTLE_MS = 0L
    }
}

/**
 * Safety net for normal VPN mode: triggers a quick reconnect if state is CONNECTED,
 * RX stays at 0 bps for [stallThresholdMs] (default 25s), and the physical network is
 * validated and not suspended (catching cases where OS callbacks are missed).
 * Enforces exponential backoff and at most [maxTriggersInWindow] within [windowMs].
 */
class ZeroRxSafetyNet(
    private val stallThresholdMs: Long = DEFAULT_STALL_THRESHOLD_MS,
    private val maxTriggersInWindow: Int = DEFAULT_MAX_TRIGGERS_IN_WINDOW,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val backoffScheduleMs: List<Long> = DEFAULT_BACKOFF_SCHEDULE_MS
) {
    private var zeroRxSinceMs: Long = -1L
    private var lastTriggerMs: Long = Long.MIN_VALUE / 4
    private val recentTriggersMs = ArrayDeque<Long>()

    fun reset() {
        zeroRxSinceMs = -1L
    }

    fun resetSession() {
        zeroRxSinceMs = -1L
        lastTriggerMs = Long.MIN_VALUE / 4
        recentTriggersMs.clear()
    }

    fun evaluate(
        nowElapsedMs: Long,
        isNormalConnected: Boolean,
        physicalHealthy: Boolean,
        rxBps: Long
    ): Boolean {
        if (!isNormalConnected || !physicalHealthy || rxBps > 0L) {
            zeroRxSinceMs = -1L
            return false
        }
        if (zeroRxSinceMs < 0L) {
            zeroRxSinceMs = nowElapsedMs
            return false
        }
        if (nowElapsedMs - zeroRxSinceMs < stallThresholdMs) {
            return false
        }
        while (recentTriggersMs.isNotEmpty() && nowElapsedMs - recentTriggersMs.first() > windowMs) {
            recentTriggersMs.removeFirst()
        }
        if (recentTriggersMs.size >= maxTriggersInWindow) {
            return false
        }
        val backoffIdx = recentTriggersMs.size.coerceAtMost(backoffScheduleMs.lastIndex)
        val requiredCooldown = backoffScheduleMs.getOrElse(backoffIdx) { 60_000L }
        if (nowElapsedMs - lastTriggerMs < requiredCooldown) {
            return false
        }
        zeroRxSinceMs = nowElapsedMs
        lastTriggerMs = nowElapsedMs
        recentTriggersMs.addLast(nowElapsedMs)
        return true
    }

    companion object {
        const val DEFAULT_STALL_THRESHOLD_MS = 25_000L
        const val DEFAULT_MAX_TRIGGERS_IN_WINDOW = 3
        const val DEFAULT_WINDOW_MS = 300_000L
        val DEFAULT_BACKOFF_SCHEDULE_MS = listOf(15_000L, 30_000L, 60_000L)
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
