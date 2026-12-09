package app.novavpn.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirefoxSettingsTest {

    @Test
    fun `normalizeMode maps auto and unknown values to recommended`() {
        assertEquals(FirefoxSettings.MODE_RECOMMENDED, FirefoxSettings.normalizeMode(null))
        assertEquals(FirefoxSettings.MODE_RECOMMENDED, FirefoxSettings.normalizeMode(""))
        assertEquals(FirefoxSettings.MODE_RECOMMENDED, FirefoxSettings.normalizeMode("auto"))
        assertEquals(FirefoxSettings.MODE_RECOMMENDED, FirefoxSettings.normalizeMode("recommended"))
        assertEquals(FirefoxSettings.MODE_FAST, FirefoxSettings.normalizeMode("FAST"))
        assertEquals(FirefoxSettings.MODE_PICK, FirefoxSettings.normalizeMode("pick"))
    }

    @Test
    fun `normalized uppercases country clamps alertPercent and validates transport and ipVersion`() {
        val raw = FirefoxSettings(
            mode = "auto",
            country = " nl ",
            transport = "invalid",
            ipVersion = "unknown",
            viaAether = true,
            alertPercent = 140
        )
        val norm = raw.normalized()
        assertEquals(FirefoxSettings.MODE_RECOMMENDED, norm.mode)
        assertEquals("NL", norm.country)
        assertEquals("h2", norm.transport)
        assertEquals("auto", norm.ipVersion)
        assertEquals(100, norm.alertPercent)
    }

    @Test
    fun `toTransientProfile sets DoH 1_1_1_1 and reflects viaAether routeChain`() {
        val via = FirefoxSettings(viaAether = true, ipVersion = "dual").toTransientProfile()
        assertEquals(FirefoxSettings.TRANSIENT_PROFILE_ID, via.id)
        assertEquals(RouteChain.AETHER_FIREFOX, via.routeChain)
        assertEquals(DnsMode.DOH, via.dnsMode)
        assertEquals("1.1.1.1", via.customDnsSecondary)
        assertTrue(via.ipv6Enabled)

        val direct = FirefoxSettings(viaAether = false, ipVersion = "ipv4").toTransientProfile()
        assertEquals(RouteChain.FIREFOX, direct.routeChain)
        assertFalse(direct.ipv6Enabled)
        assertTrue(direct.ipv4Enabled)
    }

    @Test
    fun `RouteChain SELECTABLE excludes FIREFOX and AETHER_FIREFOX`() {
        assertFalse(RouteChain.FIREFOX in RouteChain.SELECTABLE)
        assertFalse(RouteChain.AETHER_FIREFOX in RouteChain.SELECTABLE)
        assertTrue(RouteChain.AETHER in RouteChain.SELECTABLE)
        assertTrue(RouteChain.SMART_AUTO in RouteChain.SELECTABLE)
    }
}
