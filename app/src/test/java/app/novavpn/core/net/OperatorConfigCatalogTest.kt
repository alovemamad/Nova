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
        assertFalse(irancell.prefersH2OverH3)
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
}
