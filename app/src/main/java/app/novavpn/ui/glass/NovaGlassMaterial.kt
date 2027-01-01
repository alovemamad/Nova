// Adapted from mornyeapp/Mornye (LGPL-3.0), theme/mornye_chrome.dart
// & sdegenaar/liquid_glass_widgets (MIT), lib/src/liquid_glass_settings.dart
package app.novavpn.ui.glass

import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI

enum class GlassRenderTier {
    LENS_AGSL,         // API 33+ RuntimeShader + RenderEffect
    BLUR_RENDEREFFECT, // API 31-32 RenderEffect.createBlurEffect + tint
    FLAT_TRANSLUCENT   // API < 31 flat translucent (zero fake blur)
}

@Immutable
data class LiquidGlassPreset(
    val baseGlassColor: Color,
    val saturation: Float,
    val blur: Float,
    val blurWeight: Float,
    val frost: Float,
    val frostOpacity: Float,
    val frostClamp: Float,
    val frostWeight: Float,
    val thickness: Float,
    val refractiveIndex: Float,
    val lightAngle: Float,
    val lightIntensity: Float,
    val ambientStrength: Float,
    val fresnelStrength: Float,
    val chromaticAberration: Float,
    val edgeAbsorption: Float,
    val rimShade: Float,
    val rimShadeEnds: Float,
    val rimLight: Float,
    val bodyShade: Float,
    val shadowColor: Color,
    val shadowBlurDp: Dp,
    val shadowOffsetYDp: Dp
)

@Immutable
data class NovaGlassResolvedParams(
    val clarity: Float,
    val tier: GlassRenderTier,
    val usesLiquidGlass: Boolean,
    val tinted: Float,
    val thinned: Float,
    val cleared: Float,
    val veil: Float,
    val density: Float,
    val tintStrength: Float,
    val surfaceBlurSigma: Float,
    val movingBlurSigma: Float,
    val frostedBlurSigma: Float,
    val effectiveFrost: Float,
    val effectiveThickness: Float,
    val refractiveIndex: Float,
    val saturation: Float,
    val bodyShade: Float,
    val edgeAbsorption: Float,
    val rimLight: Float,
    val rimShade: Float,
    val rimShadeEnds: Float,
    val lightAngle: Float,
    val frostOpacity: Float,
    val frostClamp: Float,
    val glassColor: Color,
    val surfaceAlpha: Float,
    val outlineAlpha: Float,
    val maxTextContrastGuaranteed: Boolean
)

/**
 * Exact Mornye P1 + P2b glass constants & clarity-to-material mapping.
 */
object NovaGlassMaterial {
    const val REST_CLARITY = 0.75f
    const val TINTED_MIN_CLARITY = 0.20f
    const val CLEAR_VEIL = 0.35f
    const val MOVING_BLUR_SIGMA = 3f
    const val FROSTED_BLUR_SIGMA = 3f
    const val BASE_REFRACTION_DEPTH = 0.30f

    val Ios27Light = LiquidGlassPreset(
        baseGlassColor = Color(0x87F8F8F8),
        saturation = 2.1f,
        blur = 0.6f,
        blurWeight = 0.8f,
        frost = 8f,
        frostOpacity = 0.5f,
        frostClamp = 0.4f,
        frostWeight = 2.0f,
        thickness = 32f,
        refractiveIndex = 1.24f,
        lightAngle = (PI / 2.0).toFloat(),
        lightIntensity = 0f,
        ambientStrength = 0f,
        fresnelStrength = 0f,
        chromaticAberration = 0f,
        edgeAbsorption = 0.035f,
        rimShade = 1f,
        rimShadeEnds = 0.3f,
        rimLight = 1f,
        bodyShade = 0f,
        shadowColor = Color(0x0A000000),
        shadowBlurDp = 10.dp,
        shadowOffsetYDp = 7.dp
    )

    val Ios27Dark = LiquidGlassPreset(
        baseGlassColor = Color(0x1FFFFFFF),
        saturation = 1.4f,
        blur = 0.6f,
        blurWeight = 2.5f,
        frost = 8f,
        frostOpacity = 0.5f,
        frostClamp = -0.45f,
        frostWeight = 1.0f,
        thickness = 32f,
        refractiveIndex = 1.24f,
        lightAngle = -(PI / 2.0).toFloat(),
        lightIntensity = 0f,
        ambientStrength = 0f,
        fresnelStrength = 0f,
        chromaticAberration = 0f,
        edgeAbsorption = 0.035f,
        rimShade = 1f,
        rimShadeEnds = 0f,
        rimLight = 1.15f,
        bodyShade = 0.55f,
        shadowColor = Color.Transparent,
        shadowBlurDp = 0.dp,
        shadowOffsetYDp = 0.dp
    )

    val Ios27Indicator = LiquidGlassPreset(
        baseGlassColor = Color.Transparent,
        saturation = 1.0f,
        blur = 0f,
        blurWeight = 0f,
        frost = 0f,
        frostOpacity = 0f,
        frostClamp = 0f,
        frostWeight = 0f,
        thickness = 28f,
        refractiveIndex = 1.17f,
        lightAngle = (PI / 2.0).toFloat(),
        lightIntensity = 0f,
        ambientStrength = 0f,
        fresnelStrength = 0f,
        chromaticAberration = 0f,
        edgeAbsorption = 0f,
        rimShade = 1f,
        rimShadeEnds = 0.56f,
        rimLight = 1f,
        bodyShade = 0f,
        shadowColor = Color.Transparent,
        shadowBlurDp = 0.dp,
        shadowOffsetYDp = 0.dp
    )

