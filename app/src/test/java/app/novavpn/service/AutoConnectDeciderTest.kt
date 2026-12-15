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
}
