package app.novavpn.core.reconnect

import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AutoHealSensitivity
import app.novavpn.domain.model.ReconnectRequirement
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.service.NetworkTransportKind
import app.novavpn.service.PhysicalNetworkSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoHealWatchdogTest {

    @Test
    fun `8VPN monitor policy requires consecutive probe failures without RX and respects slow routes and warmup`() {
        var now = 100_000L
        val policy = AutoHealPolicy(nowMs = { now })

        // First failure does not drop (failure limit = 2 for fast probes)
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true, sessionAgeMs = 120_000L).trigger
        )

        // Second failure triggers RECOVER_DEAD after warmup
        val second = policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true, sessionAgeMs = 120_000L)
        assertEquals(WatchdogTrigger.RECOVER_DEAD, second.trigger)

        // Unvalidated network ignores probe failure
        val unval = policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true, isPhysicalValidated = false)
        assertEquals(WatchdogTrigger.NONE, unval.trigger)
        assertEquals("physical_unvalidated_or_suspended", unval.skipReason)

        // Slow routes in warmup enforce >=5 failures
        val warmupPolicy = AutoHealPolicy(nowMs = { now })
        repeat(4) {
            assertEquals(
                WatchdogTrigger.NONE,
                warmupPolicy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true, sessionAgeMs = 10_000L, route = RouteChain.PSIPHON_ONLY).trigger
            )
        }
        val fifth = warmupPolicy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true, sessionAgeMs = 10_000L, route = RouteChain.PSIPHON_ONLY)
        assertEquals(WatchdogTrigger.RECOVER_DEAD, fifth.trigger)

        assertEquals(25_000L, AutoHealPolicy.monitorProbeTimeoutMs(RouteChain.PSIPHON_REVERSE, sessionAgeMs = 30_000L))
        assertEquals(6_000L, AutoHealPolicy.monitorProbeTimeoutMs(RouteChain.PSIPHON_REVERSE, sessionAgeMs = 90_000L))
        assertEquals(5_000L, AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = true))
        assertEquals(10_000L, AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = false))
        assertEquals(8_000L, AutoHealPolicy.monitorAliveWindowMs(RouteChain.TOR_REVERSE, sessionAgeMs = 120_000L))
    }

    @Test
    fun `DeadTunnelRecoveryTracker enforces anti-loop rate limiter and cooldowns`() {
        var now = 100_000L
        val tracker = DeadTunnelRecoveryTracker(nowMs = { now })

        assertTrue(tracker.canRecover(now))
        tracker.recordRecovery(now)

        // Within cooldown (15s for 2nd) -> cannot recover
        assertFalse(tracker.canRecover(now + 5_000L))

        // After cooldown -> can recover
        assertTrue(tracker.canRecover(now + 20_000L))
        tracker.recordRecovery(now + 20_000L)

        // Max 4 in 5m cap
        tracker.recordRecovery(now + 40_000L)
        tracker.recordRecovery(now + 60_000L)
        assertFalse(tracker.canRecover(now + 70_000L))
    }

    @Test
    fun `auto heal keeps last 5 decisions and uses fixed interval based on screen state`() {
        var now = 1_000L
        val policy = AutoHealPolicy(nowMs = { now })
        repeat(7) { i ->
            now += 1_000L
            policy.recordDecision(reason = "r$i", stepTaken = "s$i", outcome = "ok", latencyMs = 100 + i)
        }
        val stored = policy.recentDecisions()
        assertEquals(5, stored.size)
        assertEquals("r2", stored.first().reason)
        assertEquals("r6", stored.last().reason)

        assertNull(AutoHealPolicy.probeIntervalMs(AutoHealSensitivity.NORMAL, isScreenOn = true, isPaused = true))
        assertEquals(5_000L, AutoHealPolicy.probeIntervalMs(AutoHealSensitivity.AGGRESSIVE, isScreenOn = true, isPaused = false))
        assertEquals(10_000L, AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = false))
    }

    @Test
    fun `TunFailoverTracker enforces 60s cooldown and locks session on second failure in 10 min`() {
        var now = 500_000L
        val tracker = TunFailoverTracker(nowMs = { now })

        val d1 = tracker.recordFailureAndDecideSwitch(
            failingEngine = TunEngineType.SING_BOX_LIBBOX,
            singBoxAvailable = true,
            reason = "checkConfig failed"
        )
        assertTrue(d1 is TunFailoverDecision.SwitchTo)
        val sw1 = d1 as TunFailoverDecision.SwitchTo
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, sw1.targetEngine)
        assertEquals("sing-box failed, switched to hev-socks5-tunnel", sw1.toastMessage)
        assertFalse(sw1.lockedForSession)
        assertNull(tracker.sessionLockedEngine)

        now += 15_000L
        val d2 = tracker.recordFailureAndDecideSwitch(
            failingEngine = TunEngineType.HEV_SOCKS5_TUNNEL,
            singBoxAvailable = true,
            reason = "stalled"
        )
        assertTrue(d2 is TunFailoverDecision.KeepCurrent)

        now += 70_000L
        val d3 = tracker.recordFailureAndDecideSwitch(
            failingEngine = TunEngineType.SING_BOX_LIBBOX,
            singBoxAvailable = true,
            reason = "second panic"
        )
        assertTrue(d3 is TunFailoverDecision.SwitchTo)
        assertTrue((d3 as TunFailoverDecision.SwitchTo).lockedForSession)
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, tracker.sessionLockedEngine)
        assertEquals(
            TunEnginePreference.HEV_SOCKS5_ONLY,
            tracker.effectivePreferenceForSession(TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV, singBoxAvailable = true)
        )
    }

    @Test
    fun `NetworkIdentityPolicy ignores churn on same link and reconnects immediately on 8VPN physical switch`() {
        var now = 10_000L
        val policy = NetworkIdentityPolicy(elapsedMs = { now })
        val wifiA = PhysicalNetworkSnapshot(networkHandle = 101L, transport = NetworkTransportKind.WIFI, interfaceName = "wlan0")
        val mobile = PhysicalNetworkSnapshot(networkHandle = 202L, transport = NetworkTransportKind.CELLULAR, interfaceName = "rmnet0")

        policy.onConnected(wifiA)
        assertEquals(NetworkIdentityAction.NoOp, policy.onNetworkEvaluated(wifiA, isValidated = true))

        val immediateSwitch = policy.onNetworkEvaluated(mobile, isValidated = true)
        assertTrue(immediateSwitch is NetworkIdentityAction.TriggerReconnect)

        val lost = policy.onNetworkLost(hasAnyRemainingInternet = false)
        assertEquals(NetworkIdentityAction.EnterWaitingForNetwork, lost)
        val restored = policy.onNetworkEvaluated(wifiA, isValidated = true)
        assertTrue(restored is NetworkIdentityAction.TriggerReconnect)
    }

    @Test
    fun `SessionDurationTracker preserves single session across pause resume and engine switch`() {
        var elapsed = 10_000L
        var wall = 1_700_000_000_000L
        val tracker = SessionDurationTracker(elapsedMs = { elapsed }, wallMs = { wall })

        tracker.onConnected(RouteChain.SMART_AUTO, TunEngineType.SING_BOX_LIBBOX)
        elapsed += 12_000L
        tracker.onEngineSwitched(TunEngineType.HEV_SOCKS5_TUNNEL)
        tracker.onPaused()
        elapsed += 30_000L
        tracker.onConnected(RouteChain.SMART_AUTO, TunEngineType.HEV_SOCKS5_TUNNEL)
        elapsed += 8_000L

        assertEquals(20L, tracker.currentUptimeSeconds())
        val finished = tracker.finishAndReset()
        assertNotNull(finished)
        assertEquals(20L, finished!!.durationSec)
        assertEquals(TunEngineType.HEV_SOCKS5_TUNNEL, finished.tunEngine)
        assertFalse(tracker.isActive)
    }

    @Test
    fun `SettingsReconnectPolicy distinguishes none vs tun-only vs core restart`() {
        val baseSettings = AppSettings()
        val baseProfile = VpnProfile(id = "p1", name = "Aether", mtu = 1280)

        assertEquals(
            ReconnectRequirement.NONE,
            SettingsReconnectPolicy.requiresReconnect(baseSettings, baseSettings.copy(autoHealEnabled = false), baseProfile, baseProfile)
        )
        assertEquals(
            ReconnectRequirement.RESTART_TUN_ONLY,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings.copy(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY),
                baseProfile,
                baseProfile
            )
        )
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings.copy(vpnMode = VpnMode.PROXY_ONLY),
                baseProfile,
                baseProfile
            )
        )
    }

    @Test
    fun `StallDetector requires 12s without core proxy RX and 2 consecutive failed probes before triggering`() {
        val lastRxAt = 10_000L
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 11_999L, lastCoreProxyRxAtMs = lastRxAt, consecutiveProbeFailures = 2))
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 12_000L, lastCoreProxyRxAtMs = lastRxAt, consecutiveProbeFailures = 1))
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 15_000L, lastCoreProxyRxAtMs = lastRxAt, consecutiveProbeFailures = 0))
        assertTrue(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 12_000L, lastCoreProxyRxAtMs = lastRxAt, consecutiveProbeFailures = 2))
        assertTrue(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 20_000L, lastCoreProxyRxAtMs = lastRxAt, consecutiveProbeFailures = 3))
    }

    @Test
    fun `NetworkIdentityPolicy evaluateWithLinkTracker bypasses same-handle NoOp on LinkRecovered`() {
        var now = 10_000L
        val policy = NetworkIdentityPolicy(elapsedMs = { now })
        val cell = PhysicalNetworkSnapshot(networkHandle = 555L, transport = NetworkTransportKind.CELLULAR, interfaceName = "rmnet0")
        policy.onConnected(cell)

        assertEquals(NetworkIdentityAction.NoOp, policy.onNetworkEvaluated(cell, isValidated = true))

        val recovered = NetworkLinkTracker.Event.LinkRecovered(downForMs = 8_000L, reason = "link_validated_and_unsuspended")
        val action = policy.evaluateWithLinkTracker(cell, isValidated = true, linkEvent = recovered)
        assertTrue(action is NetworkIdentityAction.TriggerReconnect)
        assertTrue((action as NetworkIdentityAction.TriggerReconnect).reason.startsWith("link_recovered:"))
    }

    @Test
    fun `ZeroRxSafetyNet never triggers on idle tx=0 rx=0 and respects 60s warmup after start or restart`() {
        val net = ZeroRxSafetyNet()
        var now = 10_000L

        // Idle traffic (tx=0, rx=0) NEVER triggers even well past 60s
        for (sec in 0..180 step 5) {
            val eval = net.evaluateDetailed(
                nowElapsedMs = now + sec * 1_000L,
                isNormalConnected = true,
                physicalHealthy = true,
                rxBps = 0L,
                txBps = 0L,
                sessionAgeMs = sec * 1_000L,
                tunPathConfirmedDead = false
            )
            assertFalse("Idle tx=0, rx=0 must never trigger at ${sec}s", eval.shouldTrigger)
        }

        // During 60s warmup (e.g. 27s after restart), even active TX or TunPathProbe death does NOT trigger
        val warmupEval = net.evaluateDetailed(
            nowElapsedMs = now + 200_000L,
            isNormalConnected = true,
            physicalHealthy = true,
            rxBps = 0L,
            txBps = 8_192L,
            sessionAgeMs = 27_000L,
            tunPathConfirmedDead = true
        )
        assertFalse(warmupEval.shouldTrigger)
        assertEquals("warmup_under_60s", warmupEval.reason)

        // Past 60s warmup, TunPathProbe 2-of-3 confirmed dead triggers with clear reason
        val tunDeadEval = net.evaluateDetailed(
            nowElapsedMs = now + 205_000L,
            isNormalConnected = true,
            physicalHealthy = true,
            rxBps = 0L,
            txBps = 0L,
            sessionAgeMs = 60_000L,
            tunPathConfirmedDead = true
        )
        assertTrue(tunDeadEval.shouldTrigger)
        assertEquals("tun_path_probe_2of3_dead", tunDeadEval.reason)
    }

    @Test
    fun `ZeroRxSafetyNet triggers at 15s when txBps exceeds 2 KBps with rx=0 after 60s warmup and resets when rx grows`() {
        val net = ZeroRxSafetyNet()
        var now = 50_000L

        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L, txBps = 4_096L, sessionAgeMs = 65_000L))
        now += 14_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L, txBps = 4_096L, sessionAgeMs = 79_000L))
        now += 1_500L
        val triggered = net.evaluateDetailed(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L, txBps = 4_096L, sessionAgeMs = 80_500L)
        assertTrue(triggered.shouldTrigger)
        assertEquals("tx_active_gt_2KBps_15s_zero_rx", triggered.reason)

        // Positive RX or unavailable RX resets timer; low TX (<= 2048 B/s) does NOT trigger
        now += 20_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = -1L, txBps = 8_192L, sessionAgeMs = 100_500L))
        now += 1_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 512L, txBps = 8_192L, sessionAgeMs = 101_500L))
        now += 16_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L, txBps = 1_500L, sessionAgeMs = 117_500L))
    }

    @Test
    fun `DeadTunnelRecoveryTracker blocks two consecutive soft restarts within 5m and PostRestartValidationPolicy escalates unvalidated VPN to stage2`() {
        var now = 100_000L
        val tracker = DeadTunnelRecoveryTracker(nowMs = { now })

        // First soft restart is allowed
        assertTrue(tracker.resolveKeepTunOpenForRecovery(requestedKeepTunOpen = true, now = now))
        tracker.recordSoftRestart(now)

        // Second soft restart within 5 minutes is blocked -> forces Stage 2 (keepTunOpen=false)
        assertFalse(tracker.resolveKeepTunOpenForRecovery(requestedKeepTunOpen = true, now = now + 30_000L))
        assertFalse(tracker.resolveKeepTunOpenForRecovery(requestedKeepTunOpen = true, now = now + DeadTunnelRecoveryTracker.SOFT_RESTART_COOLDOWN_WINDOW_MS - 1L))

        // After 5-minute window expires, soft restart is permitted again
        assertTrue(tracker.resolveKeepTunOpenForRecovery(requestedKeepTunOpen = true, now = now + DeadTunnelRecoveryTracker.SOFT_RESTART_COOLDOWN_WINDOW_MS))

        // Post-restart validation failure (no NET_CAPABILITY_VALIDATED within 15s) -> Stage 2
        val unvalidatedDecision = PostRestartValidationPolicy.evaluate(
            isConnectedState = true,
            vpnNetworkValidated = false,
            wasStage1SoftRestart = true
        )
        assertTrue(unvalidatedDecision.shouldEscalateToStage2)
        assertEquals("vpn_network_unvalidated_within_15s", unvalidatedDecision.reason)

        // Validated connected state -> stays connected, no escalation
        val okDecision = PostRestartValidationPolicy.evaluate(
            isConnectedState = true,
            vpnNetworkValidated = true,
            wasStage1SoftRestart = true
        )
        assertFalse(okDecision.shouldEscalateToStage2)
    }

    @Test
    fun `DeadTunnelRecoveryTracker resets cap after 3 minutes of continuous health`() {
        val tracker = DeadTunnelRecoveryTracker(nowMs = { 10_000L })
        val timestamps = listOf(10_000L, 25_000L, 55_000L, 115_000L)
        for (t in timestamps) {
            assertTrue(tracker.canRecover(t))
            tracker.recordRecovery(t)
        }
        val checkAt = 115_001L
        // 4 recoveries within 5m hits the cap
        assertFalse(tracker.canRecover(checkAt))

        // At +179s (< 180s continuous health, still < 300s from first recovery at 10s), still blocked
        tracker.recordHealthy(checkAt)
        assertFalse(tracker.canRecover(checkAt + 179_000L))

        // Continuous health for >= 3 minutes clears history even though < 5m from 10_000L
        tracker.recordHealthy(checkAt + 180_000L)
        assertTrue(tracker.canRecover(checkAt + 180_000L))
    }

    @Test
    fun `AutoHealSensitivity configures intervals and consecutive failure thresholds distinctly`() {
        assertEquals(
            8_000L,
            AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = false, sensitivity = AutoHealSensitivity.AGGRESSIVE)
        )
        assertEquals(
            12_000L,
            AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = true, sensitivity = AutoHealSensitivity.BATTERY_SAVER)
        )
        assertEquals(
            25_000L,
            AutoHealPolicy.monitorProbeIntervalMs(isScreenOn = false, sensitivity = AutoHealSensitivity.BATTERY_SAVER)
        )
        assertEquals(
            4,
            AutoHealPolicy.monitorFailureThreshold(
                route = RouteChain.AETHER,
                profileFailureLimit = 2,
                sessionAgeMs = 120_000L,
                sensitivity = AutoHealSensitivity.BATTERY_SAVER
            )
        )

        var now = 200_000L
        val batteryPolicy = AutoHealPolicy(nowMs = { now })
        repeat(3) {
            assertEquals(
                WatchdogTrigger.NONE,
                batteryPolicy.onProbeResult(
                    success = false,
                    latencyMs = null,
                    enabled = true,
                    connectInProgress = false,
                    isPaused = false,
                    isScreenOn = true,
                    sessionAgeMs = 120_000L,
                    sensitivity = AutoHealSensitivity.BATTERY_SAVER
                ).trigger
            )
        }
        val fourth = batteryPolicy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true,
            sessionAgeMs = 120_000L,
            sensitivity = AutoHealSensitivity.BATTERY_SAVER
        )
        assertEquals(WatchdogTrigger.RECOVER_DEAD, fourth.trigger)
    }

    @Test
    fun `DropCarrierPolicy decideOnEstablishedDrop flips SMART_AUTO only and never switches manual routes`() {
        // 1. SMART_AUTO H3 drop -> flip H3 -> H2 + fresh scan
        val h3Drop = DropCarrierPolicy.decideOnEstablishedDrop(
            configuredRoute = RouteChain.SMART_AUTO,
            activeRoute = RouteChain.AETHER,
            protocol = app.novavpn.domain.model.AetherProtocol.MASQUE,
            currentMasqueOverH2 = false,
            quicViable = true,
            currentEndpoint = "162.159.198.1:443"
        )
        assertTrue(h3Drop.shouldSwitch)
        assertTrue(h3Drop.targetMasqueOverH2)
        assertTrue(h3Drop.useFreshScan)
        assertTrue(h3Drop.autoSwitched)
        assertEquals("h3_to_h2", h3Drop.reason)

        // 2. SMART_AUTO H2 drop when QUIC is viable -> flip H2 -> H3 + fresh scan
        val h2DropWithQuic = DropCarrierPolicy.decideOnEstablishedDrop(
            configuredRoute = RouteChain.SMART_AUTO,
            activeRoute = RouteChain.AETHER_PSIPHON,
            protocol = app.novavpn.domain.model.AetherProtocol.WARP_IN_MASQUE,
            currentMasqueOverH2 = true,
            quicViable = true,
            currentEndpoint = "162.159.198.1:443"
        )
        assertTrue(h2DropWithQuic.shouldSwitch)
        assertFalse(h2DropWithQuic.targetMasqueOverH2)
        assertTrue(h2DropWithQuic.useFreshScan)
        assertTrue(h2DropWithQuic.autoSwitched)
        assertEquals("h2_to_h3_quic_viable", h2DropWithQuic.reason)

        // 3. SMART_AUTO H2 drop when QUIC is NOT viable -> stay H2 on another gateway port + fresh scan
        val h2DropNoQuic = DropCarrierPolicy.decideOnEstablishedDrop(
            configuredRoute = RouteChain.SMART_AUTO,
            activeRoute = RouteChain.AETHER,
            protocol = app.novavpn.domain.model.AetherProtocol.MASQUE,
            currentMasqueOverH2 = true,
            quicViable = false,
            currentEndpoint = "162.159.198.1:443",
            h2PortRotationIndex = 0
        )
        assertTrue(h2DropNoQuic.shouldSwitch)
        assertTrue(h2DropNoQuic.targetMasqueOverH2)
        assertTrue(h2DropNoQuic.useFreshScan)
        assertTrue(h2DropNoQuic.autoSwitched)
        assertNotNull(h2DropNoQuic.alternateGatewayPort)
        assertTrue(h2DropNoQuic.alternateGatewayPort != 443)
        assertEquals("162.159.198.1:${h2DropNoQuic.alternateGatewayPort}", h2DropNoQuic.alternateEndpointOverride)

        // 4. Manual route NEVER switches silently
        val manualDrop = DropCarrierPolicy.decideOnEstablishedDrop(
            configuredRoute = RouteChain.AETHER,
            activeRoute = RouteChain.AETHER,
            protocol = app.novavpn.domain.model.AetherProtocol.MASQUE,
            currentMasqueOverH2 = false,
            quicViable = false,
            currentEndpoint = "162.159.198.1:443"
        )
        assertFalse(manualDrop.shouldSwitch)
        assertFalse(manualDrop.autoSwitched)
        assertFalse(manualDrop.targetMasqueOverH2)
        assertEquals("manual_route_locked", manualDrop.reason)
    }
}
