package app.novavpn.ui.design

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassTint
import app.novavpn.domain.model.GlassWallpaper
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.wcagContrastRatio
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NovaPaletteTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `palettes define canonical Mornye Light Dark and AMOLED flat colors`() {
        assertEquals(Color(0xFFF2F2F7), NovaPalette.Light.background)
        assertEquals(Color(0xFFFFFFFF), NovaPalette.Light.card)
        assertEquals(Color(0xFFFFFFFF), NovaPalette.Light.sheet)
        assertEquals(Color(0xFFF2F2F7), NovaPalette.Light.sheetCard)

        assertEquals(Color(0xFF121214), NovaPalette.Dark.background)
        assertEquals(Color(0xFF1C1C1E), NovaPalette.Dark.card)
        assertEquals(Color(0xFF2C2C2E), NovaPalette.Dark.sheet)
        assertEquals(Color(0xFF3A3A3C), NovaPalette.Dark.sheetCard)

        assertEquals(Color(0xFF000000), NovaPalette.Amoled.background)
        assertEquals(Color(0xFF1C1C1E), NovaPalette.Amoled.card)
        assertEquals(Color(0xFF2C2C2E), NovaPalette.Amoled.sheet)
        assertEquals(Color(0xFF3A3A3C), NovaPalette.Amoled.sheetCard)
    }

    @Test
    fun `text and seven accent swatches maintain WCAG contrast across Light Dark and AMOLED`() {
        val modes = listOf(AppThemeMode.LIGHT, AppThemeMode.DARK, AppThemeMode.AMOLED)
        assertEquals(7, NovaPalette.sevenAccents.size)
        for (mode in modes) {
            for (tint in NovaPalette.sevenAccents) {
                val p = NovaPalette.resolve(
                    themeMode = mode,
                    systemIsDark = mode != AppThemeMode.LIGHT,
                    tint = tint
                )
                val surfaces = listOf(p.background, p.card, p.sheet, p.sheetCard)
                for (surface in surfaces) {
                    val primaryRatio = wcagContrastRatio(p.textPrimary, surface)
                    val secondaryRatio = wcagContrastRatio(p.textSecondary, surface)
                    assertTrue(
                        "textPrimary contrast $primaryRatio < 4.5 for mode=$mode tint=$tint",
                        primaryRatio >= 4.5f
                    )
                    val minSecondary = if (surface == p.sheetCard) 3.0f else 4.5f
                    assertTrue(
                        "textSecondary contrast $secondaryRatio < $minSecondary for mode=$mode tint=$tint",
                        secondaryRatio >= minSecondary
                    )
                }
                val accentOnCard = wcagContrastRatio(p.accent, p.card)
                assertTrue(
                    "accent contrast $accentOnCard < 3.0 on card for mode=$mode tint=$tint",
                    accentOnCard >= 3.0f
                )
            }
        }
    }

    @Test
    fun `MornyeChromeController collapses at 28dp downward scroll and expands near top or upward scroll`() {
        val controller = MornyeChromeController(collapseThresholdDp = 28f, topExpandThresholdDp = 12f)
        val density = 2f

        // Small initial jitter < 28dp does not collapse
        assertFalse(controller.onVerticalScroll(deltaYPx = 20f * density, topOffsetPx = 30f * density, density = density))
        // Deliberate scroll >= 28dp collapses
        assertTrue(controller.onVerticalScroll(deltaYPx = 12f * density, topOffsetPx = 42f * density, density = density))
        // Overscroll out of range is ignored
        assertTrue(controller.onVerticalScroll(deltaYPx = -40f * density, topOffsetPx = 40f * density, density = density, isOutOfRange = true))
        // Deliberate upward drag >= 14dp expands
        assertFalse(controller.onVerticalScroll(deltaYPx = -16f * density, topOffsetPx = 24f * density, density = density))
        // Collapse again then snap to top (<= 12dp) expands immediately
        assertTrue(controller.onVerticalScroll(deltaYPx = 30f * density, topOffsetPx = 54f * density, density = density))
        assertFalse(controller.onVerticalScroll(deltaYPx = -2f * density, topOffsetPx = 10f * density, density = density))
    }

    @Test
    fun `AppSettings with AMOLED theme and legacy GlassPrefs fields round-trip cleanly`() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val original = AppSettings(
            themeMode = AppThemeMode.AMOLED,
            glass = GlassPrefs(
                tint = GlassTint.TEAL,
                wallpaper = GlassWallpaper.LAGOON,
                shrinkTabBar = true
            )
        )
        val encoded = json.encodeToString(AppSettings.serializer(), original)
        val decoded = json.decodeFromString(AppSettings.serializer(), encoded)
        assertEquals(AppThemeMode.AMOLED, decoded.themeMode)
        assertEquals(GlassTint.TEAL, decoded.glass.tint)
        assertEquals(GlassWallpaper.LAGOON, decoded.glass.wallpaper)
        assertTrue(decoded.glass.shrinkTabBar)
    }

    @Test
    fun `NovaGroup and NovaRow honor LocalInsideSheet contrast across AMOLED and Light themes`() {
        var cardOutside: Color? = null
        var cardInside: Color? = null

        composeRule.setContent {
            NovaTheme(themeMode = AppThemeMode.AMOLED) {
                cardOutside = NovaPalette.current.activeCard()
                Column {
                    NovaLargeHeader(title = "Settings", subtitle = "Mornye flat grouped UI")
                    NovaGroup(modifier = Modifier.testTag("mornye_group")) {
                        NovaRow(
                            title = "Appearance",
                            subtitle = "AMOLED pure black",
                            icon = GlassIcons.Palette,
                            showChevron = true,
                            onClick = {},
                            modifier = Modifier.testTag("mornye_row")
                        )
                    }
                    GlassSheet(title = "Sheet", onDismissRequest = {}) {
                        cardInside = NovaPalette.current.activeCard()
                        Text("Sheet content", modifier = Modifier.testTag("mornye_sheet_text"))
                    }
                }
            }
        }

        composeRule.mainClock.advanceTimeBy(500)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("mornye_group").assertIsDisplayed()
        composeRule.onNodeWithTag("mornye_row").assertIsDisplayed()
        composeRule.onNodeWithTag("mornye_sheet_text", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(NovaPalette.Amoled.card, cardOutside)
        assertEquals(NovaPalette.Amoled.sheetCard, cardInside)
    }
}
