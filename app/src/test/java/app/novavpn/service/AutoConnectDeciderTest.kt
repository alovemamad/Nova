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
            wifiStatus = WifiSsidStatus.NotOnWifi,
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
        val settings = AutoConnectSettings(onUntrustedWifi = true, trustedWifiSsids = listOf("Home"))
        val now = 500_000L
        val userStoppedAt = 100_000L // 400 seconds ago (< 10 min)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.Known("PublicGuest"),
            userStoppedAtMs = userStoppedAt,
            nowMs = now,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(decision.shouldConnect)
        assertEquals(AutoConnectSkipReason.USER_STOPPED_COOLDOWN, decision.skipReason)
    }

    @Test
    fun `does not treat unknown or blank SSID as untrusted`() {
        val settings = AutoConnectSettings(onUntrustedWifi = true, trustedWifiSsids = listOf("Home"))
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.Unknown("unknown_ssid"),
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(decision.shouldConnect)
        assertEquals(AutoConnectSkipReason.WIFI_SSID_UNKNOWN, decision.skipReason)
    }

    @Test
    fun `connects on untrusted Wi-Fi when SSID is known and not in trusted list`() {
        val settings = AutoConnectSettings(onUntrustedWifi = true, trustedWifiSsids = listOf("Home"))
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.Known("PublicGuest"),
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertTrue(decision.shouldConnect)
        assertEquals("untrusted_wifi", decision.matchedRule)
        assertEquals("PublicGuest", decision.reasonDetail)
    }

    @Test
    fun `connects on any validated non-VPN network when onAnyNetwork is enabled`() {
        val settings = AutoConnectSettings(onAnyNetwork = true)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.NotOnWifi,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false,
            hasValidatedNonVpnNetwork = true
        )
        assertTrue(decision.shouldConnect)
        assertEquals("any_network", decision.matchedRule)
        assertTrue(AutoConnectDecider.toPersianSummary(decision).contains("هر شبکه معتبر"))
    }

    @Test
    fun `skips onAnyNetwork when no validated network or during cooldown`() {
        val settings = AutoConnectSettings(onAnyNetwork = true)
        val noNet = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings,
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.NotOnWifi,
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
            wifiStatus = WifiSsidStatus.NotOnWifi,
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
    fun `MANUAL_CHECK reports rule disabled, usage access missing, or active match accurately`() {
        val disabledDecision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = AutoConnectSettings(),
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.NotOnWifi,
            userStoppedAtMs = 0L,
            nowMs = 1000L,
            hasVpnPermission = true,
            isProxyOnly = false
        )
        assertFalse(disabledDecision.shouldConnect)
        assertEquals(AutoConnectSkipReason.RULE_DISABLED, disabledDecision.skipReason)

        val usageMissingDecision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = AutoConnectSettings(onAppLaunchEnabled = true, triggerPackages = listOf("org.telegram.messenger")),
            vpnState = VpnState.DISCONNECTED,
            wifiStatus = WifiSsidStatus.NotOnWifi,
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
}
