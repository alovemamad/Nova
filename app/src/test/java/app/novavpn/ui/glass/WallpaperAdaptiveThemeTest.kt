package app.novavpn.ui.glass

import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import app.novavpn.data.store.SettingsMigrator
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassTint
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperAdaptiveThemeTest {

    @Test
    fun `computeWallpaperPalette extracts red accent for solid red image`() {
        val pixels = IntArray(64 * 64) { 0xFFFF0000.toInt() }
        val palette = computeWallpaperPalette(pixels)

        assertTrue(palette.accent.isSpecified)
        assertTrue("Expected red channel > 0.85, got ${palette.accent.red}", palette.accent.red > 0.85f)
        assertTrue("Expected green channel < 0.15, got ${palette.accent.green}", palette.accent.green < 0.15f)
        assertTrue("Expected blue channel < 0.15, got ${palette.accent.blue}", palette.accent.blue < 0.15f)
        val (hue, _, _) = rgbToHsv(palette.accent.red, palette.accent.green, palette.accent.blue)
        assertTrue("Expected red hue near 0/360, got $hue", hue < 15f || hue > 345f)
    }

    @Test
    fun `computeWallpaperPalette returns unspecified accent for grayscale image`() {
        val pixels = IntArray(64 * 64) { idx ->
            val v = 40 + (idx % 180)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val palette = computeWallpaperPalette(pixels)

        assertFalse(palette.accent.isSpecified)
        assertFalse(palette.secondary.isSpecified)
        assertTrue(palette.colorfulness < 0.10f)
    }

    @Test
    fun `computeWallpaperPalette extracts separated accent and secondary for split blue orange image`() {
        val pixels = IntArray(64 * 64) { idx ->
            if (idx < (64 * 64) / 2) 0xFF0077FF.toInt() else 0xFFFF6D00.toInt()
        }
        val palette = computeWallpaperPalette(pixels)

        assertTrue(palette.accent.isSpecified)
        assertTrue(palette.secondary.isSpecified)
        val (h1, _, _) = rgbToHsv(palette.accent.red, palette.accent.green, palette.accent.blue)
        val (h2, _, _) = rgbToHsv(palette.secondary.red, palette.secondary.green, palette.secondary.blue)
        val distance = hueDistanceDeg(h1, h2)
        assertTrue("Expected hue distance >= 40deg, got $distance", distance >= 40f)
    }

    @Test
    fun `computeWallpaperPalette reports brightLuminance near 1 for pure white image`() {
        val pixels = IntArray(64 * 64) { 0xFFFFFFFF.toInt() }
        val palette = computeWallpaperPalette(pixels)

        assertEquals(1.0f, palette.brightLuminance, 0.01f)
        assertFalse(palette.accent.isSpecified)
    }

    @Test
    fun `legibility guarantees contrast and alpha bounds across extreme white and black photos`() {
        val whitePalette = computeWallpaperPalette(IntArray(64 * 64) { 0xFFFFFFFF.toInt() })
        val blackPalette = computeWallpaperPalette(IntArray(64 * 64) { 0xFF000000.toInt() })

        for (reduced in listOf(false, true)) {
            val darkLook = computeGlassLook(
                isDark = true,
                glassPrefs = GlassPrefs(reduceTransparency = reduced)
            )
            val darkOverride = computeWallpaperThemeOverride(
                palette = whitePalette,
                isDark = true,
                page = darkLook.page,
                cardSurface = darkLook.cardSurface,
                textPrimary = darkLook.textPrimary,
                textSecondary = darkLook.textSecondary,
                reduceTransparency = reduced,
                syncTheme = true
            )
            val worstLightBg = lerp(srgbGrayFromLuminance(whitePalette.brightLuminance), darkOverride.scrim.color, darkOverride.scrim.alpha)
            val effectiveDarkBg = darkLook.cardSurface.compositeOver(worstLightBg)
            val effectiveDarkText = if (darkOverride.forcePureTextPrimary) Color.White else darkLook.textPrimary
            assertTrue("Dark scrim alpha <= 0.85", darkOverride.scrim.alpha <= 0.85f)
            if (reduced) assertTrue("Reduced alpha >= 0.55", darkOverride.scrim.alpha >= 0.55f)
            assertTrue(
                "Dark textPrimary contrast >= 4.5 on white photo",
                wcagContrastRatio(effectiveDarkText, effectiveDarkBg) >= 4.5f
            )
            assertTrue(
                "Dark wall textPrimary contrast >= 4.5 on white photo",
                wcagContrastRatio(effectiveDarkText, worstLightBg) >= 4.5f
            )

            val lightLook = computeGlassLook(
                isDark = false,
                glassPrefs = GlassPrefs(reduceTransparency = reduced)
            )
            val lightOverride = computeWallpaperThemeOverride(
                palette = blackPalette,
                isDark = false,
                page = lightLook.page,
                cardSurface = lightLook.cardSurface,
                textPrimary = lightLook.textPrimary,
                textSecondary = lightLook.textSecondary,
                reduceTransparency = reduced,
                syncTheme = true
            )
            val worstDarkBg = lerp(srgbGrayFromLuminance(blackPalette.darkLuminance), lightOverride.scrim.color, lightOverride.scrim.alpha)
            val effectiveLightBg = lightLook.cardSurface.compositeOver(worstDarkBg)
            val effectiveLightText = if (lightOverride.forcePureTextPrimary) Color.Black else lightLook.textPrimary
            assertTrue("Light scrim alpha <= 0.85", lightOverride.scrim.alpha <= 0.85f)
            if (reduced) assertTrue("Reduced alpha >= 0.55", lightOverride.scrim.alpha >= 0.55f)
            assertTrue(
                "Light textPrimary contrast >= 4.5 on black photo",
                wcagContrastRatio(effectiveLightText, effectiveLightBg) >= 4.5f
            )
            assertTrue(
                "Light wall textPrimary contrast >= 4.5 on black photo",
                wcagContrastRatio(effectiveLightText, worstDarkBg) >= 4.5f
            )
        }
    }

    @Test
    fun `legible accent and onAccent always meet contrast requirements across bright dark and busy photos`() {
        val darkBlueImage = IntArray(64 * 64) { 0xFF0A1438.toInt() }
        val pastelPinkImage = IntArray(64 * 64) { 0xFFFFD6E5.toInt() }
        val gradientSkyGroundImage = IntArray(64 * 64) { idx ->
            if (idx < 2048) 0xFFDCF2FF.toInt() else 0xFF1A2810.toInt()
        }

        val palettes = listOf(
            computeWallpaperPalette(darkBlueImage),
            computeWallpaperPalette(pastelPinkImage),
            computeWallpaperPalette(gradientSkyGroundImage)
        )

        for (palette in palettes) {
            for (isDark in listOf(false, true)) {
                for (reduced in listOf(false, true)) {
                    val look = computeGlassLook(
                        isDark = isDark,
                        glassPrefs = GlassPrefs(
                            material = if (isDark) GlassMaterial.TINTED else GlassMaterial.CLEAR,
                            reduceTransparency = reduced
                        )
                    )
                    val override = computeWallpaperThemeOverride(
                        palette = palette,
                        isDark = isDark,
                        page = look.page,
                        cardSurface = look.cardSurface,
                        textPrimary = look.textPrimary,
                        textSecondary = look.textSecondary,
                        reduceTransparency = reduced,
                        syncTheme = true
                    )
                    assertTrue(override.accent.isSpecified)
                    val avgBg = lerp(palette.avgColor, override.scrim.color, override.scrim.alpha)
                    val effectiveBg = look.cardSurface.compositeOver(avgBg)
                    assertTrue(
                        "Accent contrast >= 3.0 on effectiveBg (isDark=$isDark reduced=$reduced)",
                        wcagContrastRatio(override.accent, effectiveBg) >= 3.0f
                    )
                    assertTrue(
                        "onAccent contrast >= 4.5 on accent (isDark=$isDark reduced=$reduced)",
                        wcagContrastRatio(override.onAccent, override.accent) >= 4.5f
                    )
                }
            }
        }
    }

    @Test
    fun `photo theme sync takes priority over dynamicColor and preserves semantic colors`() {
        val dynamicPrimary = Color(0xFFE91E63)
        val scheme = darkColorScheme(
            primary = dynamicPrimary,
            tertiary = Color(0xFF4CAF50)
        )
        val palette = computeWallpaperPalette(IntArray(64 * 64) { 0xFF00C853.toInt() })
        val sampleId = "user:user_1734090000000.webp"
        val baseLook = computeGlassLook(
            isDark = true,
            glassPrefs = GlassPrefs(tint = GlassTint.TEAL, wallpaperImage = sampleId, wallpaperSyncTheme = true),
            dynamicColor = true,
            colorScheme = scheme
        )
        val override = computeWallpaperThemeOverride(
            palette = palette,
            isDark = true,
            page = baseLook.page,
            cardSurface = baseLook.cardSurface,
            textPrimary = baseLook.textPrimary,
            textSecondary = baseLook.textSecondary,
            reduceTransparency = false,
            syncTheme = true
        )

        val syncedLook = computeGlassLook(
            isDark = true,
            glassPrefs = GlassPrefs(tint = GlassTint.TEAL, wallpaperImage = sampleId, wallpaperSyncTheme = true),
            dynamicColor = true,
            colorScheme = scheme,
            wallpaperTheme = override
        )

        assertEquals(override.accent, syncedLook.accent)
        assertNotEquals(dynamicPrimary, syncedLook.accent)
        assertFalse(syncedLook.dynamicColor)
        assertEquals(baseLook.danger, syncedLook.danger)
        assertEquals(baseLook.warning, syncedLook.warning)
        assertEquals(baseLook.success, syncedLook.success)
    }

    @Test
    fun `legacy AppSettings json without photo wallpaper fields decodes with safe defaults`() {
        val legacyJson = """
            {
              "schemaVersion": 16,
              "dynamicColor": true,
              "glass": {
                "material": "CLEAR",
                "wallpaper": "DUSK",
                "tint": "VIOLET"
              }
            }
        """.trimIndent()

        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
        val decodedDirect = json.decodeFromString<AppSettings>(legacyJson)
        assertEquals("", decodedDirect.glass.wallpaperImage)
        assertTrue(decodedDirect.glass.wallpaperSyncTheme)

        val migrated = SettingsMigrator.migrateSettingsJson(legacyJson, null, false)
        assertEquals("", migrated.glass.wallpaperImage)
        assertTrue(migrated.glass.wallpaperSyncTheme)
    }

    @Test
    fun `sanitizeWallpaperId accepts only safe private user webp identifiers`() {
        assertEquals(
            "user:user_1734090000000.webp",
            sanitizeWallpaperId("user:user_1734090000000.webp")
        )
        assertEquals(
            "user:user_42.webp",
            sanitizeWallpaperId("  user:user_42.webp  ")
        )
        assertNull(sanitizeWallpaperId(""))
        assertNull(sanitizeWallpaperId("01"))
        assertNull(sanitizeWallpaperId("06"))
        assertNull(sanitizeWallpaperId("user_1734090000000.webp"))
        assertNull(sanitizeWallpaperId("user:../secret.webp"))
        assertNull(sanitizeWallpaperId("user:subdir/user_1.webp"))
        assertNull(sanitizeWallpaperId("user:user_1.png"))
        assertNull(sanitizeWallpaperId("user:user_abc.webp"))
    }

    @Test
    fun `calculateInSampleSize computes power-of-two OOM-safe downsampling`() {
        assertEquals(1, calculateInSampleSize(1200, 800, 1600))
        assertEquals(1, calculateInSampleSize(2400, 1800, 1600))
        assertEquals(2, calculateInSampleSize(4000, 3000, 1600))
        assertEquals(4, calculateInSampleSize(8000, 6000, 1600))
        assertEquals(1, calculateInSampleSize(0, 1000, 1600))
        assertEquals(1, calculateInSampleSize(1000, 0, 1600))
    }
}
