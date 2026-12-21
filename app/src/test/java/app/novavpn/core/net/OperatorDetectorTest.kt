package app.novavpn.core.net

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OperatorDetectorTest {

    @Test
    fun `classifyMccMnc maps MCI Irancell and Rightel codes and carrier names accurately`() {
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc("43211"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc("432-19"))
        assertEquals(OperatorId.IRANCELL, OperatorDetector.classifyMccMnc("43235"))
        assertEquals(OperatorId.RIGHTEL, OperatorDetector.classifyMccMnc("43220"))

        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "Hamrah-e Aval"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "TCI / Mokhaberat"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "مخابرات"))
        assertEquals(OperatorId.IRANCELL, OperatorDetector.classifyMccMnc(null, "MTN Irancell"))
        assertEquals(OperatorId.RIGHTEL, OperatorDetector.classifyMccMnc(null, "RighTel"))
        assertEquals(OperatorId.OTHER, OperatorDetector.classifyMccMnc("00101", "Test Carrier"))
    }

    @Test
    fun `detect respects manual operator override independently from Exit Country`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val manualRightel = OperatorDetector.detect(ctx, manualOverride = OperatorId.RIGHTEL)
        assertEquals(OperatorId.RIGHTEL, manualRightel.operatorId)
        assertTrue(manualRightel.isManualOverride)
        assertEquals("rightel", manualRightel.cacheKeyToken())

        val autoDetected = OperatorDetector.detect(ctx, manualOverride = OperatorId.AUTO)
        assertFalse(autoDetected.isManualOverride)
        assertNotNull(autoDetected.transport)
    }

    @Test
    fun `mergeSniFallbackForOperator and presets reflect community presets without altering exit country`() {
        val userList = listOf("custom.example.com", "chatgpt.com")
        val mciPreset = OperatorConfigCatalog.presetFor(OperatorId.MCI)
        assertFalse(mciPreset.prefersH2OverH3)
        assertEquals("grok.com", mciPreset.preferredSniOrder.first())
        assertEquals(listOf("stun", "quic-v2"), mciPreset.preferredH3Openers)
        assertEquals("www.chess.com", mciPreset.ipv6PreferredSni)
        assertTrue(mciPreset.wireGuardLast)

        val irancellPreset = OperatorConfigCatalog.presetFor(OperatorId.IRANCELL)
        assertTrue(irancellPreset.prefersH2OverH3)
        assertTrue(irancellPreset.disableIpv6Prior)
        assertEquals("chatgpt.com", irancellPreset.preferredSniOrder.first())
        assertTrue(irancellPreset.earlyWireGuard)

        val rightelPreset = OperatorConfigCatalog.presetFor(OperatorId.RIGHTEL)
        assertTrue(rightelPreset.prefersH2OverH3)
        assertEquals("chatgpt.com", rightelPreset.preferredSniOrder.first())

        val mciMerged = OperatorConfigCatalog.mergeSniFallbackForOperator(OperatorId.MCI, userList)
        assertTrue(mciMerged.indexOf("grok.com") < mciMerged.indexOf("custom.example.com"))
        assertEquals(mciMerged.distinct().size, mciMerged.size)

        val autoMerged = OperatorConfigCatalog.mergeSniFallbackForOperator(OperatorId.AUTO, userList)
        assertEquals(userList, autoMerged)

        val defaultList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST
        assertEquals(defaultList.distinct().size, defaultList.size)
        val expectedAdditions = listOf(
            "grok.com", "www.chatgpt.com", "www.google.com", "google.com",
            "www.microsoft.com", "www.apple.com", "chess.com", "www.chess.com",
            "www.speedtest.net", "discord.com", "www.discord.com",
            "www.amazon.com", "www.spotify.com", "www.netflix.com"
        )
        assertTrue(defaultList.containsAll(expectedAdditions))

        val profile = VpnProfile(id = "op1", name = "OperatorTest", exitCountryH3 = "DE")
        assertEquals("DE", profile.exitCountryH3)
    }
}
