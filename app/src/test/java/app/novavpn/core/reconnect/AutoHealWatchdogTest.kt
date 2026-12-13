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
    fun `8VPN monitor policy requires consecutive probe failures without RX and respects slow routes`() {
        var now = 100_000L
        val policy = AutoHealPolicy(nowMs = { now })

        // First two failures do not drop
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true).trigger
        )
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true).trigger
        )

        // Probe failure when RX bytes grew resets failure streak and keeps alive
        val rxAlive = policy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true,
            rxGrew = true
        )
        assertEquals(WatchdogTrigger.NONE, rxAlive.trigger)
        assertEquals("data_flowing", rxAlive.skipReason)
        assertEquals(0, policy.consecutiveFailures)

        // Three consecutive dead probes trigger RECOVER_DEAD
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true).trigger
        )
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true).trigger
        )
        val third = policy.onProbeResult(success = false, latencyMs = null, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        assertEquals(WatchdogTrigger.RECOVER_DEAD, third.trigger)

        // Slow routes (Psiphon/Tor/reverse) enforce >=5 failures, 25s timeout, >=8s interval, 20s RX alive window
        assertTrue(AutoHealPolicy.isSlowRoute(RouteChain.PSIPHON_REVERSE))
        assertTrue(AutoHealPolicy.isSlowRoute(RouteChain.TOR_REVERSE))
        assertEquals(5, AutoHealPolicy.monitorFailureThreshold(RouteChain.AETHER_PSIPHON, 3))
        assertEquals(25_000L, AutoHealPolicy.monitorProbeTimeoutMs(RouteChain.PSIPHON_REVERSE))
        assertEquals(8_000L, AutoHealPolicy.monitorProbeIntervalMs(RouteChain.TOR_ONLY, 5))
        assertEquals(20_000L, AutoHealPolicy.monitorAliveWindowMs(RouteChain.TOR_REVERSE))
    }

    @Test
    fun `monitor never triggers quality restarts from traffic bytes alone`() {
        var now = 1_000_000L
        val policy = AutoHealPolicy(nowMs = { now })

        assertEquals(
            WatchdogTrigger.NONE,
            policy.onTrafficBytes(txBytes = 1000L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        )
        now += 20_000L
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onTrafficBytes(txBytes = 9000L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        )
    }

    @Test
    fun `auto heal keeps last 5 decisions and uses fixed 5s interval unless paused`() {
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
        assertEquals(5_000L, AutoHealPolicy.probeIntervalMs(AutoHealSensitivity.BATTERY_SAVER, isScreenOn = false, isPaused = false))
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

        // Within 60s -> cooldown
        now += 15_000L
        val d2 = tracker.recordFailureAndDecideSwitch(
            failingEngine = TunEngineType.HEV_SOCKS5_TUNNEL,
            singBoxAvailable = true,
            reason = "stalled"
        )
        assertTrue(d2 is TunFailoverDecision.KeepCurrent)

        // Second sing-box failure after cooldown locks session to HEV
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
        // Same physical network churn -> NoOp
        assertEquals(NetworkIdentityAction.NoOp, policy.onNetworkEvaluated(wifiA, isValidated = true))

        // Different validated network triggers immediate quick reconnect under default 8VPN settleMs = 0L
        val immediateSwitch = policy.onNetworkEvaluated(mobile, isValidated = true)
        assertTrue(immediateSwitch is NetworkIdentityAction.TriggerReconnect)

        // Losing all networks transitions through waiting mode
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
        elapsed += 30_000L // paused time excluded from active uptime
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
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings,
                baseProfile.copy(psiphonRegion = "AUTO"),
                baseProfile.copy(psiphonRegion = "NL")
            )
        )
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings,
                baseProfile.copy(masqueSni = "chatgpt.com"),
                baseProfile.copy(masqueSni = "www.cloudflare.com")
            )
        )
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings,
                baseProfile,
                baseProfile.copy(exitCountryH3 = "DE")
            )
        )
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings,
                baseProfile,
                baseProfile.copy(goolNat64 = "NL")
            )
        )
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                baseSettings,
                baseSettings,
                baseProfile,
                baseProfile.copy(opener = "stun")
            )
        )
    }

    @Test
    fun `StallDetector requires 15s without RX and 2 consecutive failed probes before triggering`() {
        val lastRxAt = 10_000L
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 14_999L, lastRxAtMs = lastRxAt, consecutiveProbeFailures = 2))
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 15_000L, lastRxAtMs = lastRxAt, consecutiveProbeFailures = 1))
        assertFalse(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 20_000L, lastRxAtMs = lastRxAt, consecutiveProbeFailures = 0))
        assertTrue(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 15_000L, lastRxAtMs = lastRxAt, consecutiveProbeFailures = 2))
        assertTrue(StallDetector.shouldTriggerStall(nowMs = lastRxAt + 30_000L, lastRxAtMs = lastRxAt, consecutiveProbeFailures = 3))
    }

    @Test
    fun `NetworkIdentityPolicy evaluateWithLinkTracker bypasses same-handle NoOp on LinkRecovered`() {
        var now = 10_000L
        val policy = NetworkIdentityPolicy(elapsedMs = { now })
        val cell = PhysicalNetworkSnapshot(networkHandle = 555L, transport = NetworkTransportKind.CELLULAR, interfaceName = "rmnet0")
        policy.onConnected(cell)

        // Normal evaluation on same handle returns NoOp
        assertEquals(NetworkIdentityAction.NoOp, policy.onNetworkEvaluated(cell, isValidated = true))

        // LinkRecovered on the exact same handle bypasses NoOp and triggers reconnect
        val recovered = NetworkLinkTracker.Event.LinkRecovered(downForMs = 8_000L, reason = "link_validated_and_unsuspended")
        val action = policy.evaluateWithLinkTracker(cell, isValidated = true, linkEvent = recovered)
        assertTrue(action is NetworkIdentityAction.TriggerReconnect)
        assertTrue((action as NetworkIdentityAction.TriggerReconnect).reason.startsWith("link_recovered:"))
    }

    @Test
    fun `ZeroRxSafetyNet triggers after 25s with rx=0 on healthy network and enforces backoff plus 3-per-5m cap`() {
        val net = ZeroRxSafetyNet()
        var now = 10_000L

        // Start zero-rx window
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L))
        now += 24_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L))
        now += 1_000L
        assertTrue(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // trigger #1 at 35_000

        // Unhealthy physical network resets window without triggering
        now += 26_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = false, rxBps = 0L))

        // Trigger #2 requires >= 25s zero-rx AND >= 30s backoff since trigger #1
        now += 1_000L
        assertFalse(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L))
        now += 25_000L
        assertTrue(net.evaluate(nowElapsedMs = now, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // #2

        val t2Net = ZeroRxSafetyNet()
        var t = 0L
        assertFalse(t2Net.evaluate(t, isNormalConnected = true, physicalHealthy = true, rxBps = 0L))
        t += 25_000L
        assertTrue(t2Net.evaluate(t, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // #1 @ 25s
        t += 30_000L
        assertTrue(t2Net.evaluate(t, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // #2 @ 55s (30s backoff >= 25s stall)
        t += 60_000L
        assertTrue(t2Net.evaluate(t, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // #3 @ 115s
        t += 70_000L
        assertFalse(t2Net.evaluate(t, isNormalConnected = true, physicalHealthy = true, rxBps = 0L)) // capped at 3 in 5 min
    }
}
