package app.novavpn.ui.glass

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassTint
import app.novavpn.domain.model.GlassWallpaper
import kotlin.math.max
import kotlin.math.min

@Immutable
data class GlassLook(
    val isDark: Boolean,
    val prefs: GlassPrefs,
    val dynamicColor: Boolean = false,
    val accent: Color,
    val secondaryAccent: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val cardSurface: Color,
    val solidSurface: Color,
    val cardBorder: Color,
    val pillSurface: Color,
    val moduleSurface: Color,
    val chrome: Color,
    val chromeSolid: Color,
    val page: Color,
    val rimHi: Color,
    val rimMid: Color,
    val rimLo: Color,
    val highlight: Color,
    val platter: Color,
    val thumb: Color,
    val dim: Color,
    val sheet: Color,
    val separator: Color,
    val fill: Color,
    val fill2: Color,
    val shadow: Color,
    val danger: Color,
    val warning: Color,
    val success: Color,
    val latin: Boolean = true,
    val wallpaperTheme: WallpaperThemeOverride? = null
) {
    val reduced: Boolean get() = prefs.reduceTransparency
    val translucent: Boolean get() = prefs.glassLists && !prefs.reduceTransparency

    fun pingColor(ms: Int?): Color = when {
        ms == null -> textMuted
        ms <= 0 -> danger
        ms < 200 -> success
        ms < 400 -> warning
        else -> danger
    }
}

val LocalGlassLook = compositionLocalOf {
    GlassLook(
        isDark = true,
        prefs = GlassPrefs(),
        dynamicColor = false,
        accent = Color(0xFF00D2E0),
        secondaryAccent = Color(0xFF6D7CFF),
        textPrimary = Color.White,
        textSecondary = Color(0xCCEBEBF5),
        textMuted = Color(0x6BEBEBF5),
        cardSurface = Color(0x73262830),
        solidSurface = Color(0xFF1C1C1E),
        cardBorder = Color(0x42FFFFFF),
        pillSurface = Color(0x881C1D24),
        moduleSurface = Color(0x73262830),
        chrome = Color(0x881C1D24),
        chromeSolid = Color(0xFF28282C),
        page = Color(0xFF000000),
        rimHi = Color(0x78FFFFFF),
        rimMid = Color(0x1EFFFFFF),
        rimLo = Color(0x3DFFFFFF),
        highlight = Color(0x38FFFFFF),
        platter = Color(0x22FFFFFF),
        thumb = Color(0x38FFFFFF),
        dim = Color(0x78000000),
        sheet = Color(0xF21C1C1E),
        separator = Color(0x24FFFFFF),
        fill = Color(0x5C787880),
        fill2 = Color(0x3D767680),
        shadow = Color(0x70000000),
        danger = Color(0xFFFF453A),
        warning = Color(0xFFFF9F0A),
        success = Color(0xFF30D158),
        latin = true
    )
}

fun wcagContrastRatio(foreground: Color, background: Color): Float {
    val opaqueBg = if (background.alpha < 1f) background.copy(alpha = 1f) else background
    val effectiveFg = if (foreground.alpha < 1f) foreground.compositeOver(opaqueBg) else foreground
    val l1 = effectiveFg.luminance()
    val l2 = opaqueBg.luminance()
    val brighter = max(l1, l2)
    val darker = min(l1, l2)
    return (brighter + 0.05f) / (darker + 0.05f)
}

