package app.novavpn.service

import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoConnectDeciderTest {

    @Test
    fun `evaluates boot rule successfully when enabled and permitted`() {
        val settings = AutoConnectSettings(startOnBoot = true)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.BOOT,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertTrue(decision.shouldConnect)
        assertEquals("boot", decision.matchedRule)
    }

    @Test
    fun `suppresses auto-connect during 10-minute user stopped cooldown`() {
        val settings = AutoConnectSettings(onWifi = true)
        val now = 500_000L
        val userStoppedAt = 100_000L // 400 seconds ago (< 10 min)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            userStoppedAtMs = userStoppedAt,
            nowMs = now,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(decision.shouldConnect)
        assertEquals(AutoConnectSkipReason.USER_STOPPED_COOLDOWN, decision.skipReason)
    }

    @Test
    fun `connects on validated Wi-Fi without needing SSID or location permission`() {
        val settings = AutoConnectSettings(onWifi = true)
        val notOnWifi = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = false,
            hasValidatedCellular = true,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(notOnWifi.shouldConnect)
        assertEquals(AutoConnectSkipReason.NOT_ON_WIFI, notOnWifi.skipReason)

        val onWifi = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            hasValidatedCellular = false,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertTrue(onWifi.shouldConnect)
        assertEquals("wifi", onWifi.matchedRule)
        assertTrue(AutoConnectDecider.toPersianSummary(onWifi).contains("Wi‑Fi"))
    }

    @Test
    fun `connects on validated cellular when onCellular is enabled`() {
        val settings = AutoConnectSettings(onCellular = true)
        val notOnCellular = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            hasValidatedCellular = false,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(notOnCellular.shouldConnect)
        assertEquals(AutoConnectSkipReason.NOT_ON_CELLULAR, notOnCellular.skipReason)

        val onCellular = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = false,
            hasValidatedCellular = true,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertTrue(onCellular.shouldConnect)
        assertEquals("cellular", onCellular.matchedRule)
        assertTrue(AutoConnectDecider.toPersianSummary(onCellular).contains("داده همراه"))
    }

    @Test
    fun `connects on any validated non-VPN network when onAnyNetwork is enabled`() {
        val settings = AutoConnectSettings(onAnyNetwork = true)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = false,
            hasValidatedCellular = false,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasValidatedNonVpnNetwork = true
        )
        assertTrue(decision.shouldConnect)
        assertEquals("any_network", decision.matchedRule)
        assertTrue(AutoConnectDecider.toPersianSummary(decision).contains("هر شبکه"))
    }

    @Test
    fun `skips onAnyNetwork when no validated network or during cooldown`() {
        val settings = AutoConnectSettings(onAnyNetwork = true)
        val noNet = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = false,
            hasValidatedCellular = false,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasValidatedNonVpnNetwork = false
        )
        assertFalse(noNet.shouldConnect)
        assertEquals(AutoConnectSkipReason.NO_RULE_MATCHED, noNet.skipReason)

        val cooldown = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            userStoppedAtMs = 100_000L,
            nowMs = 200_000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasValidatedNonVpnNetwork = true
        )
        assertFalse(cooldown.shouldConnect)
        assertEquals(AutoConnectSkipReason.USER_STOPPED_COOLDOWN, cooldown.skipReason)
    }

    @Test
    fun `MANUAL_CHECK reports rule disabled, NO_APPS, USAGE_ACCESS_MISSING accurately`() {
        val disabledDecision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = AutoConnectSettings(),
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(disabledDecision.shouldConnect)
        assertEquals(AutoConnectSkipReason.RULE_DISABLED, disabledDecision.skipReason)

        val noAppsDecision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = AutoConnectSettings(onAppLaunchEnabled = true, triggerPackages = emptyList()),
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasUsageAccess = true
        )
        assertFalse(noAppsDecision.shouldConnect)
        assertEquals(AutoConnectSkipReason.NO_APPS, noAppsDecision.skipReason)
        assertTrue(AutoConnectDecider.toPersianSummary(noAppsDecision).contains("برنامه‌ای"))

        val usageMissingDecision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = AutoConnectSettings(onAppLaunchEnabled = true, triggerPackages = listOf("org.telegram.messenger")),
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasUsageAccess = false
        )
        assertFalse(usageMissingDecision.shouldConnect)
        assertEquals(AutoConnectSkipReason.USAGE_ACCESS_MISSING, usageMissingDecision.skipReason)
        assertTrue(usageMissingDecision.logMessage.contains("Usage access missing"))
    }

    @Test
    fun `APP_LAUNCH executes during cooldown while NETWORK_CHANGE is skipped`() {
        val now = 500_000L
        val userStoppedAt = 400_000L // 100s ago (< 10 min cooldown)
        val settings = AutoConnectSettings(
            onWifi = true,
            onAppLaunchEnabled = true,
            triggerPackages = listOf("org.telegram.messenger")
        )

        val appLaunch = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.APP_LAUNCH,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = userStoppedAt,
            nowMs = now,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasUsageAccess = true,
            foregroundPackage = "org.telegram.messenger"
        )
        assertTrue(appLaunch.shouldConnect)
        assertEquals("app_launch", appLaunch.matchedRule)

        val networkChange = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            userStoppedAtMs = userStoppedAt,
            nowMs = now,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(networkChange.shouldConnect)
        assertEquals(AutoConnectSkipReason.USER_STOPPED_COOLDOWN, networkChange.skipReason)
    }

    @Test
    fun `BOOT executes during cooldown and internal stop creates no cooldown`() {
        val settings = AutoConnectSettings(startOnBoot = true, onAnyNetwork = true)
        val bootDuringCooldown = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.BOOT,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            userStoppedAtMs = 450_000L,
            nowMs = 500_000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertTrue(bootDuringCooldown.shouldConnect)
        assertEquals("boot", bootDuringCooldown.matchedRule)

        // Internal stop leaves userStoppedAtMs = 0L -> no cooldown for NETWORK_CHANGE.
        val afterInternalStop = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            hasValidatedWifi = true,
            userStoppedAtMs = 0L,
            nowMs = 500_000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasValidatedNonVpnNetwork = true
        )
        assertTrue(afterInternalStop.shouldConnect)
        assertFalse(AutoConnectDecider.shouldApplyCooldown(AutoConnectTrigger.APP_LAUNCH))
        assertFalse(AutoConnectDecider.shouldApplyCooldown(AutoConnectTrigger.BOOT))
        assertTrue(AutoConnectDecider.shouldApplyCooldown(AutoConnectTrigger.NETWORK_CHANGE))
    }
}
