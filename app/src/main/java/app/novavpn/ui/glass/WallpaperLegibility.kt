package app.novavpn.ui.glass

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val MAX_SCRIM_ALPHA = 0.85f
private const val MIN_SCRIM_ALPHA_NORMAL = 0.35f
private const val MIN_SCRIM_ALPHA_REDUCED = 0.55f
private const val SCRIM_ALPHA_STEP = 0.05f

private val NovaOnAccentDark = Color(0xFF041412)

@Immutable
data class WallpaperScrim(
    val color: Color,
    val alpha: Float,
    val edgeAlpha: Float,
    val needsExtraBlur: Boolean = false
)

@Immutable
data class WallpaperThemeOverride(
    val accent: Color,
    val secondary: Color,
    val onAccent: Color,
    val onSecondary: Color,
    val scrim: WallpaperScrim,
    val isActive: Boolean,
    val forcePureTextPrimary: Boolean = false
)

fun srgbGrayFromLuminance(luminance: Float): Color {
    val channel = delinearizeSrgbChannel(luminance.coerceIn(0f, 1f))
    return Color(channel, channel, channel, 1f)
}

fun computeWallpaperScrim(
    palette: WallpaperPalette,
    isDark: Boolean,
    page: Color,
    cardSurface: Color,
    textPrimary: Color,
    textSecondary: Color,
    reduceTransparency: Boolean
): Pair<WallpaperScrim, Boolean> {
    val opaquePage = page.copy(alpha = 1f)
    val scrimColor = if (isDark) {
        lerp(Color.Black, opaquePage, 0.25f)
    } else {
        lerp(Color.White, opaquePage, 0.20f)
    }
    val worstImageColor = srgbGrayFromLuminance(
        if (isDark) palette.brightLuminance else palette.darkLuminance
    )
    val startAlpha = if (reduceTransparency) MIN_SCRIM_ALPHA_REDUCED else MIN_SCRIM_ALPHA_NORMAL

    var chosenAlpha = MAX_SCRIM_ALPHA
    var metContrast = false
    var candidate = startAlpha
    while (candidate <= MAX_SCRIM_ALPHA + 0.001f) {
        val alpha = candidate.coerceAtMost(MAX_SCRIM_ALPHA)
        val worstBg = lerp(worstImageColor, scrimColor, alpha)
        val effectiveBg = cardSurface.compositeOver(worstBg)
        val primaryCardOk = wcagContrastRatio(textPrimary, effectiveBg) >= 4.5f
        val secondaryCardOk = wcagContrastRatio(textSecondary, effectiveBg) >= 3.0f
        val primaryWallOk = wcagContrastRatio(textPrimary, worstBg) >= 4.5f
        val secondaryWallOk = wcagContrastRatio(textSecondary, worstBg) >= 3.0f
        if (primaryCardOk && secondaryCardOk && primaryWallOk && secondaryWallOk) {
            chosenAlpha = alpha
            metContrast = true
            break
        }
        candidate += SCRIM_ALPHA_STEP
    }

    val maxWorstBg = lerp(worstImageColor, scrimColor, chosenAlpha)
    val maxEffectiveBg = cardSurface.compositeOver(maxWorstBg)
    val forcePureTextPrimary = !metContrast && (
        wcagContrastRatio(textPrimary, maxEffectiveBg) < 4.5f ||
            wcagContrastRatio(textPrimary, maxWorstBg) < 4.5f
        )

    val edgeAlpha = (chosenAlpha * 0.25f).coerceIn(0.10f, 0.20f)
    return WallpaperScrim(
        color = scrimColor,
        alpha = chosenAlpha,
        edgeAlpha = edgeAlpha,
        needsExtraBlur = !metContrast
    ) to forcePureTextPrimary
}

fun ensureLegibleAccent(
    rawAccent: Color,
    effectiveBg: Color,
    scrimBg: Color = effectiveBg,
    isDark: Boolean
): Color {
    if (!rawAccent.isSpecified) return Color.Unspecified
    val (h, rawS, rawL) = rgbToHsl(rawAccent.red, rawAccent.green, rawAccent.blue)
    val clampedS = if (isDark) {
        rawS.coerceAtLeast(0.45f)
    } else {
        rawS.coerceAtMost(0.85f)
    }

    var l = rawL
    var candidate = hslToColor(h, clampedS, l)
    var steps = 0
    while (steps < 34) {
        val cardOk = wcagContrastRatio(candidate, effectiveBg) >= 3.0f
        val wallOk = wcagContrastRatio(candidate, scrimBg) >= 3.0f
        if (cardOk && wallOk) {
            return candidate
        }
        val nextL = if (isDark) {
            (l + 0.03f).coerceAtMost(0.95f)
        } else {
            (l - 0.03f).coerceAtLeast(0.15f)
        }
        if (abs(nextL - l) < 1e-4f) break
        l = nextL
        candidate = hslToColor(h, clampedS, l)
        steps++
    }
    return candidate
}

