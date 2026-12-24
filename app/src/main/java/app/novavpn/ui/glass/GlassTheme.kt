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
    GlassTint.TEAL -> if (isDark) Color(0xFF00D2E0) to Color(0xFF6D7CFF) else Color(0xFF00A7B5) to Color(0xFF6155F5)
    GlassTint.VIOLET -> if (isDark) Color(0xFF9E7BFF) to Color(0xFF00D2E0) else Color(0xFF7C4DFF) to Color(0xFF00A7B5)
    GlassTint.BLUE -> if (isDark) Color(0xFF0091FF) to Color(0xFF3CD3FE) else Color(0xFF007AFF) to Color(0xFF00C0E8)
    GlassTint.CYAN -> if (isDark) Color(0xFF3CD3FE) to Color(0xFF6D7CFF) else Color(0xFF0099CC) to Color(0xFF6155F5)
    GlassTint.MINT -> if (isDark) Color(0xFF00DAC3) to Color(0xFF3CD3FE) else Color(0xFF00A896) to Color(0xFF0088FF)
    GlassTint.INDIGO -> if (isDark) Color(0xFF6D7CFF) to Color(0xFFDB34F2) else Color(0xFF5856D6) to Color(0xFFAF52DE)
    GlassTint.PURPLE -> if (isDark) Color(0xFFDB34F2) to Color(0xFF9E7BFF) else Color(0xFFCB30E0) to Color(0xFF7C4DFF)
    GlassTint.PINK -> if (isDark) Color(0xFFFF375F) to Color(0xFF9E7BFF) else Color(0xFFFF2D55) to Color(0xFF7C4DFF)
    GlassTint.RED -> if (isDark) Color(0xFFFF453A) to Color(0xFFFF9F0A) else Color(0xFFFF383C) to Color(0xFFFF8D28)
    GlassTint.ORANGE -> if (isDark) Color(0xFFFF9F0A) to Color(0xFFFF375F) else Color(0xFFFF8D28) to Color(0xFFFF2D55)
    GlassTint.GREEN -> if (isDark) Color(0xFF30D158) to Color(0xFF00D2E0) else Color(0xFF28A745) to Color(0xFF00A7B5)
    GlassTint.BROWN -> if (isDark) Color(0xFFB78A66) to Color(0xFFFF9F0A) else Color(0xFFAC7F5E) to Color(0xFFFF8D28)
    GlassTint.GRAPHITE -> if (isDark) Color(0xFF98989D) to Color(0xFF636366) else Color(0xFF636366) to Color(0xFF8E8E93)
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
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFF050B1A), Color(0xFF0A142D), Color(0xFF02060E))
            GlassWallpaper.EMERALD -> listOf(Color(0xFF031712), Color(0xFF06261E), Color(0xFF010B08))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFF120824), Color(0xFF1C0E36), Color(0xFF070310))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFF1A060B), Color(0xFF280B14), Color(0xFF0A0205))
            GlassWallpaper.AURORA -> listOf(Color(0xFF041C24), Color(0xFF131336), Color(0xFF060514))
            GlassWallpaper.SUNSET -> listOf(Color(0xFF220E08), Color(0xFF260F2A), Color(0xFF0C0514))
            GlassWallpaper.OCEAN -> listOf(Color(0xFF021626), Color(0xFF04253B), Color(0xFF010A14))
            GlassWallpaper.LAGOON -> listOf(Color(0xFF031327), Color(0xFF051C36), Color(0xFF010812))
            GlassWallpaper.MIST -> listOf(Color(0xFF141820), Color(0xFF0B0D13), Color(0xFF040508))
            GlassWallpaper.DUSK -> listOf(Color(0xFF1A0712), Color(0xFF1A0D2E), Color(0xFF0A0410))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFF121317), Color(0xFF0B0C10), Color(0xFF050506))
            GlassWallpaper.PLAIN -> listOf(Color(0xFF000000), Color(0xFF050608))
        }
    } else {
        when (wallpaper) {
            GlassWallpaper.BLACK -> listOf(Color(0xFFECEEF4), Color(0xFFF4F6FA))
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFFD7E1F5), Color(0xFFE2E9F7), Color(0xFFECF1FA))
            GlassWallpaper.EMERALD -> listOf(Color(0xFFD4F2E7), Color(0xFFE1F6EE), Color(0xFFECF9F4))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFFE6DCF8), Color(0xFFEDE6FA), Color(0xFFF3EFFC))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFFF9DCE2), Color(0xFFFBE6EA), Color(0xFFFDF0F2))
            GlassWallpaper.AURORA -> listOf(Color(0xFFD2F0F2), Color(0xFFE2E0F9), Color(0xFFEFEAFB))
            GlassWallpaper.SUNSET -> listOf(Color(0xFFFDE4D3), Color(0xFFF5DDF0), Color(0xFFEFE3F8))
            GlassWallpaper.OCEAN -> listOf(Color(0xFFCEEAF7), Color(0xFFDDF0FA), Color(0xFFEAF5FC))
            GlassWallpaper.LAGOON -> listOf(Color(0xFFD5E9FF), Color(0xFFE1F0FC), Color(0xFFE8F3FA))
            GlassWallpaper.MIST -> listOf(Color(0xFFDCE3EE), Color(0xFFE5EAF2), Color(0xFFECEFF5))
            GlassWallpaper.DUSK -> listOf(Color(0xFFFBE6D8), Color(0xFFF5E0F0), Color(0xFFEFE4F8))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFFD8DEE8), Color(0xFFE0E5ED), Color(0xFFE7EBF1))
            GlassWallpaper.PLAIN -> listOf(Color(0xFFECEEF4), Color(0xFFF2F3F8))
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
    wallpaper == GlassWallpaper.PLAIN -> Color.Transparent to Color.Transparent
    wallpaper == GlassWallpaper.BLACK && batterySaver -> Color.Transparent to Color.Transparent
    wallpaper == GlassWallpaper.BLACK -> {
        val a = accent.copy(alpha = if (isDark) 0.10f else 0.08f)
        val b = secondaryAccent.copy(alpha = if (isDark) 0.08f else 0.06f)
        a to b
    }
    dynamicColor -> {
        val a = accent.copy(alpha = if (isDark) 0.42f else 0.34f)
        val b = secondaryAccent.copy(alpha = if (isDark) 0.36f else 0.28f)
        a to b
    }
    wallpaper == GlassWallpaper.MIDNIGHT -> {
        val a = if (isDark) Color(0x612A6BFF) else Color(0x474B7EFF)
        val b = if (isDark) Color(0x4200D2E0) else Color(0x3800B4D8)
        a to b
    }
    wallpaper == GlassWallpaper.EMERALD -> {
        val a = if (isDark) Color(0x6100C896) else Color(0x4700B386)
        val b = if (isDark) Color(0x4230D158) else Color(0x3828A745)
        a to b
    }
    wallpaper == GlassWallpaper.VIOLET_NIGHT -> {
        val a = if (isDark) Color(0x668E5CFF) else Color(0x4A7C4DFF)
        val b = if (isDark) Color(0x47DB34F2) else Color(0x33CB30E0)
        a to b
    }
    wallpaper == GlassWallpaper.CRIMSON -> {
        val a = if (isDark) Color(0x61FF375F) else Color(0x47E63956)
        val b = if (isDark) Color(0x42FF9F0A) else Color(0x33FF8D28)
        a to b
    }
    wallpaper == GlassWallpaper.AURORA -> {
        val a = if (isDark) Color(0x6B00DAC3) else Color(0x4A00B8A9)
        val b = if (isDark) Color(0x5C8E5CFF) else Color(0x407C4DFF)
        a to b
    }
    wallpaper == GlassWallpaper.SUNSET -> {
        val a = if (isDark) Color(0x6BFF8A3D) else Color(0x52FF7B2E)
        val b = if (isDark) Color(0x5C9E4BFF) else Color(0x408E3CE6)
        a to b
    }
    wallpaper == GlassWallpaper.OCEAN -> {
        val a = if (isDark) Color(0x660099FF) else Color(0x4A0088E6)
        val b = if (isDark) Color(0x5200E0C6) else Color(0x3D00B8A9)
        a to b
    }
    wallpaper == GlassWallpaper.LAGOON -> {
        val a = if (isDark) Color(0x730091FF) else Color(0x520088FF)
        val b = if (isDark) Color(0x4700D2E0) else Color(0x4200C3D0)
        a to b
    }
    wallpaper == GlassWallpaper.DUSK -> {
        val a = if (isDark) Color(0x61FF9230) else Color(0x52FF8D28)
        val b = if (isDark) Color(0x52DB34F2) else Color(0x38CB30E0)
        a to b
    }
    wallpaper == GlassWallpaper.GRAPHITE -> {
        val a = if (isDark) Color(0x3D98989D) else Color(0x75FFFFFF)
        val b = accent.copy(alpha = if (isDark) 0.16f else 0.12f)
        a to b
    }
    wallpaper == GlassWallpaper.MIST -> {
        val a = accent.copy(alpha = if (isDark) 0.24f else 0.18f)
        val b = secondaryAccent.copy(alpha = if (isDark) 0.22f else 0.16f)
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
        isDark -> Color(0xFF1C1C1E)
        else -> Color(0xFFF9FAFC)
    }

    val moduleSurface = when {
        reduced -> solidCell
        dynamicScheme != null && isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerHigh, dynamicScheme.primaryContainer, 0.24f).copy(alpha = 0.88f)
        dynamicScheme != null && isDark && regular ->
            lerp(dynamicScheme.surfaceContainer, dynamicScheme.primaryContainer, 0.12f).copy(alpha = 0.64f)
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainer, dynamicScheme.primaryContainer, 0.06f).copy(alpha = 0.46f)
        dynamicScheme != null && !isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerLow, dynamicScheme.primaryContainer, 0.22f).copy(alpha = 0.88f)
        dynamicScheme != null && !isDark && regular ->
            lerp(dynamicScheme.surfaceContainerLowest, dynamicScheme.primaryContainer, 0.08f).copy(alpha = 0.72f)
        dynamicScheme != null ->
            lerp(dynamicScheme.surfaceContainerLowest, dynamicScheme.primaryContainer, 0.04f).copy(alpha = 0.58f)
        isDark && tinted -> lerp(Color(0xFF1A1D28), accent, 0.18f).copy(alpha = 0.86f)
        isDark && regular -> lerp(Color(0xFF1D202A), Color.White, 0.06f).copy(alpha = 0.62f)
        isDark -> lerp(Color(0xFF1D202A), accent, 0.03f).copy(alpha = 0.44f)
        tinted -> lerp(Color(0xFFEAEFF8), accent, 0.12f).copy(alpha = 0.88f)
        regular -> Color(0xB8F8FAFF)
        else -> Color(0x92FAFCFF)
    }

    val chromeSolid = when {
        dynamicScheme != null && isDark -> dynamicScheme.surfaceContainerHighest
        dynamicScheme != null && !isDark -> dynamicScheme.surfaceContainerLow
        isDark -> Color(0xFF28282C)
        else -> Color(0xFFF3F5FA)
    }

    val pillSurface = when {
        reduced -> chromeSolid
        dynamicScheme != null && isDark && tinted ->
            lerp(dynamicScheme.surfaceContainerHighest, dynamicScheme.primaryContainer, 0.26f).copy(alpha = 0.90f)
        dynamicScheme != null && isDark && regular ->
            lerp(dynamicScheme.surfaceContainerHigh, dynamicScheme.primaryContainer, 0.14f).copy(alpha = 0.70f)
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainerHigh, dynamicScheme.primaryContainer, 0.08f).copy(alpha = 0.56f)
        dynamicScheme != null && !isDark && tinted ->
            lerp(dynamicScheme.surfaceContainer, dynamicScheme.primaryContainer, 0.22f).copy(alpha = 0.90f)
        dynamicScheme != null && !isDark && regular ->
            lerp(dynamicScheme.surfaceContainerLow, dynamicScheme.primaryContainer, 0.10f).copy(alpha = 0.76f)
        dynamicScheme != null ->
            lerp(dynamicScheme.surfaceContainerLow, dynamicScheme.primaryContainer, 0.06f).copy(alpha = 0.62f)
        isDark && tinted -> lerp(Color(0xFF1A1D28), accent, 0.20f).copy(alpha = 0.90f)
        isDark && regular -> lerp(Color(0xFF1C1E28), Color.White, 0.08f).copy(alpha = 0.68f)
        isDark -> lerp(Color(0xFF1C1E28), accent, 0.04f).copy(alpha = 0.56f)
        tinted -> lerp(Color(0xFFE6ECF7), accent, 0.14f).copy(alpha = 0.90f)
        regular -> Color(0xBDF6F9FF)
        else -> Color(0x9CF8FAFF)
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
        reduced && isDark -> Color(0xFF1B1C20)
        reduced -> Color(0xFFF4F6FA)
        dynamicScheme != null && isDark ->
            lerp(dynamicScheme.surfaceContainer, dynamicScheme.background, 0.22f).copy(alpha = 0.86f)
        dynamicScheme != null ->
            dynamicScheme.surfaceContainerLowest.copy(alpha = 0.88f)
        isDark -> Color(0xDB1B1C20)
        else -> Color(0xE0F4F6FA)
    }

    val baseTextPrimary = when {
        dynamicScheme != null -> dynamicScheme.onSurface
        isDark -> Color.White
        else -> Color(0xFF0A0A0C)
    }
    val textPrimary = if (photoActive && wallpaperTheme?.forcePureTextPrimary == true) {
        if (isDark) Color.White else Color.Black
    } else {
        baseTextPrimary
    }
    val textSecondary = when {
        dynamicScheme != null -> dynamicScheme.onSurfaceVariant
        isDark -> Color(0xD1EBEBF5)
        else -> Color(0xDE2C2C32)
    }
    val textMuted = when {
        dynamicScheme != null -> dynamicScheme.onSurfaceVariant.copy(alpha = 0.65f)
        isDark -> Color(0x7AEBEBF5)
        else -> Color(0x783C3C43)
    }
    val separatorColor = when {
        dynamicScheme != null -> dynamicScheme.outlineVariant.copy(alpha = if (isDark) 0.45f else 0.55f)
        isDark -> Color(0x24FFFFFF)
        else -> Color(0x223C3C43)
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
        cardBorder = if (isDark) Color(0x3DFFFFFF) else Color(0x8AFFFFFF),
        pillSurface = pillSurface,
        moduleSurface = moduleSurface,
        chrome = pillSurface,
        chromeSolid = chromeSolid,
        page = pageBg,
        rimHi = if (isDark) Color(0x78FFFFFF) else Color(0xD6FFFFFF),
        rimMid = if (isDark) Color(0x1EFFFFFF) else Color(0x4DFFFFFF),
        rimLo = if (isDark) Color(0x3DFFFFFF) else Color(0x9EFFFFFF),
        highlight = if (isDark) Color(0x38FFFFFF) else Color(0x90FFFFFF),
        platter = if (isDark) Color(0x26FFFFFF) else Color(0x16000000),
        thumb = if (isDark) Color(0x3DFFFFFF) else Color(0xEDFFFFFF),
        dim = if (isDark) Color(0x78000000) else Color(0x36000000),
        sheet = sheetColor,
        separator = separatorColor,
        fill = if (isDark) Color(0x5C787880) else Color(0x33787880),
        fill2 = if (isDark) Color(0x3D767680) else Color(0x1F767680),
        shadow = if (isDark) Color(0x70000000) else Color(0x1C000000),
        danger = if (isDark) Color(0xFFFF453A) else Color(0xFFFF383C),
        warning = if (isDark) Color(0xFFFF9F0A) else Color(0xFFFF8D28),
        success = if (isDark) Color(0xFF30D158) else Color(0xFF34C759),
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
