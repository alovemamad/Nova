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
    RECOVER_STAGE2_FULL,
    OPTIMIZE_QUALITY
}

data class ProbeResultDecision(
    val trigger: WatchdogTrigger,
    val baselineMs: Int? = null,
    val failureRatePct: Int = 0,
    val skipReason: String? = null
)

class DeadTunnelRecoveryTracker(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    private var lastRecoveryAtMs: Long = Long.MIN_VALUE / 4
    private var lastSoftRestartAtMs: Long = Long.MIN_VALUE / 4
    private val recoveryTimestamps = ArrayDeque<Long>()
    private var healthySinceMs: Long = -1L

    fun canRecover(now: Long): Boolean {
        while (recoveryTimestamps.isNotEmpty() && now - recoveryTimestamps.first() > 300_000L) {
            recoveryTimestamps.removeFirst()
        }
        if (healthySinceMs >= 0L && now - healthySinceMs >= 180_000L) {
            recoveryTimestamps.clear()
        }
        if (recoveryTimestamps.size >= 4) return false

        val count = recoveryTimestamps.size
        val requiredCooldown = when (count) {
            0 -> 0L
            1 -> 15_000L
            2 -> 30_000L
            else -> 60_000L
        }
        return now - lastRecoveryAtMs >= requiredCooldown
    }

    fun wasRecentSoftRestart(now: Long = nowMs()): Boolean =
        lastSoftRestartAtMs > Long.MIN_VALUE / 8 &&
            (now - lastSoftRestartAtMs) < SOFT_RESTART_COOLDOWN_WINDOW_MS

    fun resolveKeepTunOpenForRecovery(requestedKeepTunOpen: Boolean, now: Long = nowMs()): Boolean {
        if (!requestedKeepTunOpen) return false
        return !wasRecentSoftRestart(now)
    }

    fun recordSoftRestart(now: Long = nowMs()) {
        lastSoftRestartAtMs = now
    }

    fun recordRecovery(now: Long) {
        healthySinceMs = -1L
        lastRecoveryAtMs = now
        recoveryTimestamps.addLast(now)
    }

    fun recordHealthy(now: Long) {
        if (healthySinceMs < 0L) {
            healthySinceMs = now
        } else if (now - healthySinceMs >= 180_000L) {
            recoveryTimestamps.clear()
        }
    }

    fun reset() {
        lastRecoveryAtMs = Long.MIN_VALUE / 4
        lastSoftRestartAtMs = Long.MIN_VALUE / 4
        recoveryTimestamps.clear()
        healthySinceMs = -1L
    }

    companion object {
        const val SOFT_RESTART_COOLDOWN_WINDOW_MS = 300_000L
    }
}

data class PostRestartValidationDecision(
    val shouldEscalateToStage2: Boolean,
    val reason: String
)

object PostRestartValidationPolicy {
    const val VALIDATION_TIMEOUT_MS = 15_000L

    fun evaluate(
        isConnectedState: Boolean,
        vpnNetworkValidated: Boolean,
        wasStage1SoftRestart: Boolean
    ): PostRestartValidationDecision {
        if (isConnectedState && vpnNetworkValidated) {
            return PostRestartValidationDecision(shouldEscalateToStage2 = false, reason = "validated")
        }
        val reason = when {
            !isConnectedState && !vpnNetworkValidated -> "state_not_connected_and_vpn_unvalidated"
            !isConnectedState -> "state_not_connected"
            else -> "vpn_network_unvalidated_within_15s"
        }
        return PostRestartValidationDecision(
            shouldEscalateToStage2 = wasStage1SoftRestart || !vpnNetworkValidated,
            reason = reason
        )
    }
}

