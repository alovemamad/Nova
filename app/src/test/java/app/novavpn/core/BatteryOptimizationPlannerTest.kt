package app.novavpn.core

import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BatteryOptimizationPlannerTest {

    @Test
    fun `resolveAction prioritizes already-exempt then direct request on phone then safe fallbacks`() {
        assertEquals(
            BatteryExemptResolution.ALREADY_EXEMPT,
            BatteryOptimizationPlanner.resolveAction(
                isTv = false,
                isAlreadyExempt = true,
                canResolveDirect = true,
                canResolveIgnoreList = true,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.LAUNCH_DIRECT_REQUEST,
            BatteryOptimizationPlanner.resolveAction(
                isTv = false,
                isAlreadyExempt = false,
                canResolveDirect = true,
                canResolveIgnoreList = true,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.FALLBACK_IGNORE_LIST,
            BatteryOptimizationPlanner.resolveAction(
                isTv = false,
                isAlreadyExempt = false,
                canResolveDirect = false,
                canResolveIgnoreList = true,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.FALLBACK_APP_DETAILS,
            BatteryOptimizationPlanner.resolveAction(
                isTv = false,
                isAlreadyExempt = false,
                canResolveDirect = false,
                canResolveIgnoreList = false,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.UNAVAILABLE,
            BatteryOptimizationPlanner.resolveAction(
                isTv = false,
                isAlreadyExempt = false,
                canResolveDirect = false,
                canResolveIgnoreList = false,
                canResolveAppDetails = false
            )
        )
    }

    @Test
    fun `resolveAction skips direct dialog prompt on TV and picks safe settings fallback`() {
        assertEquals(
            BatteryExemptResolution.FALLBACK_IGNORE_LIST,
            BatteryOptimizationPlanner.resolveAction(
                isTv = true,
                isAlreadyExempt = false,
                canResolveDirect = true,
                canResolveIgnoreList = true,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.FALLBACK_APP_DETAILS,
            BatteryOptimizationPlanner.resolveAction(
                isTv = true,
                isAlreadyExempt = false,
                canResolveDirect = true,
                canResolveIgnoreList = false,
                canResolveAppDetails = true
            )
        )
        assertEquals(
            BatteryExemptResolution.ALREADY_EXEMPT,
            BatteryOptimizationPlanner.resolveAction(
                isTv = true,
                isAlreadyExempt = true,
                canResolveDirect = true,
                canResolveIgnoreList = true,
                canResolveAppDetails = true
            )
        )
    }

    @Test
    fun `directRequestIntent and fallback intents carry expected actions and package URI`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val direct = BatteryOptimizationPlanner.directRequestIntent(ctx.packageName)
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, direct.action)
        assertEquals("package:${ctx.packageName}", direct.data.toString())

        val ignoreList = BatteryOptimizationPlanner.ignoreListIntent()
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, ignoreList.action)

        val details = BatteryOptimizationPlanner.appDetailsIntent(ctx.packageName)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, details.action)
        assertEquals("package:${ctx.packageName}", details.data.toString())
        assertTrue(BatteryOptimizationPlanner.directRequestIntent("app.novavpn").dataString == "package:app.novavpn")
    }

    @Test
    fun `isXiaomiOrHyperOs and Xiaomi OEM intent helpers match manufacturer and component targets`() {
        assertTrue(BatteryOptimizationPlanner.isXiaomiOrHyperOs("Xiaomi", "Redmi"))
        assertTrue(BatteryOptimizationPlanner.isXiaomiOrHyperOs("POCO", "poco"))
        assertFalse(BatteryOptimizationPlanner.isXiaomiOrHyperOs("samsung", "galaxy"))

        val autoStart = BatteryOptimizationPlanner.xiaomiAutoStartIntents("app.novavpn")
        assertTrue(autoStart.any { it.component?.packageName == "com.miui.securitycenter" })

        val powerKeeper = BatteryOptimizationPlanner.xiaomiPowerKeeperIntents("app.novavpn")
        assertTrue(powerKeeper.any { it.component?.packageName == "com.miui.powerkeeper" })

        assertTrue(BatteryOptimizationPlanner.needsOemAutostartGuidance("Samsung", "samsung"))
        assertTrue(BatteryOptimizationPlanner.needsOemAutostartGuidance("HUAWEI", "HONOR"))
        assertTrue(BatteryOptimizationPlanner.needsOemAutostartGuidance("Xiaomi", "Redmi"))
        assertFalse(BatteryOptimizationPlanner.needsOemAutostartGuidance("Google", "Pixel"))
    }
}