    fun currentTier(sdkInt: Int = Build.VERSION.SDK_INT, alwaysBlur: Boolean = false): GlassRenderTier {
        return when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> GlassRenderTier.LENS_AGSL
            sdkInt >= Build.VERSION_CODES.S -> GlassRenderTier.BLUR_RENDEREFFECT
            else -> GlassRenderTier.FLAT_TRANSLUCENT
        }
    }

    fun blurSigmaForClarity(clarity: Float): Float {
        val c = clarity.coerceIn(0f, 1f)
        return when {
            c >= 0.9f -> 2f
            c >= 0.6f -> 6f
            else -> 16f
        }
    }

    fun resolveChrome(
        clarity: Float,
        tier: GlassRenderTier,
        isDark: Boolean,
        isSemantic: Boolean = false,
        outlines: Boolean = true,
        fullLiquidGlass: Boolean = true,
        reducedMotion: Boolean = false,
        highContrast: Boolean = false,
        surfaceTint: Color = if (isDark) Color(0xFF14181F) else Color(0xFFF3F6FA),
        refractionDepth: Float = BASE_REFRACTION_DEPTH,
        isMovingOrAdaptive: Boolean = false
    ): NovaGlassResolvedParams {
        val c = clarity.coerceIn(0f, 1f)
        val tinted = ((REST_CLARITY - c) / (REST_CLARITY - TINTED_MIN_CLARITY)).coerceIn(0f, 1f)
        val thinned = ((c - REST_CLARITY) / (1f - REST_CLARITY)).coerceIn(0f, 1f)
        val cleared = if (isSemantic) 0f else thinned
        val veil = androidx.compose.ui.util.lerp(1f, CLEAR_VEIL, cleared)
        val density = (1f - cleared).coerceIn(0f, 1f)
        val tintStrength = (1f - c) * (1f - c)

        val surfaceBlur = if (isMovingOrAdaptive) MOVING_BLUR_SIGMA else blurSigmaForClarity(c)
        val preset = if (isDark) Ios27Dark else Ios27Light

        val usesLiquidGlass = c > 0f &&
            fullLiquidGlass &&
            !highContrast &&
            !reducedMotion &&
            tier == GlassRenderTier.LENS_AGSL

        val baseWithTint = lerp(preset.baseGlassColor, surfaceTint.copy(alpha = 0.92f), tinted)
        val resolvedAlpha = when {
            highContrast -> 1f
            c <= 0.001f -> 0.96f
            tier == GlassRenderTier.FLAT_TRANSLUCENT -> (0.94f - 0.14f * c).coerceIn(0.78f, 0.96f)
            else -> (baseWithTint.alpha * veil + tintStrength * 0.42f).coerceIn(0.10f, 0.96f)
        }
        val finalColor = baseWithTint.copy(alpha = resolvedAlpha)
        val outlineMult = if (outlines && !highContrast) 1f else 0f

        return NovaGlassResolvedParams(
            clarity = c,
            tier = tier,
            usesLiquidGlass = usesLiquidGlass,
            tinted = tinted,
            thinned = thinned,
            cleared = cleared,
            veil = veil,
            density = density,
            tintStrength = tintStrength,
            surfaceBlurSigma = if (tier == GlassRenderTier.FLAT_TRANSLUCENT || highContrast || c <= 0f) 0f else surfaceBlur,
            movingBlurSigma = if (tier == GlassRenderTier.FLAT_TRANSLUCENT || highContrast || c <= 0f) 0f else MOVING_BLUR_SIGMA,
            frostedBlurSigma = if (tier == GlassRenderTier.FLAT_TRANSLUCENT || highContrast || c <= 0f) 0f else FROSTED_BLUR_SIGMA,
            effectiveFrost = preset.frost * density,
            effectiveThickness = preset.thickness * (refractionDepth / BASE_REFRACTION_DEPTH),
            refractiveIndex = preset.refractiveIndex,
            saturation = preset.saturation,
            bodyShade = preset.bodyShade,
            edgeAbsorption = preset.edgeAbsorption,
            rimLight = preset.rimLight * outlineMult,
            rimShade = preset.rimShade * outlineMult,
            rimShadeEnds = preset.rimShadeEnds,
            lightAngle = preset.lightAngle,
            frostOpacity = preset.frostOpacity,
            frostClamp = preset.frostClamp,
            glassColor = finalColor,
            surfaceAlpha = resolvedAlpha,
            outlineAlpha = if (outlines && !highContrast) {
                (if (isDark) 0.24f else 0.56f) * (0.45f + 0.55f * c)
            } else {
                0f
            },
            maxTextContrastGuaranteed = true
        )
    }
}

/**
 * Spec T2/T7 continuous clarity mapping convenience entry point.
 */
fun glassParamsFor(
    clarity: Float,
    tier: GlassRenderTier,
    isDark: Boolean = true,
    outlines: Boolean = true,
    fullLiquidGlass: Boolean = true,
    reducedMotion: Boolean = false
): NovaGlassResolvedParams = NovaGlassMaterial.resolveChrome(
    clarity = clarity,
    tier = tier,
    isDark = isDark,
    outlines = outlines,
    fullLiquidGlass = fullLiquidGlass,
    reducedMotion = reducedMotion
)