fun resolveGlassTintColor(tint: GlassTint, isDark: Boolean = true): Pair<Color, Color> = when (tint) {
    GlassTint.TEAL -> if (isDark) Color(0xFF4FD1C5) to Color(0xFFBBEBEC) else Color(0xFF1E4E4F) to Color(0xFF008F96)
    GlassTint.VIOLET -> if (isDark) Color(0xFF9E7BFF) to Color(0xFF4FD1C5) else Color(0xFF7C4DFF) to Color(0xFF1E4E4F)
    GlassTint.BLUE -> if (isDark) Color(0xFF0A84FF) to Color(0xFF5AC8FA) else Color(0xFF0071E3) to Color(0xFF00B4D8)
    GlassTint.CYAN -> if (isDark) Color(0xFF3CD3FE) to Color(0xFF6D7CFF) else Color(0xFF0088B8) to Color(0xFF5E5CE6)
    GlassTint.MINT -> if (isDark) Color(0xFF00DAC3) to Color(0xFFBBEBEC) else Color(0xFF009B8A) to Color(0xFF0071E3)
    GlassTint.INDIGO -> if (isDark) Color(0xFF6D7CFF) to Color(0xFFBF5AF2) else Color(0xFF5856D6) to Color(0xFFAF52DE)
    GlassTint.PURPLE -> if (isDark) Color(0xFFBF5AF2) to Color(0xFF9E7BFF) else Color(0xFFAF52DE) to Color(0xFF7C4DFF)
    GlassTint.PINK -> if (isDark) Color(0xFFFF375F) to Color(0xFF9E7BFF) else Color(0xFFFF2D55) to Color(0xFF7C4DFF)
    GlassTint.RED -> if (isDark) Color(0xFFFF453A) to Color(0xFFFF9F0A) else Color(0xFFCC2E33) to Color(0xFFFF8D28)
    GlassTint.ORANGE -> if (isDark) Color(0xFFFF9F0A) to Color(0xFFFF375F) else Color(0xFFE67700) to Color(0xFFFF2D55)
    GlassTint.GREEN -> if (isDark) Color(0xFF30D158) to Color(0xFF4FD1C5) else Color(0xFF24863D) to Color(0xFF1E4E4F)
    GlassTint.BROWN -> if (isDark) Color(0xFFB78A66) to Color(0xFFFF9F0A) else Color(0xFF9A6F4E) to Color(0xFFE67700)
    GlassTint.GRAPHITE -> if (isDark) Color(0xFF98989F) to Color(0xFF636366) else Color(0xFF6C6C70) to Color(0xFF8E8E93)
}

fun wallpaperStops(
    wallpaper: GlassWallpaper,
    isDark: Boolean,
    dynamicColor: Boolean = false,
    colorScheme: ColorScheme? = null
): List<Color> {
    if (wallpaper == GlassWallpaper.BLACK) {
        return if (isDark) {
            listOf(Color(0xFF000000), Color(0xFF000000))
        } else {
            listOf(Color(0xFFECEEF4), Color(0xFFF4F6FA))
        }
    }
    if (dynamicColor && colorScheme != null) {
        if (wallpaper == GlassWallpaper.PLAIN) {
            return if (isDark) {
                listOf(lerp(colorScheme.background, Color.Black, 0.35f), colorScheme.background)
            } else {
                listOf(colorScheme.background, colorScheme.surface)
            }
        }
        return if (isDark) {
            listOf(
                lerp(colorScheme.background, colorScheme.primaryContainer, 0.42f),
                lerp(colorScheme.surface, colorScheme.tertiaryContainer, 0.30f),
                lerp(colorScheme.background, Color.Black, 0.32f)
            )
        } else {
            listOf(
                lerp(colorScheme.background, colorScheme.primaryContainer, 0.46f),
                lerp(colorScheme.surface, colorScheme.tertiaryContainer, 0.30f),
                lerp(colorScheme.background, colorScheme.secondaryContainer, 0.28f)
            )
        }
    }

    return if (isDark) {
        when (wallpaper) {
            GlassWallpaper.BLACK -> listOf(Color(0xFF000000), Color(0xFF000000))
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFF000000), Color(0xFF080A0E))
            GlassWallpaper.EMERALD -> listOf(Color(0xFF000000), Color(0xFF071212))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFF0A0810), Color(0xFF100C1A))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFF0D0709), Color(0xFF160B0E))
            GlassWallpaper.AURORA -> listOf(Color(0xFF060B10), Color(0xFF0B121C))
            GlassWallpaper.SUNSET -> listOf(Color(0xFF100A09), Color(0xFF140C14))
            GlassWallpaper.OCEAN -> listOf(Color(0xFF050B10), Color(0xFF08141A))
            GlassWallpaper.LAGOON -> listOf(Color(0xFF060B12), Color(0xFF0A141E))
            GlassWallpaper.MIST -> listOf(Color(0xFF080A0B), Color(0xFF0E1213))
            GlassWallpaper.DUSK -> listOf(Color(0xFF0D080E), Color(0xFF120C1A))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFF000000), Color(0xFF0A0A0C))
            GlassWallpaper.PLAIN -> listOf(Color(0xFF000000), Color(0xFF000000))
        }
    } else {
        when (wallpaper) {
            GlassWallpaper.BLACK -> listOf(Color(0xFFF2F2F7), Color(0xFFF2F2F7))
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFFF2F2F7), Color(0xFFECEFF6))
            GlassWallpaper.EMERALD -> listOf(Color(0xFFF2F2F7), Color(0xFFECF4F4))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFFF2F2F7), Color(0xFFF1EEF8))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFFF2F2F7), Color(0xFFF7EEF0))
            GlassWallpaper.AURORA -> listOf(Color(0xFFF2F2F7), Color(0xFFEDF2F7))
            GlassWallpaper.SUNSET -> listOf(Color(0xFFF2F2F7), Color(0xFFF7F0EC))
            GlassWallpaper.OCEAN -> listOf(Color(0xFFF2F2F7), Color(0xFFEDF4F8))
            GlassWallpaper.LAGOON -> listOf(Color(0xFFF2F2F7), Color(0xFFEEF4F9))
            GlassWallpaper.MIST -> listOf(Color(0xFFF2F2F7), Color(0xFFF0F4F4))
            GlassWallpaper.DUSK -> listOf(Color(0xFFF2F2F7), Color(0xFFF5EFF5))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFFF2F2F7), Color(0xFFEEEEF2))
            GlassWallpaper.PLAIN -> listOf(Color(0xFFF2F2F7), Color(0xFFF2F2F7))
        }
    }
}

