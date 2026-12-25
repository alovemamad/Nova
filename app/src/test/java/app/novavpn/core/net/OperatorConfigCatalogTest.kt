package app.novavpn.core.net

import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OperatorConfigCatalogTest {

    @Test
    fun `TCI and Mokhaberat map to MCI preset`() {
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "TCI"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "TCI/Mokhaberat"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "Mokhaberat"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "مخابرات"))
        assertEquals(
            OperatorConfigCatalog.presetFor(OperatorId.MCI).id,
            OperatorConfigCatalog.presetFor(OperatorId.OTHER, carrierName = "Mokhaberat").id
        )
    }

    @Test
    fun `carrier presets define expected protocol preferences and SNI order`() {
        val mci = OperatorConfigCatalog.presetFor(OperatorId.MCI)
        assertFalse(mci.prefersH2OverH3)
        assertEquals("grok.com", mci.preferredSniOrder.first())
        assertTrue(mci.preferredSniOrder.indexOf("www.chess.com") >= 0)
        assertEquals(listOf("stun", "quic-v2"), mci.preferredH3Openers)
        assertEquals("www.chess.com", mci.ipv6PreferredSni)
        assertTrue(mci.wireGuardLast)
        assertEquals("روی همراه اول H3 پایدارتر از H2 است؛ SNI پیشنهادی grok.com", mci.hintFa)

        val irancell = OperatorConfigCatalog.presetFor(OperatorId.IRANCELL)
        assertTrue(irancell.prefersH2OverH3)
        assertTrue(irancell.disableIpv6Prior)
        assertEquals("chatgpt.com", irancell.preferredSniOrder.first())
        assertTrue(irancell.earlyWireGuard)

        val rightel = OperatorConfigCatalog.presetFor(OperatorId.RIGHTEL)
        assertTrue(rightel.prefersH2OverH3)
        assertEquals("chatgpt.com", rightel.preferredSniOrder.first())
    }

    @Test
    fun `DEFAULT_SNI_FALLBACK_LIST contains all 14 community SNIs with no duplicates`() {
        val list = VpnProfile.DEFAULT_SNI_FALLBACK_LIST
        assertEquals(list.distinct().size, list.size)

        val expected = listOf(
            "grok.com",
            "www.chatgpt.com",
            "www.google.com",
            "google.com",
            "www.microsoft.com",
            "www.apple.com",
            "chess.com",
            "www.chess.com",
            "www.speedtest.net",
            "discord.com",
            "www.discord.com",
            "www.amazon.com",
            "www.spotify.com",
            "www.netflix.com"
        )
        assertTrue(list.containsAll(expected))
    }

    @Test
    fun `mergeSniFallbackForOperator prepends MCI order and deduplicates user entries`() {
        val merged = OperatorConfigCatalog.mergeSniFallbackForOperator(
            OperatorId.MCI,
            listOf("custom.example.org", "grok.com", "chatgpt.com")
        )
        assertEquals("grok.com", merged.first())
        assertEquals(merged.distinct().size, merged.size)
        assertTrue(merged.contains("custom.example.org"))
    }

    @Test
    fun `operator ladders respect MCI, Irancell, Rightel start order and never override manual SNI`() {
        val autoProfile = VpnProfile(
            id = "sa",
            name = "Auto",
            routeChain = app.novavpn.domain.model.RouteChain.SMART_AUTO,
            masqueSni = "chatgpt.com",
            masqueOverH2 = false
        )

        // MCI with global IPv6 + verified v6 data-plane: H3 IPv4 (stun/quic-v2) -> H2 IPv4 -> H2 IPv6 www.chess.com -> WG last
        val mciLadder = app.novavpn.core.tun.MasqueFallbackLadder.buildSequence(
            profile = autoProfile,
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = true,
            operatorId = OperatorId.MCI,
            h2V6DataPlaneOk = true
        )
        assertEquals("grok.com", mciLadder.first().sni)
        assertFalse(mciLadder.first().masqueOverH2)
        assertEquals("stun", mciLadder.first().opener)
        assertEquals("quic-v2", mciLadder[1].opener)
        val firstV6H2 = mciLadder.first { it.ipVersion == app.novavpn.domain.model.MasqueIpVersion.V6 && it.masqueOverH2 }
        assertEquals("www.chess.com", firstV6H2.sni)
        assertEquals(
            app.novavpn.domain.model.AetherProtocol.WIREGUARD,
            mciLadder.last().protocolOverride
        )

        // Irancell: WireGuard immediately after 1st H3 attempt, SNI chatgpt.com
        val irancellLadder = app.novavpn.core.tun.MasqueFallbackLadder.buildSequence(
            profile = autoProfile,
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = false,
            operatorId = OperatorId.IRANCELL
        )
        assertEquals("chatgpt.com", irancellLadder[0].sni)
        assertFalse(irancellLadder[0].masqueOverH2)
        assertEquals(app.novavpn.domain.model.AetherProtocol.WIREGUARD, irancellLadder[1].protocolOverride)

        // Rightel with exit country: H2 + Psiphon first with chatgpt.com
        val rightelLadder = app.novavpn.core.tun.MasqueFallbackLadder.buildSequence(
            profile = autoProfile.copy(exitCountry = "DE"),
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = false,
            operatorId = OperatorId.RIGHTEL
        )
        assertTrue(rightelLadder.first().masqueOverH2)
        assertTrue(rightelLadder.first().usesPsiphon)
        assertEquals("chatgpt.com", rightelLadder.first().sni)

        // Manual custom SNI is never overridden by MCI preset
        val manualSniLadder = app.novavpn.core.tun.MasqueFallbackLadder.buildSequence(
            profile = autoProfile.copy(masqueSni = "custom.manual.sni.org"),
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = true,
            operatorId = OperatorId.MCI
        )
        assertEquals("custom.manual.sni.org", manualSniLadder.first().sni)
    }
}
