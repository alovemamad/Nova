package app.novavpn.ui.glass

import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassWallpaper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M5 verification: every GlassWallpaper entry (new and legacy) produces non-empty stops
 * in dark/light modes, BLACK reports pure dark luminance, and legacy JSON decodes cleanly.
 */
class WallpaperPresetsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun allWallpaperEntriesHaveNonEmptyStopsDarkAndLight() {
        for (wp in GlassWallpaper.entries) {
            val darkStops = wallpaperStops(wallpaper = wp, isDark = true)
            val lightStops = wallpaperStops(wallpaper = wp, isDark = false)
            assertTrue("dark stops empty for $wp", darkStops.isNotEmpty())
            assertTrue("light stops empty for $wp", lightStops.isNotEmpty())
        }
    }

    @Test
    fun blackWallpaperReportsZeroLuminanceAndNoGlowUnderBatterySaver() {
        val pal = proceduralWallpaperPalette(GlassWallpaper.BLACK, isDark = true)
        assertEquals(0f, pal.avgLuminance, 0.0001f)
        val glow = wallpaperGlowPair(
            wallpaper = GlassWallpaper.BLACK,
            isDark = true,
            dynamicColor = false,
            accent = androidx.compose.ui.graphics.Color.Cyan,
            secondaryAccent = androidx.compose.ui.graphics.Color.Blue,
            batterySaver = true
        )
        assertEquals(androidx.compose.ui.graphics.Color.Transparent, glow.first)
        assertEquals(androidx.compose.ui.graphics.Color.Transparent, glow.second)
    }

    @Test
    fun legacySerializedWallpapersStillDecode() {
        val legacyNames = listOf("LAGOON", "MIST", "DUSK", "GRAPHITE", "PLAIN")
        for (name in legacyNames) {
            val decoded = json.decodeFromString<GlassPrefs>("""{"wallpaper":"$name"}""")
            assertEquals(GlassWallpaper.valueOf(name), decoded.wallpaper)
        }
    }

    @Test
    fun freshInstallDefaultIsMidnight() {
        val decoded = json.decodeFromString<GlassPrefs>("{}")
        assertEquals(GlassWallpaper.MIDNIGHT, decoded.wallpaper)
    }
}
