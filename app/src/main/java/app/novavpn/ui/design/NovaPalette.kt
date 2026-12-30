// Adapted from mornyeapp/Mornye (LGPL-3.0), theme/mornye_theme.dart
package app.novavpn.ui.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.GlassTint

/**
 * Semantic flat grouped-surface palette for Nova VPN (Light, Dark, AMOLED).
 * Access active values via [NovaPalette.current] and [NovaPalette.insideSheet].
 */
@Immutable
data class NovaPalette(
    val isDark: Boolean,
    val isAmoled: Boolean,
    val background: Color,
    val card: Color,
    val sheet: Color,
    val sheetCard: Color,
    val elevated: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accent: Color,
    val secondaryAccent: Color,
    val onAccent: Color,
    val red: Color,
    val blue: Color,
    val green: Color,
    val orange: Color
) {
    /**
     * Active container surface honoring whether we are inside a modal sheet
     * (elevated one step above the sheet background) or on a main flat page.
     */
    @Composable
    @ReadOnlyComposable
    fun activeCard(): Color = if (LocalInsideSheet.current) sheetCard else card

    /**
     * Active group container color matching Mornye `settingsGroupColor(context)`:
     * light `#FFFFFF` on `#F2F2F7` (or `#F2F2F7` inside `#FFFFFF` sheet),
     * dark `#1C1C1E` on `#121214`/`#000000` (or `#3A3A3C` inside `#2C2C2E` sheet).
     */
    @Composable
    @ReadOnlyComposable
    fun activeGroup(): Color = if (LocalInsideSheet.current) sheetCard else card

    companion object {
        val Light = NovaPalette(
            isDark = false,
            isAmoled = false,
            background = Color(0xFFF2F2F7),
            card = Color(0xFFFFFFFF),
            sheet = Color(0xFFFFFFFF),
            sheetCard = Color(0xFFF2F2F7),
            elevated = Color(0xFFE5E5EA),
            divider = Color(0xFFC6C6C8),
            textPrimary = Color(0xFF000000),
            textSecondary = Color(0xFF6C6C70),
            textMuted = Color(0xFF8E8E93),
            accent = Color(0xFF0071E3),
            secondaryAccent = Color(0xFF1E4E4F),
            onAccent = Color.White,
            red = Color(0xFFCC2E33),
            blue = Color(0xFF0071E3),
            green = Color(0xFF24863D),
            orange = Color(0xFFC85A00)
        )

        val Dark = NovaPalette(
            isDark = true,
            isAmoled = false,
            background = Color(0xFF121214),
            card = Color(0xFF1C1C1E),
            sheet = Color(0xFF2C2C2E),
            sheetCard = Color(0xFF3A3A3C),
            elevated = Color(0xFF3A3A3C),
            divider = Color(0xFF38383A),
            textPrimary = Color(0xFFFFFFFF),
            textSecondary = Color(0xFF98989F),
            textMuted = Color(0xFF8E8E93),
            accent = Color(0xFF0A84FF),
            secondaryAccent = Color(0xFF4FD1C5),
            onAccent = Color.White,
            red = Color(0xFFFF453A),
            blue = Color(0xFF0A84FF),
            green = Color(0xFF30D158),
            orange = Color(0xFFFF9F0A)
        )

        val Amoled = Dark.copy(
            isAmoled = true,
            background = Color(0xFF000000)
        )

        val Local = staticCompositionLocalOf { Dark }
        val LocalInsideSheet = compositionLocalOf { false }

        val current: NovaPalette
            @Composable
            @ReadOnlyComposable
            get() = Local.current

        val insideSheet: Boolean
            @Composable
            @ReadOnlyComposable
            get() = LocalInsideSheet.current

        /** The 7 canonical Mornye-aligned Nova accent choices (Red, Orange, Green, Teal, Blue, Purple, Pink). */
        val sevenAccents: List<GlassTint> = listOf(
            GlassTint.RED,
            GlassTint.ORANGE,
            GlassTint.GREEN,
            GlassTint.TEAL,
            GlassTint.BLUE,
            GlassTint.PURPLE,
            GlassTint.PINK
        )

        fun accentPair(tint: GlassTint, isDark: Boolean): Pair<Color, Color> = when (tint) {
            GlassTint.RED -> if (isDark) Color(0xFFFF453A) to Color(0xFFFF9F0A) else Color(0xFFCC2E33) to Color(0xFFC85A00)
            GlassTint.ORANGE -> if (isDark) Color(0xFFFF9F0A) to Color(0xFFFF375F) else Color(0xFFC85A00) to Color(0xFFD70015)
            GlassTint.GREEN -> if (isDark) Color(0xFF30D158) to Color(0xFF4FD1C5) else Color(0xFF24863D) to Color(0xFF1E4E4F)
            GlassTint.TEAL -> if (isDark) Color(0xFF4FD1C5) to Color(0xFFBBEBEC) else Color(0xFF1E4E4F) to Color(0xFF0071E3)
            GlassTint.BLUE -> if (isDark) Color(0xFF0A84FF) to Color(0xFF5AC8FA) else Color(0xFF0071E3) to Color(0xFF0088B8)
            GlassTint.PURPLE -> if (isDark) Color(0xFFBF5AF2) to Color(0xFF9E7BFF) else Color(0xFF8944AB) to Color(0xFF6941C6)
            GlassTint.PINK -> if (isDark) Color(0xFFFF375F) to Color(0xFF9E7BFF) else Color(0xFFD31B4B) to Color(0xFF8944AB)
            // Legacy tints preserved cleanly for existing settings JSON migration
            GlassTint.VIOLET -> if (isDark) Color(0xFF9E7BFF) to Color(0xFF4FD1C5) else Color(0xFF6941C6) to Color(0xFF1E4E4F)
            GlassTint.CYAN -> if (isDark) Color(0xFF3CD3FE) to Color(0xFF6D7CFF) else Color(0xFF0077A8) to Color(0xFF4B49D2)
            GlassTint.MINT -> if (isDark) Color(0xFF00DAC3) to Color(0xFFBBEBEC) else Color(0xFF007A6C) to Color(0xFF0071E3)
            GlassTint.INDIGO -> if (isDark) Color(0xFF6D7CFF) to Color(0xFFBF5AF2) else Color(0xFF4B49D2) to Color(0xFF8944AB)
            GlassTint.BROWN -> if (isDark) Color(0xFFB78A66) to Color(0xFFFF9F0A) else Color(0xFF8A5D3B) to Color(0xFFC85A00)
            GlassTint.GRAPHITE -> if (isDark) Color(0xFF98989F) to Color(0xFF636366) else Color(0xFF6C6C70) to Color(0xFF8E8E93)
        }

        fun resolve(
            themeMode: AppThemeMode,
            systemIsDark: Boolean,
            tint: GlassTint = GlassTint.BLUE,
            customAccent: Color? = null,
            customSecondaryAccent: Color? = null
        ): NovaPalette {
            val isDark = when (themeMode) {
                AppThemeMode.DARK, AppThemeMode.AMOLED -> true
                AppThemeMode.LIGHT -> false
                AppThemeMode.SYSTEM -> systemIsDark
            }
            val isAmoled = themeMode == AppThemeMode.AMOLED
            val base = when {
                !isDark -> Light
                isAmoled -> Amoled
                else -> Dark
            }
            val (defaultPrimary, defaultSecondary) = accentPair(tint, isDark)
            val resolvedAccent = customAccent ?: defaultPrimary
            val resolvedSecondary = customSecondaryAccent ?: defaultSecondary
            val onAccent = if (resolvedAccent.luminance() < 0.35f) Color.White else Color.Black
            return base.copy(
                accent = resolvedAccent,
                secondaryAccent = resolvedSecondary,
                onAccent = onAccent
            )
        }
    }
}
