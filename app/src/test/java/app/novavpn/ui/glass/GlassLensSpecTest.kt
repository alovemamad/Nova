package app.novavpn.ui.glass

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AdvancedGlassMode
import app.novavpn.domain.model.GlassMaterial
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GlassLensSpecTest {

    @Before
    fun setUp() {
        GlassPerfGate.resetSlotsForTest()
    }

    @After
    fun tearDown() {
        GlassPerfGate.resetSlotsForTest()
    }

    @Test
    fun regularPresetMatchesDemoHudValues() {
        val regular = GlassLensPresets.REGULAR
        assertEquals(20.dp, regular.blurRadius)
        assertEquals(0.02f, regular.bevelEm, 1e-4f)
        assertEquals(0.45f, regular.refractionEm, 1e-4f)
        assertEquals(0.14f, regular.dispersion, 1e-4f)
        assertEquals(2.49f, regular.specular, 1e-4f)
        assertEquals(1.47f, regular.shadowStrength, 1e-4f)
        assertEquals(1.30f, regular.saturation, 1e-4f)
        assertEquals(0.58f, regular.tintAlpha, 1e-4f)
    }

    @Test
    fun clearAndThickPresetsMapCorrectlyFromMaterial() {
        assertEquals(GlassLensPresets.CLEAR, GlassLensPresets.forMaterial(GlassMaterial.CLEAR))
        assertEquals(GlassLensPresets.REGULAR, GlassLensPresets.forMaterial(GlassMaterial.REGULAR))
        assertEquals(GlassLensPresets.THICK, GlassLensPresets.forMaterial(GlassMaterial.TINTED))
        assertTrue(GlassLensPresets.CLEAR.blurRadius < GlassLensPresets.REGULAR.blurRadius)
        assertTrue(GlassLensPresets.REGULAR.blurRadius < GlassLensPresets.THICK.blurRadius)
        assertTrue(GlassLensPresets.CLEAR.tintAlpha < GlassLensPresets.REGULAR.tintAlpha)
        assertTrue(GlassLensPresets.REGULAR.tintAlpha < GlassLensPresets.THICK.tintAlpha)
    }

    @Test
    fun pressProgressBoostsLensHeightAndAmountBy1_6x() {
        val params = GlassLensPresets.REGULAR
        val minSide = 125f

        val baseHeight = params.lensHeightPx(minSide, pressProgress = 0f)
        val pressedHeight = params.lensHeightPx(minSide, pressProgress = 1f)
        assertEquals(baseHeight * 1.6f, pressedHeight, 1e-3f)

        val baseAmount = params.lensAmountPx(minSide, pressProgress = 0f)
        val pressedAmount = params.lensAmountPx(minSide, pressProgress = 1f)
        assertEquals(baseAmount * 1.6f, pressedAmount, 1e-3f)

        // Clamped outside [0, 1]
        assertEquals(baseHeight, params.lensHeightPx(minSide, pressProgress = -1f), 1e-3f)
        assertEquals(pressedHeight, params.lensHeightPx(minSide, pressProgress = 3f), 1e-3f)
    }

    @Test
    fun perfGateCapsActiveLensSlotsAtSix() {
        assertEquals(6, GlassPerfGate.MAX_ACTIVE_LENS_LAYERS)
        repeat(6) { idx ->
            assertTrue("Expected slot ${idx + 1} to succeed", GlassPerfGate.tryAcquireLensSlot())
        }
        assertEquals(6, GlassPerfGate.activeLensCountSnapshot())
        assertFalse("Expected 7th slot to be rejected", GlassPerfGate.tryAcquireLensSlot())

        GlassPerfGate.releaseLensSlot()
        assertEquals(5, GlassPerfGate.activeLensCountSnapshot())
        assertTrue("Expected acquiring after release to succeed", GlassPerfGate.tryAcquireLensSlot())
        assertEquals(6, GlassPerfGate.activeLensCountSnapshot())
    }

    @Test
    fun perfGateEvaluateDisablesLensUnderRestrictedConditions() {
        fun eval(
            sdkInt: Int = 34,
            isTv: Boolean = false,
            powerSaveMode: Boolean = false,
            lowRamDevice: Boolean = false,
            reduceAnimations: Boolean = false,
            appInForeground: Boolean = true,
            screenInteractive: Boolean = true,
            reduceTransparency: Boolean = false,
            mode: AdvancedGlassMode = AdvancedGlassMode.AUTO
        ): Boolean = GlassPerfGate.evaluate(
            sdkInt = sdkInt,
            isTv = isTv,
            powerSaveMode = powerSaveMode,
            lowRamDevice = lowRamDevice,
            reduceAnimations = reduceAnimations,
            appInForeground = appInForeground,
            screenInteractive = screenInteractive,
            reduceTransparency = reduceTransparency,
            mode = mode
        )

        assertTrue(eval())
        assertFalse(eval(sdkInt = 32))
        assertFalse(eval(isTv = true))
        assertFalse(eval(powerSaveMode = true))
        assertFalse(eval(lowRamDevice = true))
        assertFalse(eval(reduceAnimations = true))
        assertFalse(eval(appInForeground = false))
        assertFalse(eval(screenInteractive = false))
        assertFalse(eval(reduceTransparency = true))
        assertFalse(eval(mode = AdvancedGlassMode.OFF))

        // Explicit ON still respects TV, API, foreground, interactive, and reduceTransparency
        assertTrue(eval(powerSaveMode = true, lowRamDevice = true, reduceAnimations = true, mode = AdvancedGlassMode.ON))
        assertFalse(eval(isTv = true, mode = AdvancedGlassMode.ON))
        assertFalse(eval(sdkInt = 32, mode = AdvancedGlassMode.ON))
        assertFalse(eval(reduceTransparency = true, mode = AdvancedGlassMode.ON))
    }

    @Test
    fun groupedItemShapeAppliesOuterAndInnerRadii() {
        val density = Density(density = 1f)
        val size = Size(width = 300f, height = 64f)

        val single = groupedItemShape(index = 0, count = 1, outerRadius = 26.dp, innerRadius = 6.dp)
        assertEquals(26f, single.topStart.toPx(size, density), 1e-3f)
        assertEquals(26f, single.topEnd.toPx(size, density), 1e-3f)
        assertEquals(26f, single.bottomStart.toPx(size, density), 1e-3f)
        assertEquals(26f, single.bottomEnd.toPx(size, density), 1e-3f)

        val first = groupedItemShape(index = 0, count = 3, outerRadius = 26.dp, innerRadius = 6.dp)
        assertEquals(26f, first.topStart.toPx(size, density), 1e-3f)
        assertEquals(26f, first.topEnd.toPx(size, density), 1e-3f)
        assertEquals(6f, first.bottomStart.toPx(size, density), 1e-3f)
        assertEquals(6f, first.bottomEnd.toPx(size, density), 1e-3f)

        val middle = groupedItemShape(index = 1, count = 3, outerRadius = 26.dp, innerRadius = 6.dp)
        assertEquals(6f, middle.topStart.toPx(size, density), 1e-3f)
        assertEquals(6f, middle.topEnd.toPx(size, density), 1e-3f)
        assertEquals(6f, middle.bottomStart.toPx(size, density), 1e-3f)
        assertEquals(6f, middle.bottomEnd.toPx(size, density), 1e-3f)

        val last = groupedItemShape(index = 2, count = 3, outerRadius = 26.dp, innerRadius = 6.dp)
        assertEquals(6f, last.topStart.toPx(size, density), 1e-3f)
        assertEquals(6f, last.topEnd.toPx(size, density), 1e-3f)
        assertEquals(26f, last.bottomStart.toPx(size, density), 1e-3f)
        assertEquals(26f, last.bottomEnd.toPx(size, density), 1e-3f)
    }

    @Test
    fun a6_unifiedGlassSpecCoversAllFiveRolesAndFallsBackWhenGated() {
        val baseLook = computeGlassLook(
            isDark = true,
            glassPrefs = app.novavpn.domain.model.GlassPrefs(
                material = GlassMaterial.REGULAR,
                reduceTransparency = false
            )
        )

        // All 5 roles produce consistent, differentiated presets when live effects are active
        val specs = GlassSurfaceRole.entries.associateWith { role ->
            computeGlassSpec(
                role = role,
                look = baseLook,
                isTv = false,
                renderEffectSupported = true,
                lensAllowed = true,
                isActive = true,
                backdropAvailable = true
            )
        }
        assertTrue(specs.getValue(GlassSurfaceRole.CONTROL).enableLens)
        assertTrue(specs.getValue(GlassSurfaceRole.BUTTON).enableLens)
        assertTrue(specs.getValue(GlassSurfaceRole.CHROME).enableLens)
        assertTrue(specs.getValue(GlassSurfaceRole.SURFACE).enableLens)
        assertFalse(
            "CARD surfaces should stay blur/rim-only to reserve the 6-lens slot budget",
            specs.getValue(GlassSurfaceRole.CARD).enableLens
        )

        // API < 31 / reduceTransparency / TV disable blur+lens+vibrancy cleanly
        for (role in GlassSurfaceRole.entries) {
            val preApi31 = computeGlassSpec(
                role = role,
                look = baseLook,
                renderEffectSupported = false,
                lensAllowed = false
            )
            assertFalse(preApi31.enableBlur)
            assertFalse(preApi31.enableLens)
            assertFalse(preApi31.enableVibrancy)

            val tvSpec = computeGlassSpec(
                role = role,
                look = baseLook,
                isTv = true,
                renderEffectSupported = true,
                lensAllowed = true
            )
            assertFalse(tvSpec.enableBlur)
            assertFalse(tvSpec.enableLens)

            val reducedLook = baseLook.copy(
                prefs = baseLook.prefs.copy(reduceTransparency = true)
            )
            val reducedSpec = computeGlassSpec(
                role = role,
                look = reducedLook,
                renderEffectSupported = true,
                lensAllowed = true
            )
            assertFalse(reducedSpec.enableBlur)
            assertFalse(reducedSpec.enableLens)
            assertEquals(1f, reducedSpec.surfaceAlpha, 1e-4f)
        }
    }
}
