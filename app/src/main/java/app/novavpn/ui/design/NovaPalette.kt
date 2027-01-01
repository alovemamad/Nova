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
            // Q3 HSL-tuned accents: vibrant/bright in dark, deep/high-contrast in light, distinct from semantic status colors
            GlassTint.RED -> if (isDark) Color(0xFFFF6B6B) to Color(0xFFFFA940) else Color(0xFFC81E2B) to Color(0xFFB34700)
            GlassTint.ORANGE -> if (isDark) Color(0xFFFFA940) to Color(0xFFFF5C8D) else Color(0xFFB34700) to Color(0xFFC2185B)
            GlassTint.GREEN -> if (isDark) Color(0xFF34D86A) to Color(0xFF4FE0D4) else Color(0xFF1A7431) to Color(0xFF0D6E6E)
            GlassTint.TEAL -> if (isDark) Color(0xFF4FE0D4) to Color(0xFF9BEFE9) else Color(0xFF0D6E6E) to Color(0xFF0062CC)
            GlassTint.BLUE -> if (isDark) Color(0xFF3B9CFF) to Color(0xFF64D2FF) else Color(0xFF0062CC) to Color(0xFF007099)
            GlassTint.PURPLE -> if (isDark) Color(0xFFC77DFF) to Color(0xFFA28CFF) else Color(0xFF7B2CBF) to Color(0xFF5A32B8)
            GlassTint.PINK -> if (isDark) Color(0xFFFF5C8D) to Color(0xFFC77DFF) else Color(0xFFC2185B) to Color(0xFF7B2CBF)
            // Legacy tints preserved cleanly for existing settings JSON migration
            GlassTint.VIOLET -> if (isDark) Color(0xFFA28CFF) to Color(0xFF4FE0D4) else Color(0xFF5A32B8) to Color(0xFF0D6E6E)
            GlassTint.CYAN -> if (isDark) Color(0xFF4FD6FF) to Color(0xFF6D7CFF) else Color(0xFF006E9C) to Color(0xFF4B49D2)
            GlassTint.MINT -> if (isDark) Color(0xFF1DE0C8) to Color(0xFF9BEFE9) else Color(0xFF006E62) to Color(0xFF0062CC)
            GlassTint.INDIGO -> if (isDark) Color(0xFF7585FF) to Color(0xFFC77DFF) else Color(0xFF4442C4) to Color(0xFF7B2CBF)
            GlassTint.BROWN -> if (isDark) Color(0xFFC89B75) to Color(0xFFFFA940) else Color(0xFF7A4F2E) to Color(0xFFB34700)
            GlassTint.GRAPHITE -> if (isDark) Color(0xFFA6A6AE) to Color(0xFF6E6E73) else Color(0xFF59595E) to Color(0xFF7C7C82)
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
