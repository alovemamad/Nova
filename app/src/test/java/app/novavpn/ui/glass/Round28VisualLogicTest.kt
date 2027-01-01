package app.novavpn.ui.glass

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import app.novavpn.core.AppIconManager
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.design.NovaPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Round28VisualLogicTest {

    @Test
    fun tabBarColors_meetWcagAaAcrossAllSevenAccentsAndThemes() {
        val modes = listOf(AppThemeMode.DARK, AppThemeMode.AMOLED, AppThemeMode.LIGHT)
        for (mode in modes) {
            for (tint in NovaPalette.sevenAccents) {
                val palette = NovaPalette.resolve(mode, systemIsDark = mode != AppThemeMode.LIGHT, tint = tint)
                for (canRenderLive in listOf(true, false)) {
                    val glassColor = if (canRenderLive) {
                        if (palette.isDark) NovaGlassMaterial.Ios27Dark.baseGlassColor.copy(alpha = 0.08f)
                        else NovaGlassMaterial.Ios27Light.baseGlassColor.copy(alpha = 0.65f)
                    } else {
                        if (palette.isDark) Color(0xFF0E0E10).copy(alpha = 0.92f)
                        else Color(0xFFF6F6F9).copy(alpha = 0.92f)
                    }
                    val body = estimateTabBarBodyColor(
                        isDark = palette.isDark,
                        pageBackground = palette.background,
                        glassColor = glassColor,
                        bodyShade = NovaGlassMaterial.Ios27Dark.bodyShade,
                        canRenderLive = canRenderLive
                    )
                    val active = tabItemColor(selected = true, accent = palette.accent, isDark = palette.isDark, bodyColorEstimate = body)
                    val inactive = tabItemColor(selected = false, accent = palette.accent, isDark = palette.isDark, bodyColorEstimate = body)

                    val activeRatio = wcagContrastRatio(body, active.compositeOver(body))
                    val inactiveRatio = wcagContrastRatio(body, inactive.compositeOver(body))
                    assertTrue(
                        "Active contrast too low for $mode/$tint/live=$canRenderLive: $activeRatio",
                        activeRatio >= 4.5f
                    )
                    assertTrue(
                        "Inactive contrast too low for $mode/$tint/live=$canRenderLive: $inactiveRatio",
                        inactiveRatio >= 4.5f
                    )
                }
            }
        }
    }

    @Test
    fun contrastOn_boostsLowContrastForegroundToAtLeast45() {
        val darkBody = Color(0xFF141418)
        val dimGray = Color(0xFF404044)
        val boosted = contrastOn(darkBody, dimGray, minRatio = 4.5f)
        val ratio = wcagContrastRatio(darkBody, boosted.compositeOver(darkBody))
        assertTrue("Expected boosted ratio >= 4.5, got $ratio", ratio >= 4.5f)
    }

    @Test
    fun connectButtonVisualPolicy_mapsEveryStateCorrectly() {
        val off = ConnectButtonVisualPolicy.resolve(VpnState.DISCONNECTED)
        assertEquals(ConnectRingMode.NONE, off.ringMode)
        assertFalse(off.glowEnabled)
        assertFalse(off.shouldShake)
        assertFalse(off.usesAccentIcon)
        assertEquals(0.85f, off.iconAlpha, 0.001f)
        assertEquals(0.94f, off.pressScale, 0.001f)

        val connecting = ConnectButtonVisualPolicy.resolve(VpnState.CONNECTING)
        assertEquals(ConnectRingMode.SPINNING_SWEEP, connecting.ringMode)
        assertFalse(connecting.glowEnabled)
        assertFalse(connecting.shouldShake)
        assertTrue(connecting.usesAccentIcon)
        assertEquals(0.45f, connecting.iconAlpha, 0.001f)

        val connected = ConnectButtonVisualPolicy.resolve(VpnState.CONNECTED)
        assertEquals(ConnectRingMode.SOLID_ACCENT, connected.ringMode)
        assertTrue(connected.glowEnabled)
        assertFalse(connected.shouldShake)
        assertTrue(connected.usesAccentIcon)

        val connectedPerf = ConnectButtonVisualPolicy.resolve(VpnState.CONNECTED, performanceMode = true)
        assertEquals(ConnectRingMode.SOLID_ACCENT, connectedPerf.ringMode)
        assertFalse(connectedPerf.glowEnabled)

        val error = ConnectButtonVisualPolicy.resolve(VpnState.ERROR)
        assertEquals(ConnectRingMode.ERROR_RED, error.ringMode)
        assertFalse(error.glowEnabled)
        assertTrue(error.shouldShake)

        val errorReduced = ConnectButtonVisualPolicy.resolve(VpnState.ERROR, reduceMotion = true)
        assertFalse(errorReduced.shouldShake)
    }

    @Test
    fun appIcons_allHaveDistinctForegroundVectors() {
        val fgIds = AppIconManager.presets.map { it.foregroundRes }
        assertEquals(
            "Every launcher icon preset must use a unique vector foreground drawable",
            fgIds.size,
            fgIds.toSet().size
        )
    }

    @Test
    fun noRawMaterialSwitchRemainsInMainSources() {
        val mainDir = File("src/main/java").takeIf { it.exists() } ?: File("app/src/main/java")
        val rawSwitchRegex = Regex("""(?<![A-Za-z0-9_])Switch\s*\(""")
        val offenders = mutableListOf<String>()
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                file.readLines().forEachIndexed { idx, line ->
                    if (rawSwitchRegex.containsMatchIn(line)) {
                        offenders.add("${file.path}:${idx + 1}: ${line.trim()}")
                    }
                }
            }
        assertTrue("Found raw Switch( calls:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }
}