fun wallpaperGlowPair(
    wallpaper: GlassWallpaper,
    isDark: Boolean,
    dynamicColor: Boolean,
    accent: Color,
    secondaryAccent: Color,
    batterySaver: Boolean = false
): Pair<Color, Color> = when {
    wallpaper == GlassWallpaper.PLAIN || wallpaper == GlassWallpaper.BLACK -> Color.Transparent to Color.Transparent
    batterySaver -> Color.Transparent to Color.Transparent
    dynamicColor -> {
        val a = accent.copy(alpha = if (isDark) 0.14f else 0.08f)
        val b = secondaryAccent.copy(alpha = if (isDark) 0.10f else 0.06f)
        a to b
    }
    wallpaper == GlassWallpaper.MIDNIGHT -> {
        val a = if (isDark) Color(0x1E2A6BFF) else Color(0x0E4B7EFF)
        val b = if (isDark) Color(0x1400B4D8) else Color(0x0A00B4D8)
        a to b
    }
    wallpaper == GlassWallpaper.EMERALD -> {
        val a = if (isDark) Color(0x221E4E4F) else Color(0x0E1E4E4F)
        val b = if (isDark) Color(0x12BBEBEC) else Color(0x0A5CD6D9)
        a to b
    }
    wallpaper == GlassWallpaper.VIOLET_NIGHT -> {
        val a = if (isDark) Color(0x1E8E5CFF) else Color(0x0C7C4DFF)
        val b = if (isDark) Color(0x14C993FF) else Color(0x0AAF52DE)
        a to b
    }
    wallpaper == GlassWallpaper.CRIMSON -> {
        val a = if (isDark) Color(0x1EFF375F) else Color(0x0CCC2E33)
        val b = if (isDark) Color(0x14FF9F0A) else Color(0x08FF8D28)
        a to b
    }
    wallpaper == GlassWallpaper.AURORA -> {
        val a = if (isDark) Color(0x1E2BD6C6) else Color(0x0C1E4E4F)
        val b = if (isDark) Color(0x167A6BFF) else Color(0x0A5E5CE6)
        a to b
    }
    wallpaper == GlassWallpaper.SUNSET -> {
        val a = if (isDark) Color(0x1EFF8A3D) else Color(0x0EFF7B2E)
        val b = if (isDark) Color(0x14A855F7) else Color(0x0A8E3CE6)
        a to b
    }
    wallpaper == GlassWallpaper.OCEAN -> {
        val a = if (isDark) Color(0x1E1F9FE0) else Color(0x0C0071E3)
        val b = if (isDark) Color(0x1458D6C0) else Color(0x0A1E4E4F)
        a to b
    }
    wallpaper == GlassWallpaper.LAGOON -> {
        val a = if (isDark) Color(0x1C0A84FF) else Color(0x0C0071E3)
        val b = if (isDark) Color(0x14BBEBEC) else Color(0x0A00A7B5)
        a to b
    }
    wallpaper == GlassWallpaper.DUSK -> {
        val a = if (isDark) Color(0x1CFF9230) else Color(0x0CFF8D28)
        val b = if (isDark) Color(0x14BF5AF2) else Color(0x0AAF52DE)
        a to b
    }
    wallpaper == GlassWallpaper.GRAPHITE -> {
        val a = if (isDark) Color(0x148AA6AD) else Color(0x0E000000)
        val b = accent.copy(alpha = if (isDark) 0.08f else 0.04f)
        a to b
    }
    wallpaper == GlassWallpaper.MIST -> {
        val a = if (isDark) MornyePalette.Mist.copy(alpha = 0.09f) else MornyePalette.DeepTeal.copy(alpha = 0.06f)
        val b = accent.copy(alpha = if (isDark) 0.08f else 0.04f)
        a to b
    }
    else -> Color.Transparent to Color.Transparent
}

