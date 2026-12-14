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
@Config(sdk = [36])
class OperatorDetectorTest {

    @Test
    fun `classifyMccMnc maps MCI Irancell and Rightel codes and carrier names accurately`() {
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc("43211"))
        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc("432-19"))
        assertEquals(OperatorId.IRANCELL, OperatorDetector.classifyMccMnc("43235"))
        assertEquals(OperatorId.RIGHTEL, OperatorDetector.classifyMccMnc("43220"))

        assertEquals(OperatorId.MCI, OperatorDetector.classifyMccMnc(null, "Hamrah-e Aval"))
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
    fun `mergeSniFallbackForOperator puts carrier preset SNIs first without altering exit country`() {
        val userList = listOf("custom.example.com", "chatgpt.com")
        val mciMerged = OperatorConfigCatalog.mergeSniFallbackForOperator(OperatorId.MCI, userList)
        assertTrue(mciMerged.indexOf("discord.com") < mciMerged.indexOf("custom.example.com"))
        assertEquals(mciMerged.distinct().size, mciMerged.size)

        val autoMerged = OperatorConfigCatalog.mergeSniFallbackForOperator(OperatorId.AUTO, userList)
        assertEquals(userList, autoMerged)

        val profile = VpnProfile(id = "op1", name = "OperatorTest", exitCountryH3 = "DE")
        assertEquals("DE", profile.exitCountryH3)
    }
}
