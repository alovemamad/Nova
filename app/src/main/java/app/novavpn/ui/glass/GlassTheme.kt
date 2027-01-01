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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassPrefs
import app.novavpn.domain.model.GlassTint
import app.novavpn.domain.model.GlassWallpaper
import app.novavpn.ui.design.NovaPalette
import kotlin.math.max
import kotlin.math.min

@Immutable
enum class GlassSurfaceRole {
    CONTROL,
    BUTTON,
    CHROME,
    SURFACE,
    CARD
}

@Immutable
data class GlassSpec(
    val role: GlassSurfaceRole,
    val blurRadius: Dp,
    val lensHeightFraction: Float,
    val lensAmountFraction: Float,
    val lensMinHeightPx: Float,
    val lensMaxHeightPx: Float,
    val lensMinAmountPx: Float,
    val lensMaxAmountPx: Float,
    val dispersion: Float,
    val tintColor: Color,
    val surfaceAlpha: Float,
    val rimWidth: Dp,
    val rimTopColor: Color,
    val rimBottomColor: Color,
    val specularColor: Color,
    val specularAlpha: Float,
    val shadowRadius: Dp,
    val enableBlur: Boolean,
    val enableLens: Boolean,
    val enableVibrancy: Boolean,
    val resolvedParams: NovaGlassResolvedParams? = null
) {
    fun resolveLensHeightPx(minSidePx: Float, pressProgress: Float = 0f): Float {
        val base = (minSidePx * lensHeightFraction).coerceIn(lensMinHeightPx, lensMaxHeightPx)
        return base * (1f + 0.6f * pressProgress.coerceIn(0f, 1f))
    }

    fun resolveLensAmountPx(minSidePx: Float, pressProgress: Float = 0f): Float {
        val base = (minSidePx * lensAmountFraction).coerceIn(lensMinAmountPx, lensMaxAmountPx)
        return base * (1f + 0.6f * pressProgress.coerceIn(0f, 1f))
    }
}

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
    val wallpaperTheme: WallpaperThemeOverride? = null,
    val effectiveClarity: Float = prefs.normalizedClarity
) {
    val reduced: Boolean get() = prefs.reduceTransparency
    val translucent: Boolean get() = false

    fun pingColor(ms: Int?): Color = when {
        ms == null -> textMuted
        ms <= 0 -> danger
        ms < 200 -> success
        ms < 400 -> warning
        else -> danger
    }
}

internal fun resolveEffectiveClarity(prefs: GlassPrefs): Float {
    val clamped = prefs.clarity.coerceIn(0f, 1f)
    return if (kotlin.math.abs(clamped - NovaGlassMaterial.REST_CLARITY) < 0.001f &&
        prefs.material != GlassMaterial.REGULAR
    ) {
        when (prefs.material) {
            GlassMaterial.CLEAR -> 0.90f
            GlassMaterial.REGULAR -> NovaGlassMaterial.REST_CLARITY
            GlassMaterial.TINTED -> 0.40f
        }
    } else {
        clamped
    }
}