fun computeGlassLook(
    isDark: Boolean,
    glassPrefs: GlassPrefs,
    dynamicColor: Boolean = false,
    colorScheme: ColorScheme? = null,
    latin: Boolean = true,
    wallpaperTheme: WallpaperThemeOverride? = null
): GlassLook {
    val photoActive = wallpaperTheme?.isActive == true
    val photoSyncAccentActive = photoActive &&
        glassPrefs.wallpaperSyncTheme &&
        wallpaperTheme?.accent?.isSpecified == true

    // Priority: active photo theme sync > dynamicColor > user tint
    val dynamicScheme = if (dynamicColor && !photoSyncAccentActive) colorScheme else null
    val useDynamic = dynamicScheme != null
    val (accent, secondary) = when {
        photoSyncAccentActive -> {
            val primary = wallpaperTheme!!.accent
            val sec = if (wallpaperTheme.secondary.isSpecified) wallpaperTheme.secondary else lerp(primary, Color.White, 0.25f)
            primary to sec
        }
        dynamicScheme != null -> {
            val primary = dynamicScheme.primary
            val sec = when {
                dynamicScheme.tertiary != primary -> dynamicScheme.tertiary
                dynamicScheme.secondary != primary -> dynamicScheme.secondary
                else -> lerp(primary, Color.White, 0.25f)
            }
            primary to sec
        }
        else -> resolveGlassTintColor(glassPrefs.tint, isDark)
    }

    val regular = glassPrefs.material == GlassMaterial.REGULAR
    val tinted = glassPrefs.material == GlassMaterial.TINTED
    val reduced = glassPrefs.reduceTransparency

    val solidCell = when {
        dynamicScheme != null && isDark -> dynamicScheme.surfaceContainerHigh
        dynamicScheme != null && !isDark -> dynamicScheme.surfaceContainerLowest
        isDark -> MornyePalette.DarkGrouped
        else -> MornyePalette.LightSurface
    }

    // Mornye glass opacity: dark dims bright backdrops with a subtle black veil,
    // while light keeps a clean white veil so dark subtitles remain legible.
    val moduleSurface = when {
        reduced -> solidCell
        dynamicScheme != null && isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerHigh, dynamicScheme.primaryContainer, 0.22f)
                .copy(alpha = (0.88f * MornyeTokens.darkGlassOpacityScale).coerceAtLeast(0.72f))
        dynamicScheme != null && isDark && regular ->
            lerp(dynamicScheme.surfaceContainer, Color.Black, MornyeTokens.darkBackdropDimAlpha * 0.65f)
                .copy(alpha = 0.68f)
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainer, Color.Black, MornyeTokens.darkBackdropDimAlpha * 0.85f)
                .copy(alpha = 0.50f)
        dynamicScheme != null && !isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerLow, dynamicScheme.primaryContainer, 0.18f).copy(alpha = 0.90f)
        dynamicScheme != null && !isDark && regular ->
            lerp(dynamicScheme.surfaceContainerLowest, Color.White, 0.45f).copy(alpha = 0.82f)
        dynamicScheme != null ->
            lerp(dynamicScheme.surfaceContainerLowest, Color.White, 0.35f).copy(alpha = 0.68f)
        isDark && tinted -> lerp(MornyePalette.DarkGrouped, accent, 0.08f).copy(alpha = 0.94f)
        isDark && regular -> MornyePalette.DarkGrouped.copy(alpha = 0.92f)
        isDark -> MornyePalette.DarkGrouped.copy(alpha = 0.78f)
        tinted -> lerp(MornyePalette.LightSurface, accent, 0.05f).copy(alpha = 0.96f)
        regular -> MornyePalette.LightSurface
        else -> MornyePalette.LightSurface.copy(alpha = 0.86f)
    }

    val chromeSolid = when {
        dynamicScheme != null && isDark -> dynamicScheme.surfaceContainerHighest
        dynamicScheme != null && !isDark -> dynamicScheme.surfaceContainerLow
        isDark -> MornyePalette.DarkGroupedHigh
        else -> MornyePalette.LightGrouped
    }

    val pillSurface = when {
        reduced -> chromeSolid
        dynamicScheme != null && isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerHighest, dynamicScheme.primaryContainer, 0.22f).copy(alpha = 0.88f)
        dynamicScheme != null && isDark && regular ->
            lerp(dynamicScheme.surfaceContainerHigh, Color.Black, 0.25f).copy(alpha = 0.70f)
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainerHigh, Color.Black, 0.35f).copy(alpha = 0.56f)
        dynamicScheme != null && !isDark && tinted ->
            lerp(dynamicScheme.surfaceContainer, dynamicScheme.primaryContainer, 0.18f).copy(alpha = 0.90f)
        dynamicScheme != null && !isDark && regular ->
            lerp(dynamicScheme.surfaceContainerLowest, Color.White, 0.4f).copy(alpha = 0.84f)
        dynamicScheme != null ->
            lerp(dynamicScheme.surfaceContainerLowest, Color.White, 0.3f).copy(alpha = 0.70f)
        isDark && tinted -> lerp(MornyePalette.DarkGroupedHigh, accent, 0.16f).copy(alpha = 0.86f)
        isDark && regular -> lerp(MornyePalette.DarkGrouped, Color.Black, 0.25f).copy(alpha = 0.66f)
        isDark -> lerp(MornyePalette.DarkGrouped, Color.Black, MornyeTokens.darkBackdropDimAlpha).copy(alpha = 0.54f)
        tinted -> lerp(MornyePalette.LightSurface, accent, 0.10f).copy(alpha = 0.90f)
        regular -> MornyePalette.LightSurface.copy(alpha = 0.82f)
        else -> MornyePalette.LightSurface.copy(alpha = 0.68f)
    }

    val cardSurface = if (glassPrefs.glassLists && !reduced) moduleSurface else solidCell
    val basePageBg = wallpaperStops(glassPrefs.wallpaper, isDark, useDynamic, dynamicScheme).first()
    val pageBg = if (photoActive && wallpaperTheme != null) {
        lerp(basePageBg, wallpaperTheme.scrim.color, 0.72f)
    } else {
        basePageBg
    }

    val sheetColor = when {
        reduced && dynamicScheme != null && isDark -> dynamicScheme.surfaceContainerHigh
        reduced && dynamicScheme != null -> dynamicScheme.surfaceContainerLowest
        reduced && isDark -> MornyePalette.DarkGrouped
        reduced -> MornyePalette.LightGrouped
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainer, Color.Black, 0.22f).copy(alpha = 0.88f)
        dynamicScheme != null ->
            dynamicScheme.surfaceContainerLowest.copy(alpha = 0.92f)
        isDark -> MornyePalette.DarkGrouped.copy(alpha = 0.88f)
        else -> MornyePalette.LightGrouped.copy(alpha = 0.92f)
    }

    val baseTextPrimary = when {
        dynamicScheme != null -> dynamicScheme.onSurface
        isDark -> MornyePalette.Paper
        else -> MornyePalette.Ink
    }
    val textPrimary = if (photoActive && wallpaperTheme?.forcePureTextPrimary == true) {
        if (isDark) Color.White else Color.Black
    } else {
        baseTextPrimary
    }
    val textSecondary = when {
        dynamicScheme != null -> dynamicScheme.onSurfaceVariant
        isDark -> MornyePalette.DarkSecondaryText.copy(alpha = 0.92f)
        else -> MornyePalette.LightSecondaryText
    }
    val textMuted = when {
        dynamicScheme != null -> dynamicScheme.onSurfaceVariant.copy(alpha = 0.65f)
        isDark -> Color(0x8AEBEBF5)
        else -> Color(0x8A3C3C43)
    }
    val separatorColor = when {
        dynamicScheme != null -> dynamicScheme.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.55f)
        isDark -> MornyePalette.DarkSeparator.copy(alpha = 0.65f)
        else -> MornyePalette.LightSeparator.copy(alpha = 0.60f)
    }

    return GlassLook(
        isDark = isDark,
        prefs = glassPrefs,
        dynamicColor = useDynamic,
        accent = accent,
        secondaryAccent = secondary,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        textMuted = textMuted,
        cardSurface = cardSurface,
        solidSurface = solidCell,
        cardBorder = if (isDark) Color(0x1FFFFFFF) else Color(0x0D000000),
        pillSurface = pillSurface,
        moduleSurface = moduleSurface,
        chrome = pillSurface,
        chromeSolid = chromeSolid,
        page = pageBg,
        rimHi = if (isDark) Color(0x28FFFFFF) else Color(0xAAFFFFFF),
        rimMid = if (isDark) Color(0x0DFFFFFF) else Color(0x1F000000),
        rimLo = if (isDark) Color(0x18FFFFFF) else Color(0x18000000),
        highlight = if (isDark) Color(0x1FFFFFFF) else Color(0x88FFFFFF),
        platter = if (isDark) Color(0x24FFFFFF) else Color(0x14000000),
        thumb = if (isDark) Color(0xFF636366) else Color(0xFFFFFFFF),
        dim = if (isDark) Color(0x78000000) else Color(0x36000000),
        sheet = sheetColor,
        separator = separatorColor,
        fill = if (isDark) Color(0x3D787880) else Color(0x1F787880),
        fill2 = if (isDark) Color(0x2E767680) else Color(0x14767680),
        shadow = if (isDark) Color(0x52000000) else Color(0x12000000),
        danger = if (isDark) MornyePalette.DarkRed else MornyePalette.LightRed,
        warning = if (isDark) Color(0xFFFF9F0A) else Color(0xFFD97706),
        success = if (isDark) Color(0xFF30D158) else MornyePalette.LightGreen,
        latin = latin,
        wallpaperTheme = wallpaperTheme
    )
}