/**
 * Fast probes: 6s timeout, every 5s (screen on) or 10s (screen off).
 * Warm-up period: first 60s after connection uses slow route thresholds, then fast thresholds.
 * Ignored when physical network is unvalidated or suspended.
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

    fun onProbeResult(
        success: Boolean,
        latencyMs: Int?,
        enabled: Boolean,
        connectInProgress: Boolean,
        isPaused: Boolean,
        isScreenOn: Boolean,
        failureLimit: Int = DEFAULT_FAILURE_LIMIT,
        rxGrew: Boolean = false,
        isPhysicalValidated: Boolean = true,
        sessionAgeMs: Long = 120_000L,
        route: RouteChain = RouteChain.SMART_AUTO,
        sensitivity: AutoHealSensitivity = AutoHealSensitivity.NORMAL
    ): ProbeResultDecision {
        if (!enabled || connectInProgress || isPaused) {
            return ProbeResultDecision(WatchdogTrigger.NONE, skipReason = "inactive_or_connecting")
        }

        if (!isPhysicalValidated) {
            return ProbeResultDecision(WatchdogTrigger.NONE, skipReason = "physical_unvalidated_or_suspended")
        }

        val effectiveFailureLimit = monitorFailureThreshold(
            route = route,
            profileFailureLimit = failureLimit,
            sessionAgeMs = sessionAgeMs,
            sensitivity = sensitivity
        )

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
        val threshold = effectiveFailureLimit.coerceAtLeast(1)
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
        const val DEFAULT_FAILURE_LIMIT = 2
        const val FAST_FAILURE_LIMIT = 2
        const val BATTERY_SAVER_FAILURE_LIMIT = 4
        const val PROBE_TIMEOUT_MS = 6_000L
        const val SLOW_PROBE_TIMEOUT_MS = 25_000L
        const val ALIVE_DATA_WINDOW_MS = 8_000L
        const val SLOW_ALIVE_DATA_WINDOW_MS = 20_000L
        const val PROBE_INTERVAL_SCREEN_ON_MS = 5_000L
        const val PROBE_INTERVAL_SCREEN_OFF_MS = 10_000L
        const val PROBE_INTERVAL_AGGRESSIVE_SCREEN_OFF_MS = 8_000L
        const val PROBE_INTERVAL_BATTERY_SCREEN_ON_MS = 12_000L
        const val PROBE_INTERVAL_BATTERY_SCREEN_OFF_MS = 25_000L
        const val SLOW_MIN_FAILURE_LIMIT = 5
        const val WARMUP_DURATION_MS = 60_000L
        const val MAX_DECISIONS = 5

        fun isSlowRoute(route: RouteChain): Boolean = route in setOf(
            RouteChain.PSIPHON_ONLY,
            RouteChain.AETHER_PSIPHON,
            RouteChain.PSIPHON_REVERSE,
            RouteChain.TOR_ONLY,
            RouteChain.AETHER_TOR,
            RouteChain.TOR_REVERSE
        )

        fun monitorProbeTimeoutMs(route: RouteChain, sessionAgeMs: Long = 120_000L): Long =
            if (isSlowRoute(route) && sessionAgeMs < WARMUP_DURATION_MS) SLOW_PROBE_TIMEOUT_MS else PROBE_TIMEOUT_MS

        fun monitorFailureThreshold(
            route: RouteChain,
            profileFailureLimit: Int,
            sessionAgeMs: Long = 120_000L,
            sensitivity: AutoHealSensitivity = AutoHealSensitivity.NORMAL
        ): Int {
            val base = profileFailureLimit.coerceAtLeast(1)
            val isSlowWarmup = isSlowRoute(route) && sessionAgeMs < WARMUP_DURATION_MS
            return when (sensitivity) {
                AutoHealSensitivity.AGGRESSIVE ->
                    if (isSlowWarmup) maxOf(base, SLOW_MIN_FAILURE_LIMIT - 1) else FAST_FAILURE_LIMIT
                AutoHealSensitivity.NORMAL ->
                    if (isSlowWarmup) maxOf(base, SLOW_MIN_FAILURE_LIMIT) else FAST_FAILURE_LIMIT
                AutoHealSensitivity.BATTERY_SAVER ->
                    if (isSlowWarmup) maxOf(base, SLOW_MIN_FAILURE_LIMIT + 1) else maxOf(base, BATTERY_SAVER_FAILURE_LIMIT)
            }
        }

        fun monitorProbeIntervalMs(
            isScreenOn: Boolean,
            sensitivity: AutoHealSensitivity = AutoHealSensitivity.NORMAL
        ): Long = when (sensitivity) {
            AutoHealSensitivity.AGGRESSIVE ->
                if (isScreenOn) PROBE_INTERVAL_SCREEN_ON_MS else PROBE_INTERVAL_AGGRESSIVE_SCREEN_OFF_MS
            AutoHealSensitivity.NORMAL ->
                if (isScreenOn) PROBE_INTERVAL_SCREEN_ON_MS else PROBE_INTERVAL_SCREEN_OFF_MS
            AutoHealSensitivity.BATTERY_SAVER ->
                if (isScreenOn) PROBE_INTERVAL_BATTERY_SCREEN_ON_MS else PROBE_INTERVAL_BATTERY_SCREEN_OFF_MS
        }

        fun monitorAliveWindowMs(route: RouteChain, sessionAgeMs: Long = 120_000L): Long =
            if (isSlowRoute(route) && sessionAgeMs < WARMUP_DURATION_MS) SLOW_ALIVE_DATA_WINDOW_MS else ALIVE_DATA_WINDOW_MS

        fun probeIntervalMs(
            sensitivity: AutoHealSensitivity,
            isScreenOn: Boolean,
            isPaused: Boolean
        ): Long? {
            if (isPaused) return null
            return monitorProbeIntervalMs(isScreenOn = isScreenOn, sensitivity = sensitivity)
        }
    }
}

data class DropSwitchDecision(
    val shouldSwitch: Boolean,
    val targetMasqueOverH2: Boolean,
    val useFreshScan: Boolean,
    val alternateGatewayPort: Int? = null,
    val alternateEndpointOverride: String? = null,
    val autoSwitched: Boolean = false,
    val reason: String
)

object DropCarrierPolicy {
    val H2_GATEWAY_IPS: List<String> = listOf(
        "162.159.198.1",
        "162.159.198.2",
        "162.159.199.1",
        "162.159.199.2"
    )
    val H2_ALTERNATE_GATEWAY_PORTS: List<Int> = listOf(443, 4500, 8443, 4443)

    fun decideOnEstablishedDrop(
        configuredRoute: RouteChain,
        activeRoute: RouteChain,
        protocol: app.novavpn.domain.model.AetherProtocol,
        currentMasqueOverH2: Boolean,
        quicViable: Boolean,
        currentEndpoint: String? = null,
        h2PortRotationIndex: Int = 0
    ): DropSwitchDecision {
        // Manual routes / carriers MUST NEVER switch silently.
        if (configuredRoute != RouteChain.SMART_AUTO) {
            return DropSwitchDecision(
                shouldSwitch = false,
                targetMasqueOverH2 = currentMasqueOverH2,
                useFreshScan = false,
                autoSwitched = false,
                reason = "manual_route_locked"
            )
        }
        val nonAlternatingRoute = activeRoute == RouteChain.PSIPHON_REVERSE ||
            activeRoute == RouteChain.TOR_REVERSE ||
            activeRoute == RouteChain.PSIPHON_ONLY ||
            activeRoute == RouteChain.TOR_ONLY ||
            activeRoute == RouteChain.FIREFOX
        val isMasqueTransport = protocol == app.novavpn.domain.model.AetherProtocol.MASQUE ||
            protocol == app.novavpn.domain.model.AetherProtocol.WARP_IN_MASQUE ||
            protocol == app.novavpn.domain.model.AetherProtocol.MASQUE_IN_MASQUE
        if (nonAlternatingRoute || !isMasqueTransport) {
            return DropSwitchDecision(
                shouldSwitch = false,
                targetMasqueOverH2 = currentMasqueOverH2,
                useFreshScan = true,
                autoSwitched = false,
                reason = "non_alternating_route_or_protocol"
            )
        }
        if (!currentMasqueOverH2) {
            // Established H3 session dropped -> flip H3 -> H2 + fresh scan.
            return DropSwitchDecision(
                shouldSwitch = true,
                targetMasqueOverH2 = true,
                useFreshScan = true,
                alternateGatewayPort = null,
                alternateEndpointOverride = null,
                autoSwitched = true,
                reason = "h3_to_h2"
            )
        }
        // Established H2 session dropped:
        // H2 -> H3 only if NetworkProfile says QUIC is viable; otherwise stay on H2 with another gateway port + fresh scan.
        if (quicViable) {
            return DropSwitchDecision(
                shouldSwitch = true,
                targetMasqueOverH2 = false,
                useFreshScan = true,
                alternateGatewayPort = null,
                alternateEndpointOverride = null,
                autoSwitched = true,
                reason = "h2_to_h3_quic_viable"
            )
        }
        val (host, currentPort) = parseHostAndPort(currentEndpoint)
        val candidatePorts = H2_ALTERNATE_GATEWAY_PORTS.filter { it != currentPort }
            .ifEmpty { H2_ALTERNATE_GATEWAY_PORTS }
        val nextPort = candidatePorts[h2PortRotationIndex.coerceAtLeast(0) % candidatePorts.size]
        val nextHost = host ?: H2_GATEWAY_IPS[h2PortRotationIndex.coerceAtLeast(0) % H2_GATEWAY_IPS.size]
        val formattedEndpoint = if (nextHost.contains(':') && !nextHost.startsWith("[")) {
            "[$nextHost]:$nextPort"
        } else {
            "$nextHost:$nextPort"
        }
        return DropSwitchDecision(
            shouldSwitch = true,
            targetMasqueOverH2 = true,
            useFreshScan = true,
            alternateGatewayPort = nextPort,
            alternateEndpointOverride = formattedEndpoint,
            autoSwitched = true,
            reason = "h2_alt_gateway_port_$nextPort"
        )
    }

    private fun parseHostAndPort(raw: String?): Pair<String?, Int?> {
        val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null to null
        if (clean.startsWith("[")) {
            val close = clean.indexOf(']')
            if (close > 1) {
                val host = clean.substring(1, close)
                val port = clean.substring(close + 1).removePrefix(":").toIntOrNull()
                return host to port
            }
        }
        val colon = clean.lastIndexOf(':')
        if (colon > 0 && clean.indexOf(':') == colon) {
            val host = clean.substring(0, colon)
            val port = clean.substring(colon + 1).toIntOrNull()
            return host to port
        }
        return null to null
    }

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
    const val STALL_NO_RX_MS = 12_000L
    const val STALL_PROBE_FAILURES = 2

    fun shouldTriggerStall(
        nowMs: Long,
        lastCoreProxyRxAtMs: Long,
        consecutiveProbeFailures: Int,
        isCoreProxyRxValid: Boolean = true
    ): Boolean {
        val elapsedNoRxMs = (nowMs - lastCoreProxyRxAtMs).coerceAtLeast(0L)
        val rxStalled = elapsedNoRxMs >= STALL_NO_RX_MS || !isCoreProxyRxValid
        return rxStalled && consecutiveProbeFailures >= STALL_PROBE_FAILURES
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
                    oldProfile.effectiveExitCountry != newProfile.effectiveExitCountry ||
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

data class ZeroRxEvaluation(
    val shouldTrigger: Boolean,
    val reason: String,
    val sessionAgeMs: Long,
    val txBps: Long,
    val rxBps: Long,
    val tunPathConfirmedDead: Boolean
)

class ZeroRxSafetyNet(
    private val warmupMs: Long = DEFAULT_WARMUP_MS,
    private val maxTriggersInWindow: Int = DEFAULT_MAX_TRIGGERS_IN_WINDOW,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val backoffScheduleMs: List<Long> = DEFAULT_BACKOFF_SCHEDULE_MS,
    private val txWithoutRxThresholdMs: Long = DEFAULT_TX_WITHOUT_RX_THRESHOLD_MS,
    private val txActiveBpsThreshold: Long = DEFAULT_TX_ACTIVE_BPS_THRESHOLD
) {
    private var txWithoutRxSinceMs: Long = -1L
    private var lastTriggerMs: Long = Long.MIN_VALUE / 4
    private val recentTriggersMs = ArrayDeque<Long>()

    fun reset() {
        txWithoutRxSinceMs = -1L
    }

    fun resetSession() {
        txWithoutRxSinceMs = -1L
        lastTriggerMs = Long.MIN_VALUE / 4
        recentTriggersMs.clear()
    }

    fun evaluate(
        nowElapsedMs: Long,
        isNormalConnected: Boolean,
        physicalHealthy: Boolean,
        rxBps: Long,
        txBps: Long = 0L,
        sessionAgeMs: Long = warmupMs,
        tunPathConfirmedDead: Boolean = false
    ): Boolean = evaluateDetailed(
        nowElapsedMs = nowElapsedMs,
        isNormalConnected = isNormalConnected,
        physicalHealthy = physicalHealthy,
        rxBps = rxBps,
        txBps = txBps,
        sessionAgeMs = sessionAgeMs,
        tunPathConfirmedDead = tunPathConfirmedDead
    ).shouldTrigger

    fun evaluateDetailed(
        nowElapsedMs: Long,
        isNormalConnected: Boolean,
        physicalHealthy: Boolean,
        rxBps: Long,
        txBps: Long = 0L,
        sessionAgeMs: Long = warmupMs,
        tunPathConfirmedDead: Boolean = false
    ): ZeroRxEvaluation {
        if (!isNormalConnected || !physicalHealthy || sessionAgeMs < warmupMs) {
            txWithoutRxSinceMs = -1L
            return ZeroRxEvaluation(
                shouldTrigger = false,
                reason = if (sessionAgeMs < warmupMs) "warmup_under_60s" else "not_connected_or_unhealthy",
                sessionAgeMs = sessionAgeMs,
                txBps = txBps,
                rxBps = rxBps,
                tunPathConfirmedDead = tunPathConfirmedDead
            )
        }

        val hasRxStream = rxBps == 0L
        if (rxBps > 0L) {
            txWithoutRxSinceMs = -1L
            return ZeroRxEvaluation(
                shouldTrigger = false,
                reason = "rx_active",
                sessionAgeMs = sessionAgeMs,
                txBps = txBps,
                rxBps = rxBps,
                tunPathConfirmedDead = tunPathConfirmedDead
            )
        }

        if (hasRxStream && txBps > txActiveBpsThreshold) {
            if (txWithoutRxSinceMs < 0L) {
                txWithoutRxSinceMs = nowElapsedMs
            }
        } else {
            txWithoutRxSinceMs = -1L
        }

        val txWithoutRxExpired = hasRxStream &&
            txWithoutRxSinceMs >= 0L &&
            (nowElapsedMs - txWithoutRxSinceMs) >= txWithoutRxThresholdMs

        // Trigger strictly on sufficient evidence: active TX (>2 KB/s) with 0 RX for 15s OR TunPathProbe 2-of-3 failure.
        // Idle traffic (tx == 0 && rx == 0 without TunPathProbe failure) MUST NEVER trigger.
        val evidenceReason = when {
            txWithoutRxExpired -> "tx_active_gt_2KBps_15s_zero_rx"
            tunPathConfirmedDead -> "tun_path_probe_2of3_dead"
            else -> null
        }

        if (evidenceReason == null) {
            return ZeroRxEvaluation(
                shouldTrigger = false,
                reason = "insufficient_evidence",
                sessionAgeMs = sessionAgeMs,
                txBps = txBps,
                rxBps = rxBps,
                tunPathConfirmedDead = tunPathConfirmedDead
            )
        }

        while (recentTriggersMs.isNotEmpty() && nowElapsedMs - recentTriggersMs.first() > windowMs) {
            recentTriggersMs.removeFirst()
        }
        if (recentTriggersMs.size >= maxTriggersInWindow) {
            return ZeroRxEvaluation(
                shouldTrigger = false,
                reason = "rate_limited_window_cap",
                sessionAgeMs = sessionAgeMs,
                txBps = txBps,
                rxBps = rxBps,
                tunPathConfirmedDead = tunPathConfirmedDead
            )
        }
        val backoffIdx = recentTriggersMs.size.coerceAtMost(backoffScheduleMs.lastIndex)
        val requiredCooldown = backoffScheduleMs.getOrElse(backoffIdx) { 60_000L }
        if (nowElapsedMs - lastTriggerMs < requiredCooldown) {
            return ZeroRxEvaluation(
                shouldTrigger = false,
                reason = "backoff_cooldown",
                sessionAgeMs = sessionAgeMs,
                txBps = txBps,
                rxBps = rxBps,
                tunPathConfirmedDead = tunPathConfirmedDead
            )
        }

        txWithoutRxSinceMs = if (hasRxStream && txBps > txActiveBpsThreshold) nowElapsedMs else -1L
        lastTriggerMs = nowElapsedMs
        recentTriggersMs.addLast(nowElapsedMs)
        return ZeroRxEvaluation(
            shouldTrigger = true,
            reason = evidenceReason,
            sessionAgeMs = sessionAgeMs,
            txBps = txBps,
            rxBps = rxBps,
            tunPathConfirmedDead = tunPathConfirmedDead
        )
    }

    companion object {
        const val DEFAULT_WARMUP_MS = 60_000L
        const val DEFAULT_TX_WITHOUT_RX_THRESHOLD_MS = 15_000L
        const val DEFAULT_TX_ACTIVE_BPS_THRESHOLD = 2_048L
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
