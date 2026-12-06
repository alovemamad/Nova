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
    fun `two consecutive probe failures or fast signal plus one failure trigger RECOVER_DEAD with 60s cooldown`() {
        var now = 100_000L
        val policy = AutoHealPolicy(nowMs = { now })

        // First probe failure waits for confirmation
        val first = policy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true
        )
        assertEquals(WatchdogTrigger.NONE, first.trigger)

        // Second failure triggers dead recovery
        val second = policy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true
        )
        assertEquals(WatchdogTrigger.RECOVER_DEAD, second.trigger)

        // Within 60s cooldown, fast signal + failure is rate-limited
        now += 20_000L
        policy.onFastSignal("EOF")
        val cooled = policy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true
        )
        assertEquals(WatchdogTrigger.NONE, cooled.trigger)
        assertEquals("rate_limited_60s", cooled.skipReason)

        // After 60s cooldown, fast signal + 1 failure triggers immediately
        now += 50_000L
        policy.onFastSignal("core_exit")
        val immediate = policy.onProbeResult(
            success = false,
            latencyMs = null,
            enabled = true,
            connectInProgress = false,
            isPaused = false,
            isScreenOn = true
        )
        assertEquals(WatchdogTrigger.RECOVER_DEAD, immediate.trigger)
    }

    @Test
    fun `TX growing with RX zero for 8s triggers OPTIMIZE_QUALITY only when screen is on`() {
        var now = 1_000_000L
        val policy = AutoHealPolicy(nowMs = { now })

        // Baseline sample
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onTrafficBytes(txBytes = 1000L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        )

        // TX grows, RX stays flat at t0
        now += 1_000L
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onTrafficBytes(txBytes = 2000L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        )

        // 8s later with screen off: suppressed
        now += AutoHealPolicy.STALL_THRESHOLD_MS + 100L
        assertEquals(
            WatchdogTrigger.NONE,
            policy.onTrafficBytes(txBytes = 3500L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = false)
        )

        // With screen on: triggers optimization
        assertEquals(
            WatchdogTrigger.OPTIMIZE_QUALITY,
            policy.onTrafficBytes(txBytes = 4200L, rxBytes = 5000L, enabled = true, connectInProgress = false, isPaused = false, isScreenOn = true)
        )
    }

    @Test
    fun `auto heal keeps last 5 decisions and computes probe intervals per sensitivity`() {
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
        assertEquals(12_000L, AutoHealPolicy.probeIntervalMs(AutoHealSensitivity.AGGRESSIVE, isScreenOn = true, isPaused = false))
        assertEquals(120_000L, AutoHealPolicy.probeIntervalMs(AutoHealSensitivity.BATTERY_SAVER, isScreenOn = false, isPaused = false))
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
    fun `NetworkIdentityPolicy ignores churn on same link and settles 1500ms on physical switch`() {
        var now = 10_000L
        val policy = NetworkIdentityPolicy(elapsedMs = { now })
        val wifiA = PhysicalNetworkSnapshot(networkHandle = 101L, transport = NetworkTransportKind.WIFI, interfaceName = "wlan0")
        val mobile = PhysicalNetworkSnapshot(networkHandle = 202L, transport = NetworkTransportKind.CELLULAR, interfaceName = "rmnet0")

        policy.onConnected(wifiA)
        // Same physical network churn -> NoOp
        assertEquals(NetworkIdentityAction.NoOp, policy.onNetworkEvaluated(wifiA, isValidated = true))

        // Different validated network -> settle 1500ms first
        val firstChange = policy.onNetworkEvaluated(mobile, isValidated = true)
        assertTrue(firstChange is NetworkIdentityAction.ScheduleIdentityConfirm)

        now += 1_500L
        val settled = policy.onNetworkEvaluated(mobile, isValidated = true)
        assertTrue(settled is NetworkIdentityAction.TriggerReconnect)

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
    }

    @Test
    fun `SettingsReconnectPolicy avoids reconnect loop when persisting AUTO winner matching active session region`() {
        val settings = AppSettings()
        val autoProfile = VpnProfile(id = "p1", name = "Aether+Psiphon", psiphonRegion = "AUTO")
        val winnerProfile = autoProfile.copy(psiphonRegion = "NL")

        // When active session is already using NL, saving AUTO -> NL requires NO reconnect
        assertEquals(
            ReconnectRequirement.NONE,
            SettingsReconnectPolicy.requiresReconnect(
                oldSettings = settings,
                newSettings = settings,
                oldProfile = autoProfile,
                newProfile = winnerProfile,
                activeSessionPsiphonRegion = "NL"
            )
        )

        // When user explicitly picks a different region (DE) while session is on NL -> RESTART_CORE
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                oldSettings = settings,
                newSettings = settings,
                oldProfile = autoProfile,
                newProfile = autoProfile.copy(psiphonRegion = "DE"),
                activeSessionPsiphonRegion = "NL"
            )
        )

        // When no active session region is recorded -> RESTART_CORE
        assertEquals(
            ReconnectRequirement.RESTART_CORE,
            SettingsReconnectPolicy.requiresReconnect(
                oldSettings = settings,
                newSettings = settings,
                oldProfile = autoProfile,
                newProfile = winnerProfile,
                activeSessionPsiphonRegion = null
            )
        )
    }
}