val LocalGlassLook = compositionLocalOf {
    GlassLook(
        isDark = true,
        prefs = GlassPrefs(),
        dynamicColor = false,
        accent = NovaPalette.Dark.accent,
        secondaryAccent = NovaPalette.Dark.secondaryAccent,
        textPrimary = NovaPalette.Dark.textPrimary,
        textSecondary = NovaPalette.Dark.textSecondary,
        textMuted = NovaPalette.Dark.textMuted,
        cardSurface = NovaPalette.Dark.card,
        solidSurface = NovaPalette.Dark.card,
        cardBorder = NovaPalette.Dark.divider,
        pillSurface = NovaPalette.Dark.sheet.copy(alpha = 0.78f),
        moduleSurface = NovaPalette.Dark.card,
        chrome = NovaPalette.Dark.sheet.copy(alpha = 0.78f),
        chromeSolid = NovaPalette.Dark.sheet,
        page = NovaPalette.Dark.background,
        rimHi = Color(0x42FFFFFF),
        rimMid = Color(0x18FFFFFF),
        rimLo = Color(0x28FFFFFF),
        highlight = Color(0x28FFFFFF),
        platter = Color(0x22FFFFFF),
        thumb = Color(0x38FFFFFF),
        dim = Color(0x78000000),
        sheet = NovaPalette.Dark.sheet,
        separator = NovaPalette.Dark.divider,
        fill = NovaPalette.Dark.elevated,
        fill2 = NovaPalette.Dark.sheet,
        shadow = Color(0x52000000),
        danger = NovaPalette.Dark.red,
        warning = NovaPalette.Dark.orange,
        success = NovaPalette.Dark.green,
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

fun resolveGlassTintColor(tint: GlassTint, isDark: Boolean = true): Pair<Color, Color> =
    NovaPalette.accentPair(tint, isDark)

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
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFF050A18), Color(0xFF0B142C), Color(0xFF040710))
            GlassWallpaper.EMERALD -> listOf(Color(0xFF041416), Color(0xFF092528), Color(0xFF040B0D))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFF0F0820), Color(0xFF190E34), Color(0xFF080512))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFF1A080C), Color(0xFF280D14), Color(0xFF0C0508))
            GlassWallpaper.AURORA -> listOf(Color(0xFF061520), Color(0xFF0C222E), Color(0xFF070B18))
            GlassWallpaper.SUNSET -> listOf(Color(0xFF1C0D0C), Color(0xFF241122), Color(0xFF0E0812))
            GlassWallpaper.OCEAN -> listOf(Color(0xFF051320), Color(0xFF082230), Color(0xFF040C14))
            GlassWallpaper.LAGOON -> listOf(Color(0xFF071226), Color(0xFF0A1D32), Color(0xFF050914))
            GlassWallpaper.MIST -> listOf(Color(0xFF0A1416), Color(0xFF122024), Color(0xFF070B0E))
            GlassWallpaper.DUSK -> listOf(Color(0xFF160B18), Color(0xFF1C1028), Color(0xFF0A0610))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFF08090C), Color(0xFF12141A), Color(0xFF050608))
            GlassWallpaper.PLAIN -> listOf(Color(0xFF000000), Color(0xFF000000))
        }
    } else {
        when (wallpaper) {
            GlassWallpaper.BLACK -> listOf(Color(0xFFF2F2F7), Color(0xFFF2F2F7))
            GlassWallpaper.MIDNIGHT -> listOf(Color(0xFFDCE7FB), Color(0xFFE7EEFC), Color(0xFFF2F5FC))
            GlassWallpaper.EMERALD -> listOf(Color(0xFFD3EFEF), Color(0xFFE3F5F4), Color(0xFFF0F8F7))
            GlassWallpaper.VIOLET_NIGHT -> listOf(Color(0xFFE4DCFA), Color(0xFFEEE8FC), Color(0xFFF5F2FC))
            GlassWallpaper.CRIMSON -> listOf(Color(0xFFFADCE2), Color(0xFFFCE8EC), Color(0xFFFCF3F5))
            GlassWallpaper.AURORA -> listOf(Color(0xFFD4EEF6), Color(0xFFE2ECF9), Color(0xFFF0F4FA))
            GlassWallpaper.SUNSET -> listOf(Color(0xFFFCE3D4), Color(0xFFF9E5F2), Color(0xFFFAF1F5))
            GlassWallpaper.OCEAN -> listOf(Color(0xFFD2EAF8), Color(0xFFE0F2FA), Color(0xFFEFF7FC))
            GlassWallpaper.LAGOON -> listOf(Color(0xFFD4E8FC), Color(0xFFDCF3F8), Color(0xFFEEF5FC))
            GlassWallpaper.MIST -> listOf(Color(0xFFDCEEEE), Color(0xFFE8F4F4), Color(0xFFF2F7F7))
            GlassWallpaper.DUSK -> listOf(Color(0xFFF8E2EA), Color(0xFFEDE2FA), Color(0xFFF6F1FA))
            GlassWallpaper.GRAPHITE -> listOf(Color(0xFFE4E6EC), Color(0xFFECEEF3), Color(0xFFF4F5F8))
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
        val a = accent.copy(alpha = if (isDark) 0.24f else 0.16f)
        val b = secondaryAccent.copy(alpha = if (isDark) 0.18f else 0.12f)
        a to b
    }
    wallpaper == GlassWallpaper.MIDNIGHT -> {
        val a = if (isDark) Color(0x362A7FFF) else Color(0x284B8EFF)
        val b = if (isDark) Color(0x2400D4FF) else Color(0x1C00B4D8)
        a to b
    }
    wallpaper == GlassWallpaper.EMERALD -> {
        val a = if (isDark) Color(0x3614B8A6) else Color(0x2620B2AA)
        val b = if (isDark) Color(0x247CE8E6) else Color(0x1C4FD1C5)
        a to b
    }
    wallpaper == GlassWallpaper.VIOLET_NIGHT -> {
        val a = if (isDark) Color(0x348E5CFF) else Color(0x227C4DFF)
        val b = if (isDark) Color(0x24D094FF) else Color(0x1AAF52DE)
        a to b
    }
    wallpaper == GlassWallpaper.CRIMSON -> {
        val a = if (isDark) Color(0x30FF375F) else Color(0x20E03E52)
        val b = if (isDark) Color(0x22FF9F0A) else Color(0x18FF8D28)
        a to b
    }
    wallpaper == GlassWallpaper.AURORA -> {
        val a = if (isDark) Color(0x342BD6C6) else Color(0x2426C6DA)
        val b = if (isDark) Color(0x287A6BFF) else Color(0x1E6D7CFF)
        a to b
    }
    wallpaper == GlassWallpaper.SUNSET -> {
        val a = if (isDark) Color(0x32FF8A3D) else Color(0x22FF8A3D)
        val b = if (isDark) Color(0x26A855F7) else Color(0x1C9E5BF7)
        a to b
    }
    wallpaper == GlassWallpaper.OCEAN -> {
        val a = if (isDark) Color(0x341F9FE0) else Color(0x241F9FE0)
        val b = if (isDark) Color(0x2658D6C0) else Color(0x1E26C6DA)
        a to b
    }
    wallpaper == GlassWallpaper.LAGOON -> {
        val a = if (isDark) Color(0x380A84FF) else Color(0x260A84FF)
        val b = if (isDark) Color(0x2A3CD3FE) else Color(0x2000C2D1)
        a to b
    }
    wallpaper == GlassWallpaper.DUSK -> {
        val a = if (isDark) Color(0x32FF9230) else Color(0x22FF8D28)
        val b = if (isDark) Color(0x26BF5AF2) else Color(0x1CAF52DE)
        a to b
    }
    wallpaper == GlassWallpaper.GRAPHITE -> {
        val a = if (isDark) Color(0x228AA6AD) else Color(0x18000000)
        val b = accent.copy(alpha = if (isDark) 0.16f else 0.10f)
        a to b
    }
    wallpaper == GlassWallpaper.MIST -> {
        val a = if (isDark) Color(0x2A66E0E2) else Color(0x221E4E4F)
        val b = accent.copy(alpha = if (isDark) 0.18f else 0.12f)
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
    wallpaperTheme: WallpaperThemeOverride? = null,
    themeMode: AppThemeMode = if (isDark) AppThemeMode.DARK else AppThemeMode.LIGHT
): GlassLook {
    val dynamicScheme = if (dynamicColor) colorScheme else null
    val useDynamic = dynamicScheme != null

    val resolvedMode = when {
        themeMode == AppThemeMode.AMOLED && isDark -> AppThemeMode.AMOLED
        isDark -> AppThemeMode.DARK
        else -> AppThemeMode.LIGHT
    }

    val customAccent = dynamicScheme?.primary
    val customSecondary = dynamicScheme?.let {
        when {
            it.tertiary != it.primary -> it.tertiary
            it.secondary != it.primary -> it.secondary
            else -> lerp(it.primary, Color.White, 0.25f)
        }
    }

    val palette = NovaPalette.resolve(
        themeMode = resolvedMode,
        systemIsDark = isDark,
        tint = glassPrefs.tint,
        customAccent = customAccent,
        customSecondaryAccent = customSecondary
    )

    val reduced = glassPrefs.reduceTransparency
    val solidCell = palette.card
    val chromeSolid = if (isDark) palette.sheet else palette.card
    val effectiveClarity = resolveEffectiveClarity(glassPrefs)
    val resolvedChrome = NovaGlassMaterial.resolveChrome(
        clarity = effectiveClarity,
        tier = NovaGlassMaterial.currentTier(alwaysBlur = glassPrefs.alwaysBlur),
        isDark = isDark,
        outlines = glassPrefs.glassOutlines,
        fullLiquidGlass = glassPrefs.fullLiquidGlass,
        reducedMotion = reduced,
        highContrast = reduced,
        surfaceTint = chromeSolid
    )

    // Continuous clarity-driven floating pill and sheet translucency while maintaining >= 4.5 WCAG contrast.
    val basePillAlpha = when {
        reduced -> 1f
        isDark -> (0.94f - effectiveClarity * 0.44f).coerceIn(0.46f, 0.96f)
        else -> (0.96f - effectiveClarity * 0.30f).coerceIn(0.64f, 0.96f)
    }
    val pillColorBase = lerp(chromeSolid, palette.accent, resolvedChrome.tinted * if (isDark) 0.04f else 0.04f)
    val pillSurface = if (reduced) chromeSolid else pillColorBase.copy(alpha = basePillAlpha)

    val sheetAlpha = if (reduced) {
        1f
    } else {
        (0.97f - effectiveClarity * 0.10f).coerceIn(0.86f, 0.98f)
    }
    val sheetSurface = palette.sheet.copy(alpha = sheetAlpha)

    val outlineAlphaMult = if (glassPrefs.glassOutlines && !reduced) 1f else 0f
    val usePhotoTheme = wallpaperTheme != null && wallpaperTheme.isActive
    return GlassLook(
        isDark = isDark,
        prefs = glassPrefs,
        dynamicColor = if (usePhotoTheme) false else useDynamic,
        accent = if (usePhotoTheme) wallpaperTheme.accent else palette.accent,
        secondaryAccent = if (usePhotoTheme) wallpaperTheme.secondary else palette.secondaryAccent,
        textPrimary = palette.textPrimary,
        textSecondary = palette.textSecondary,
        textMuted = palette.textMuted,
        cardSurface = solidCell,
        solidSurface = solidCell,
        cardBorder = palette.divider.copy(alpha = if (isDark) 0.55f else 0.45f),
        pillSurface = pillSurface,
        moduleSurface = solidCell,
        chrome = pillSurface,
        chromeSolid = chromeSolid,
        page = palette.background,
        rimHi = if (isDark) Color(0x48FFFFFF).copy(alpha = 0.28f * outlineAlphaMult) else Color(0xCCFFFFFF).copy(alpha = 0.80f * outlineAlphaMult),
        rimMid = if (isDark) Color(0x16FFFFFF).copy(alpha = 0.09f * outlineAlphaMult) else Color(0x2EFFFFFF).copy(alpha = 0.18f * outlineAlphaMult),
        rimLo = if (isDark) Color(0x24FFFFFF).copy(alpha = 0.14f * outlineAlphaMult) else Color(0x1A000000).copy(alpha = 0.10f * outlineAlphaMult),
        highlight = if (isDark) Color(0x2EFFFFFF) else Color(0xCCFFFFFF),
        platter = if (isDark) Color(0x22FFFFFF) else Color(0x12000000),
        thumb = if (isDark) Color(0xFF636366) else Color(0xFFFFFFFF),
        dim = if (isDark) Color(0x78000000) else Color(0x36000000),
        sheet = sheetSurface,
        separator = palette.divider,
        fill = palette.elevated,
        fill2 = if (isDark) Color(0xFF2C2C2E) else Color(0xFFEBEBF0),
        shadow = if (isDark) Color(0x52000000) else Color(0x16000000),
        danger = palette.red,
        warning = palette.orange,
        success = palette.green,
        latin = latin,
        wallpaperTheme = wallpaperTheme,
        effectiveClarity = effectiveClarity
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
    themeMode: AppThemeMode = if (isDark) AppThemeMode.DARK else AppThemeMode.LIGHT,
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
            glassPrefs.alwaysBlur && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S -> glassPrefs
            glassPrefs.advancedGlassMode == app.novavpn.domain.model.AdvancedGlassMode.OFF -> glassPrefs
            lowPowerOrWeak && !glassPrefs.reduceTransparency -> glassPrefs.copy(reduceTransparency = true)
            else -> glassPrefs
        }
    }
    val look = remember(isDark, effectivePrefs, dynamicColor, colorScheme, latin, themeMode) {
        computeGlassLook(
            isDark = isDark,
            glassPrefs = effectivePrefs,
            dynamicColor = dynamicColor,
            colorScheme = colorScheme,
            latin = latin,
            wallpaperTheme = null,
            themeMode = themeMode
        )
    }

    CompositionLocalProvider(
        LocalGlassLook provides look,
        LocalAdvancedGlassEnabled provides ((advancedGlassEnabled || effectivePrefs.alwaysBlur) && !batterySaver),
        content = content
    )
}