fun selectOnAccentColor(accent: Color): Color {
    if (!accent.isSpecified) return Color.White
    val whiteContrast = wcagContrastRatio(Color.White, accent)
    if (whiteContrast >= 4.5f) return Color.White
    val darkContrast = wcagContrastRatio(NovaOnAccentDark, accent)
    if (darkContrast >= 4.5f) return NovaOnAccentDark
    return if (whiteContrast >= wcagContrastRatio(Color.Black, accent)) Color.White else Color.Black
}

fun deriveAdaptiveContainerColor(surface: Color, accent: Color, isDark: Boolean): Color {
    if (!accent.isSpecified) return surface
    val weight = if (isDark) 0.28f else 0.18f
    return lerp(surface.copy(alpha = 1f), accent.copy(alpha = 1f), weight)
}

fun computeWallpaperThemeOverride(
    palette: WallpaperPalette,
    isDark: Boolean,
    page: Color,
    cardSurface: Color,
    textPrimary: Color,
    textSecondary: Color,
    reduceTransparency: Boolean,
    syncTheme: Boolean
): WallpaperThemeOverride {
    val (scrim, forcePureText) = computeWallpaperScrim(
        palette = palette,
        isDark = isDark,
        page = page,
        cardSurface = cardSurface,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        reduceTransparency = reduceTransparency
    )

    if (!syncTheme || !palette.accent.isSpecified) {
        return WallpaperThemeOverride(
            accent = Color.Unspecified,
            secondary = Color.Unspecified,
            onAccent = Color.White,
            onSecondary = Color.White,
            scrim = scrim,
            isActive = true,
            forcePureTextPrimary = forcePureText
        )
    }

    val avgScrimBg = lerp(palette.avgColor.copy(alpha = 1f), scrim.color, scrim.alpha)
    val effectiveAvgBg = cardSurface.compositeOver(avgScrimBg)

    val legibleAccent = ensureLegibleAccent(
        rawAccent = palette.accent,
        effectiveBg = effectiveAvgBg,
        scrimBg = avgScrimBg,
        isDark = isDark
    )
    val rawSecondary = if (palette.secondary.isSpecified) palette.secondary else legibleAccent
    val legibleSecondary = ensureLegibleAccent(
        rawAccent = rawSecondary,
        effectiveBg = effectiveAvgBg,
        scrimBg = avgScrimBg,
        isDark = isDark
    )

    return WallpaperThemeOverride(
        accent = legibleAccent,
        secondary = legibleSecondary,
        onAccent = selectOnAccentColor(legibleAccent),
        onSecondary = selectOnAccentColor(legibleSecondary),
        scrim = scrim,
        isActive = true,
        forcePureTextPrimary = forcePureText
    )
}

internal fun rgbToHsl(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val delta = maxC - minC
    val l = (maxC + minC) * 0.5f

    if (delta <= 1e-6f) {
        return Triple(0f, 0f, l)
    }

    val s = delta / (1f - abs(2f * l - 1f)).coerceAtLeast(1e-6f)
    val h = when (maxC) {
        r -> 60f * (((g - b) / delta) % 6f)
        g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }

    return Triple(h, s.coerceIn(0f, 1f), l.coerceIn(0f, 1f))
}

internal fun hslToColor(h: Float, s: Float, l: Float, alpha: Float = 1f): Color {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val light = l.coerceIn(0f, 1f)

    val c = (1f - abs(2f * light - 1f)) * sat
    val x = c * (1f - abs((hue / 60f) % 2f - 1f))
    val m = light - c * 0.5f

    val (rp, gp, bp) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (rp + m).coerceIn(0f, 1f),
        green = (gp + m).coerceIn(0f, 1f),
        blue = (bp + m).coerceIn(0f, 1f),
        alpha = alpha.coerceIn(0f, 1f)
    )
}