@Composable
fun GlassThemeProvider(
    isDark: Boolean,
    glassPrefs: GlassPrefs,
    dynamicColor: Boolean = false,
    colorScheme: ColorScheme = MaterialTheme.colorScheme,
    latin: Boolean = true,
    wallpaperTheme: WallpaperThemeOverride? = null,
    content: @Composable () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val lowPowerOrWeak = remember(context) {
        val pm = runCatching { context.getSystemService(android.os.PowerManager::class.java) }.getOrNull()
        val am = runCatching { context.getSystemService(android.app.ActivityManager::class.java) }.getOrNull()
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S ||
            pm?.isPowerSaveMode == true ||
            am?.isLowRamDevice == true
    }
    val (advancedGlassEnabled, batterySaver) = rememberAdvancedGlassState(
        mode = glassPrefs.advancedGlassMode,
        reduceTransparency = glassPrefs.reduceTransparency
    )
    val effectivePrefs = remember(glassPrefs, lowPowerOrWeak) {
        when {
            glassPrefs.advancedGlassMode == app.novavpn.domain.model.AdvancedGlassMode.OFF -> glassPrefs
            lowPowerOrWeak && !glassPrefs.reduceTransparency -> glassPrefs.copy(reduceTransparency = true)
            else -> glassPrefs
        }
    }
    val look = remember(isDark, effectivePrefs, dynamicColor, colorScheme, latin, wallpaperTheme) {
        computeGlassLook(
            isDark = isDark,
            glassPrefs = effectivePrefs,
            dynamicColor = dynamicColor,
            colorScheme = colorScheme,
            latin = latin,
            wallpaperTheme = wallpaperTheme
        )
    }

    CompositionLocalProvider(
        LocalGlassLook provides look,
        LocalAdvancedGlassEnabled provides (advancedGlassEnabled && !batterySaver),
        content = content
    )
}