fun computeGlassSpec(
    role: GlassSurfaceRole,
    look: GlassLook,
    isTv: Boolean = false,
    renderEffectSupported: Boolean = isGlassRenderEffectSupported(),
    lensAllowed: Boolean = GlassPerfGate.isLensAllowed(),
    isActive: Boolean = false,
    accentColor: Color? = null,
    backdropAvailable: Boolean = true
): GlassSpec {
    val clarity = look.effectiveClarity
    val tier = when {
        !renderEffectSupported || isTv || look.reduced -> GlassRenderTier.FLAT_TRANSLUCENT
        lensAllowed && look.prefs.fullLiquidGlass -> GlassRenderTier.LENS_AGSL
        else -> GlassRenderTier.BLUR_RENDEREFFECT
    }
    val resolvedParams = NovaGlassMaterial.resolveChrome(
        clarity = clarity,
        tier = tier,
        isDark = look.isDark,
        outlines = look.prefs.glassOutlines,
        fullLiquidGlass = look.prefs.fullLiquidGlass,
        reducedMotion = look.reduced,
        highContrast = look.reduced,
        surfaceTint = look.chromeSolid
    )
    val effectiveAccent = accentColor?.takeIf { it.isSpecified } ?: look.accent
    val canLiveGlass = !look.reduced && !isTv && renderEffectSupported && backdropAvailable && clarity > 0f
    val allowLensForRole = canLiveGlass && lensAllowed && look.prefs.fullLiquidGlass && clarity > 0f && role != GlassSurfaceRole.CARD

    val tintMix = (resolvedParams.tinted * 0.14f + (1f - clarity) * 0.04f).coerceIn(0.02f, 0.20f)
    val activeBoost = if (isActive) 0.10f else 0f
    val outlineMult = if (look.prefs.glassOutlines && !look.reduced) 1f else 0f
    val blurDp = if (canLiveGlass) (resolvedParams.surfaceBlurSigma * 1.4f).dp else 0.dp
    val refrScale = 0.35f + 0.35f * clarity
    val dispersionVal = if (allowLensForRole) (0.06f + 0.12f * clarity) else 0f
    val shadowStrength = 0.9f + 0.55f * (1f - clarity)

    val rimTop = Color.White.copy(alpha = (if (look.isDark) 0.36f else 0.88f) * outlineMult)
    val rimBottom = if (isActive) {
        effectiveAccent.copy(alpha = (if (look.isDark) 0.42f else 0.32f) * outlineMult)
    } else {
        Color.White.copy(alpha = (if (look.isDark) 0.16f else 0.44f) * outlineMult)
    }

    return when (role) {
        GlassSurfaceRole.CONTROL -> {
            val alpha = when {
                look.reduced -> 1f
                canLiveGlass -> (0.82f - 0.38f * clarity).coerceIn(0.36f, 0.86f)
                else -> (0.94f - 0.12f * clarity).coerceIn(0.80f, 0.96f)
            }
            val baseTint = if (isActive) {
                lerp(look.fill2, effectiveAccent, 0.22f + tintMix)
            } else {
                lerp(look.fill, effectiveAccent, tintMix)
            }
            GlassSpec(
                role = role,
                blurRadius = if (canLiveGlass) (blurDp * 0.85f).coerceAtLeast(3.dp) else 0.dp,
                lensHeightFraction = refrScale * 0.20f,
                lensAmountFraction = refrScale * 0.42f,
                lensMinHeightPx = 4f,
                lensMaxHeightPx = 18f,
                lensMinAmountPx = 8f,
                lensMaxAmountPx = 32f,
                dispersion = dispersionVal,
                tintColor = baseTint.copy(alpha = alpha),
                surfaceAlpha = alpha,
                rimWidth = if (outlineMult > 0f) 0.8.dp else 0.dp,
                rimTopColor = rimTop,
                rimBottomColor = rimBottom,
                specularColor = Color.White,
                specularAlpha = (if (look.isDark) 0.22f else 0.48f) * outlineMult,
                shadowRadius = if (look.reduced || isTv) 0.dp else 4.dp,
                enableBlur = canLiveGlass,
                enableLens = allowLensForRole,
                enableVibrancy = canLiveGlass,
                resolvedParams = resolvedParams
            )
        }
        GlassSurfaceRole.BUTTON -> {
            val alpha = when {
                look.reduced -> 1f
                canLiveGlass -> ((if (isActive) 0.72f else 0.64f) - 0.26f * clarity).coerceIn(0.32f, 0.86f)
                else -> if (look.isDark) 0.88f else 0.92f
            }
            val baseTint = if (isActive || accentColor != null) {
                lerp(look.pillSurface.copy(alpha = 1f), effectiveAccent, (0.18f + tintMix + activeBoost).coerceAtMost(0.42f))
            } else {
                look.pillSurface.copy(alpha = 1f)
            }
            GlassSpec(
                role = role,
                blurRadius = blurDp,
                lensHeightFraction = refrScale * 0.24f,
                lensAmountFraction = refrScale * 0.48f,
                lensMinHeightPx = 4f,
                lensMaxHeightPx = 28f,
                lensMinAmountPx = 8f,
                lensMaxAmountPx = 56f,
                dispersion = dispersionVal,
                tintColor = baseTint.copy(alpha = alpha),
                surfaceAlpha = alpha,
                rimWidth = if (outlineMult > 0f) 0.95.dp else 0.dp,
                rimTopColor = rimTop,
                rimBottomColor = rimBottom,
                specularColor = Color.White,
                specularAlpha = (if (look.isDark) 0.16f else 0.34f) * outlineMult,
                shadowRadius = if (look.reduced || isTv) 0.dp else (10.dp * shadowStrength).coerceIn(6.dp, 22.dp),
                enableBlur = canLiveGlass,
                enableLens = allowLensForRole,
                enableVibrancy = canLiveGlass,
                resolvedParams = resolvedParams
            )
        }
        GlassSurfaceRole.CHROME -> {
            val alpha = when {
                look.reduced -> 1f
                canLiveGlass -> (0.90f - 0.42f * clarity).coerceIn(0.42f, 0.92f)
                else -> look.pillSurface.alpha
            }
            val baseTint = lerp(look.chromeSolid, effectiveAccent, tintMix)
            GlassSpec(
                role = role,
                blurRadius = blurDp,
                lensHeightFraction = refrScale * 0.24f,
                lensAmountFraction = refrScale * 0.48f,
                lensMinHeightPx = 4f,
                lensMaxHeightPx = 36f,
                lensMinAmountPx = 8f,
                lensMaxAmountPx = 68f,
                dispersion = dispersionVal,
                tintColor = baseTint.copy(alpha = alpha),
                surfaceAlpha = alpha,
                rimWidth = if (outlineMult > 0f) 0.9.dp else 0.dp,
                rimTopColor = rimTop,
                rimBottomColor = rimBottom,
                specularColor = Color.White,
                specularAlpha = (if (look.isDark) 0.12f else 0.26f) * outlineMult,
                shadowRadius = if (look.reduced || isTv) 0.dp else (12.dp * shadowStrength).coerceIn(6.dp, 20.dp),
                enableBlur = canLiveGlass,
                enableLens = allowLensForRole,
                enableVibrancy = canLiveGlass,
                resolvedParams = resolvedParams
            )
        }
        GlassSurfaceRole.SURFACE -> {
            val alpha = when {
                look.reduced -> 1f
                else -> (0.97f - 0.12f * clarity).coerceIn(0.84f, 0.98f)
            }
            val baseTint = lerp(look.sheet.copy(alpha = 1f), effectiveAccent, tintMix * 0.65f)
            GlassSpec(
                role = role,
                blurRadius = blurDp,
                lensHeightFraction = refrScale * 0.18f,
                lensAmountFraction = refrScale * 0.36f,
                lensMinHeightPx = 4f,
                lensMaxHeightPx = 28f,
                lensMinAmountPx = 8f,
                lensMaxAmountPx = 48f,
                dispersion = dispersionVal * 0.7f,
                tintColor = baseTint.copy(alpha = alpha),
                surfaceAlpha = alpha,
                rimWidth = if (outlineMult > 0f) 0.85.dp else 0.dp,
                rimTopColor = rimTop,
                rimBottomColor = rimBottom,
                specularColor = Color.White,
                specularAlpha = (if (look.isDark) 0.11f else 0.24f) * outlineMult,
                shadowRadius = if (look.reduced || isTv) 0.dp else (16.dp * shadowStrength).coerceIn(8.dp, 28.dp),
                enableBlur = canLiveGlass,
                enableLens = allowLensForRole,
                enableVibrancy = canLiveGlass,
                resolvedParams = resolvedParams
            )
        }
        GlassSurfaceRole.CARD -> {
            val alpha = when {
                look.reduced -> 1f
                isActive -> if (look.isDark) 0.90f else 0.94f
                else -> if (look.isDark) 0.94f else 0.96f
            }
            val baseTint = if (accentColor != null && accentColor.isSpecified) {
                if (accentColor.alpha < 1f) accentColor.compositeOver(look.cardSurface) else accentColor
            } else {
                lerp(look.cardSurface, effectiveAccent, if (isActive) tintMix * 0.8f else 0f)
            }
            GlassSpec(
                role = role,
                blurRadius = if (canLiveGlass) (blurDp * 0.75f).coerceAtLeast(3.dp) else 0.dp,
                lensHeightFraction = refrScale * 0.14f,
                lensAmountFraction = refrScale * 0.28f,
                lensMinHeightPx = 4f,
                lensMaxHeightPx = 16f,
                lensMinAmountPx = 6f,
                lensMaxAmountPx = 28f,
                dispersion = 0f,
                tintColor = baseTint.copy(alpha = alpha),
                surfaceAlpha = alpha,
                rimWidth = if (isActive) 0.9.dp else 0.7.dp,
                rimTopColor = rimTop.copy(alpha = rimTop.alpha * 0.65f),
                rimBottomColor = rimBottom.copy(alpha = rimBottom.alpha * 0.65f),
                specularColor = Color.White,
                specularAlpha = (if (look.isDark) 0.08f else 0.16f) * outlineMult,
                shadowRadius = if (isActive && !look.reduced && !isTv) 8.dp else 0.dp,
                enableBlur = canLiveGlass,
                enableLens = false,
                enableVibrancy = canLiveGlass,
                resolvedParams = resolvedParams
            )
        }
    }
}

@Composable
fun resolveGlassSpec(
    role: GlassSurfaceRole,
    isActive: Boolean = false,
    accentColor: Color? = null,
    backdropAvailable: Boolean = LocalGlassChrome.current?.wall != null
): GlassSpec {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val lensAllowed = LocalAdvancedGlassEnabled.current
    val renderEffectSupported = isGlassRenderEffectSupported()
    return remember(
        role,
        look,
        isTv,
        renderEffectSupported,
        lensAllowed,
        isActive,
        accentColor,
        backdropAvailable
    ) {
        computeGlassSpec(
            role = role,
            look = look,
            isTv = isTv,
            renderEffectSupported = renderEffectSupported,
            lensAllowed = lensAllowed,
            isActive = isActive,
            accentColor = accentColor,
            backdropAvailable = backdropAvailable
        )
    }
}
