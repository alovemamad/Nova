package app.novavpn.ui.glass

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.compositeOver
import app.novavpn.data.store.SettingsMigrator
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DigitMode
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassTint
import app.novavpn.ui.theme.fmtDigits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.PI

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GlassEngineAndMigrationTest {

    @Test
    fun `digitMode always migrates to LATIN and fmtDigits outputs Latin numerals`() {
        for (legacyMode in listOf("PERSIAN", "LOCALE", "LATIN")) {
            val rawJson = """
                {
                  "schemaVersion": 16,
                  "digitMode": "$legacyMode"
                }
            """.trimIndent()
            val migrated = SettingsMigrator.migrateSettingsJson(rawJson, null, false)
            assertEquals("Expected $legacyMode to migrate to LATIN", DigitMode.LATIN, migrated.digitMode)
        }
        assertEquals("123 ms · 45%", fmtDigits("۱۲۳ ms · ۴۵%"))
        assertEquals("9876543210", fmtDigits("۹۸۷۶۵۴۳۲۱۰"))
    }

    @Test
    fun `legacy GlassMaterial migrates cleanly to continuous clarity when clarity field is absent`() {
        assertEquals(0.90f, SettingsMigrator.clarityFromLegacyMaterial(GlassMaterial.CLEAR), 1e-4f)
        assertEquals(0.75f, SettingsMigrator.clarityFromLegacyMaterial(GlassMaterial.REGULAR), 1e-4f)
        assertEquals(0.40f, SettingsMigrator.clarityFromLegacyMaterial(GlassMaterial.TINTED), 1e-4f)

        val clearJson = """{"schemaVersion": 16, "glass": {"material": "CLEAR"}}"""
        val tintedJson = """{"schemaVersion": 16, "glass": {"material": "TINTED"}}"""
        val explicitJson = """{"schemaVersion": 16, "glass": {"material": "TINTED", "clarity": 0.82}}"""

        assertEquals(0.90f, SettingsMigrator.migrateSettingsJson(clearJson, null, false).glass.clarity, 1e-4f)
        assertEquals(0.40f, SettingsMigrator.migrateSettingsJson(tintedJson, null, false).glass.clarity, 1e-4f)
        assertEquals(0.82f, SettingsMigrator.migrateSettingsJson(explicitJson, null, false).glass.clarity, 1e-4f)
        assertEquals(0.75f, AppSettings().glass.clarity, 1e-4f)
    }

    @Test
    fun `glassParamsFor scales blur, alpha, and tiers monotonically and guarantees text contrast`() {
        val sampleClarities = listOf(0.0f, 0.25f, 0.50f, 0.75f, 0.90f, 1.0f)

        // Check surfaceBlurSigma thresholds & monotonicity across clarity levels
        val p20 = glassParamsFor(clarity = 0.20f, tier = GlassRenderTier.LENS_AGSL, isDark = true)
        val p75 = glassParamsFor(clarity = 0.75f, tier = GlassRenderTier.LENS_AGSL, isDark = true)
        val p95 = glassParamsFor(clarity = 0.95f, tier = GlassRenderTier.LENS_AGSL, isDark = true)

        assertEquals(16f, p20.surfaceBlurSigma, 1e-4f)
        assertEquals(6f, p75.surfaceBlurSigma, 1e-4f)
        assertEquals(2f, p95.surfaceBlurSigma, 1e-4f)
        assertTrue(p20.surfaceAlpha > p75.surfaceAlpha)
        assertTrue(p75.surfaceAlpha > p95.surfaceAlpha)
        assertTrue(p20.usesLiquidGlass && p75.usesLiquidGlass && p95.usesLiquidGlass)

        // Zero clarity switches liquid lens off
        val pZero = glassParamsFor(clarity = 0f, tier = GlassRenderTier.LENS_AGSL, isDark = true)
        assertFalse(pZero.usesLiquidGlass)
        assertEquals(0f, pZero.surfaceBlurSigma, 1e-4f)

        // Flat tier never emits blur or liquid lens
        val pFlat = glassParamsFor(clarity = 0.75f, tier = GlassRenderTier.FLAT_TRANSLUCENT, isDark = false)
        assertFalse(pFlat.usesLiquidGlass)
        assertEquals(0f, pFlat.surfaceBlurSigma, 1e-4f)

        // Outlines off sets rim multipliers to zero
        val pNoOutline = glassParamsFor(clarity = 0.75f, tier = GlassRenderTier.LENS_AGSL, outlines = false)
        assertEquals(0f, pNoOutline.rimLight, 1e-4f)
        assertEquals(0f, pNoOutline.rimShade, 1e-4f)

        // Verify text contrast across all clarity values in dark & light themes
        for (isDark in listOf(false, true)) {
            for (c in sampleClarities) {
                val look = computeGlassLook(
                    isDark = isDark,
                    glassPrefs = GlassPrefs(clarity = c, tint = GlassTint.BLUE)
                )
                val compositedCard = look.cardSurface.compositeOver(look.page)
                assertTrue(
                    "WCAG primary contrast failed for isDark=$isDark clarity=$c",
                    wcagContrastRatio(look.textPrimary, compositedCard) >= 4.5f
                )
            }
        }
    }

    @Test
    fun `NovaMotion scales tween durations and spring stiffness accurately with speed`() {
        val t1 = NovaMotion.scaledTween<Float>(baseDurationMs = 400, speed = 1.0f)
        val t2 = NovaMotion.scaledTween<Float>(baseDurationMs = 400, speed = 2.0f)
        val tSlow = NovaMotion.scaledTween<Float>(baseDurationMs = 400, speed = 0.5f)
        assertEquals(400, t1.durationMillis)
        assertEquals(200, t2.durationMillis)
        assertEquals(800, tSlow.durationMillis)

        val press1 = NovaMotion.glassPress<Float>(speed = 1.0f)
        val press2 = NovaMotion.glassPress<Float>(speed = 2.0f)
        assertEquals(0.75f, press1.dampingRatio, 1e-4f)
        assertEquals(press1.stiffness * 4f, press2.stiffness, 1e-2f)

        val morph = NovaMotion.glassMorph<Float>(speed = 1.0f)
        assertEquals(0.78f, morph.dampingRatio, 1e-4f)
        val expectedStiff = ((2.0 * PI / 0.48) * (2.0 * PI / 0.48)).toFloat()
        assertEquals(expectedStiff, morph.stiffness, 0.5f)
    }

    @Test
    fun `TopBarFrost and ThemeReveal geometry math match Mornye equations`() {
        // clamp((shrinkOffset - (max - min - lead)) / 32, 0, 1) -> rest threshold 120 - 56 - 56 = 8
        assertEquals(0f, computeTopBarFrostProgress(shrinkOffsetPx = 8f, maxExtentPx = 120f, minExtentPx = 56f, leadPx = 56f), 1e-4f)
        assertEquals(0.5f, computeTopBarFrostProgress(shrinkOffsetPx = 24f, maxExtentPx = 120f, minExtentPx = 56f, leadPx = 56f), 1e-4f)
        assertEquals(1f, computeTopBarFrostProgress(shrinkOffsetPx = 40f, maxExtentPx = 120f, minExtentPx = 56f, leadPx = 56f), 1e-4f)

        // Farthest corner distance & 9-wave reveal shape path sanity
        assertEquals(500f, computeFarthestCornerDistance(Offset.Zero, 300f, 400f), 1e-3f)
        val path = buildThemeWaveRevealShapePath(Offset(150f, 200f), 300f, 400f, 0.5f)
        assertFalse(path.isEmpty)
    }
}
