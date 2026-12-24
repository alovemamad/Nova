package app.novavpn.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileNamingTest {

    @Test
    fun autoNameFormatsOnlyPresentFields() {
        val h3Via = VpnProfile(
            id = "1",
            name = "پایدار",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            exitCountryH3 = "de",
            masqueSni = "chess.com"
        )
        assertEquals("Aether · H3 · via DE · chess.com", ProfileNaming.autoName(h3Via))

        val h2 = VpnProfile(
            id = "2",
            name = "سریع",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        assertEquals("Aether · H2 · chatgpt.com", ProfileNaming.autoName(h2))

        val aetherPsiphon = VpnProfile(
            id = "3",
            name = "شبکه سخت",
            routeChain = RouteChain.AETHER_PSIPHON,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            psiphonRegion = "AUTO",
            masqueSni = "auto"
        )
        assertEquals("Aether+Psiphon · H2", ProfileNaming.autoName(aetherPsiphon))

        val smart = VpnProfile(id = "4", name = "هوشمند", routeChain = RouteChain.SMART_AUTO)
        assertEquals("Smart Auto", ProfileNaming.autoName(smart))
    }

    @Test
    fun migrateLegacyGenericNamesPreservesCustomNames() {
        val profiles = listOf(
            VpnProfile(
                id = "a",
                name = "پایدار",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                masqueSni = "chatgpt.com"
            ),
            VpnProfile(
                id = "b",
                name = "پروفایل کاربری خودم",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                masqueSni = "chess.com"
            )
        )
        val migrated = ProfileNaming.migrateLegacyGenericNames(profiles)
        assertEquals("Aether · H2 · chatgpt.com", migrated[0].name)
        assertEquals("پروفایل کاربری خودم", migrated[1].name)
        assertTrue(ProfileNaming.isGenericLabel("پایدار"))
        assertFalse(ProfileNaming.isGenericLabel("مناسب همراه اول"))
    }

    @Test
    fun deduplicateTitlesAppendsSuffixOnlyOnCollision() {
        val p1 = VpnProfile(id = "1", name = "Aether · H2 · chatgpt.com", routeChain = RouteChain.AETHER)
        val p2 = VpnProfile(id = "2", name = "Aether · H2 · chatgpt.com", routeChain = RouteChain.AETHER)
        val p3 = VpnProfile(id = "3", name = "Smart Auto", routeChain = RouteChain.SMART_AUTO)

        val map = ProfileNaming.deduplicateTitles(listOf(p1, p2, p3))
        assertEquals("Aether · H2 · chatgpt.com", map["1"])
        assertEquals("Aether · H2 · chatgpt.com (2)", map["2"])
        assertEquals("Smart Auto", map["3"])
    }

    @Test
    fun summaryLineIncludesCustomMtuAndDnsOnlyWhenNonDefault() {
        val customized = VpnProfile(
            id = "c",
            name = "Custom",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chess.com",
            exitCountryH3 = "DE",
            mtu = 1280,
            dnsMode = DnsMode.DOT
        )
        val summary = ProfileNaming.summaryLine(customized)
        assertTrue(summary.contains("Aether"))
        assertTrue(summary.contains("H3"))
        assertTrue(summary.contains("SNI: chess.com"))
        assertTrue(summary.contains("via DE"))
        assertTrue(summary.contains("MTU 1280"))
        assertTrue(summary.contains("DNS DOT"))
    }
}
