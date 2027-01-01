// Adapted from sdegenaar/liquid_glass_widgets (MIT), shaders/liquid_glass_render.frag, shaders/interactive_indicator.frag & shaders/lens_content_warp.frag
package app.novavpn.ui.glass.shaders

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntSize
import app.novavpn.ui.glass.NovaGlassResolvedParams

internal const val LIQUID_LENS_AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float uCornerRadius;
uniform float uThickness;
uniform float uRefractiveIndex;
uniform float uLightAngle;
uniform float uRimLight;
uniform float uRimShade;
uniform float uRimShadeEnds;
uniform float uBodyShade;
uniform float uSaturation;
uniform float uEdgeAbsorption;
uniform float uFrost;
uniform float uFrostOpacity;
uniform float uPinch;
uniform float uChromaticAberration;
uniform float uIsBarIndicator;
uniform half4 uGlassColor;

float sdRoundedBox(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - halfSize + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float2 sdNormal(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - halfSize + r;
    float2 s = sign(p);
    if (q.x > 0.0 && q.y > 0.0) {
        return s * normalize(q);
    }
    return abs(q.x) > abs(q.y) ? float2(s.x, 0.0) : float2(0.0, s.y);
}

half4 sampleClamped(float2 pos, float2 safeMax) {
    return uBackdrop.eval(clamp(pos, float2(0.0), safeMax));
}

half4 main(float2 fragCoord) {
    float2 safeMax = max(uSize - float2(1.0), float2(1.0));
    float2 halfSize = 0.5 * uSize;
    float r = clamp(uCornerRadius, 0.0, min(halfSize.x, halfSize.y));
    float2 p = fragCoord - halfSize;

    float sd = sdRoundedBox(p, halfSize, r);
    if (sd > 0.5) {
        return sampleClamped(fragCoord, safeMax);
    }

    float edgeDist = clamp(-sd, 0.0, max(uThickness, 1.0));
    float thicknessNorm = edgeDist / max(uThickness, 1.0);
    // Paraxial (uLensModel = 1) convex edge curve: smooth bevel deflection that vanishes toward interior
    float bevel = pow(max(1.0 - thicknessNorm, 0.0), 1.65);
    float2 normal = sdNormal(p, halfSize, r);

    float iorDelta = max(uRefractiveIndex - 1.0, 0.0);
    float pinchMag = 1.0 + uPinch * 0.45;
    float refractLen = uThickness * iorDelta * bevel * pinchMag;
    float2 refractCoord = fragCoord - normal * refractLen;

    // Chromatic dispersion: matches interactive_indicator.frag + liquid_glass_render.frag bar CA gate (max 0.36)
    float barCa = uIsBarIndicator * clamp(uPinch * 0.9, 0.0, 0.36);
    float effectiveCA = max(uChromaticAberration, barCa);
    half4 lensSample;
    if (effectiveCA > 0.002) {
        float2 caShift = normal * (refractLen * effectiveCA * 0.72 + effectiveCA * bevel * 10.0);
        half rCh = sampleClamped(refractCoord + caShift, safeMax).r;
        half gCh = sampleClamped(refractCoord, safeMax).g;
        half bCh = sampleClamped(refractCoord - caShift, safeMax).b;
        half aCh = sampleClamped(refractCoord, safeMax).a;
        lensSample = half4(rCh, gCh, bCh, aCh);
    } else {
        lensSample = sampleClamped(refractCoord, safeMax);
    }

    // Subtle multi-tap frost diffusion when effectiveFrost > 0
    if (uFrost > 0.2 && uFrostOpacity > 0.01) {
        float fStep = clamp(uFrost * 0.42, 0.5, 4.0);
        half4 fBlur = (
            sampleClamped(refractCoord + float2(fStep, fStep * 0.5), safeMax) +
            sampleClamped(refractCoord - float2(fStep, fStep * 0.5), safeMax) +
            sampleClamped(refractCoord + float2(-fStep * 0.5, fStep), safeMax) +
            sampleClamped(refractCoord - float2(-fStep * 0.5, fStep), safeMax)
        ) * half(0.25);
        lensSample = mix(lensSample, fBlur, half(clamp(uFrostOpacity * 0.65, 0.0, 0.65)));
    }

    // Unpremultiply backdrop color before grading
    half bgAlpha = max(lensSample.a, half(0.0001));
    half3 bgRgb = lensSample.rgb / bgAlpha;

    // Tint & veil mix
    half tintAlpha = uGlassColor.a;
    half3 tintedRgb = mix(bgRgb, uGlassColor.rgb, tintAlpha);

    // Saturation & bodyShade
    half3 lumaWeights = half3(0.2126, 0.7152, 0.0722);
    half luma = dot(tintedRgb, lumaWeights);
    tintedRgb = mix(half3(luma), tintedRgb, half(clamp(uSaturation, 0.0, 2.5)));
    half lumaAfter = dot(tintedRgb, lumaWeights);
    tintedRgb *= half(1.0 - clamp(uBodyShade, 0.0, 0.90) * float(lumaAfter * lumaAfter));

    // Edge absorption
    tintedRgb *= half(1.0 - uEdgeAbsorption * bevel * 2.0);

    // Directional rim highlight & shade (only when outlines are active via uRimLight / uRimShade)
    float edgeBand = clamp(1.0 - abs(sd) / 2.6, 0.0, 1.0);
    float2 lightDir = float2(cos(uLightAngle), sin(uLightAngle));
    float dirDot = dot(normal, lightDir);
    float endBoost = clamp(abs(normal.x) * uRimShadeEnds + (1.0 - uRimShadeEnds), 0.0, 1.0);

    float lightAdd = max(dirDot, 0.0) * edgeBand * uRimLight * 0.28 + edgeBand * uRimLight * 0.08;
    float shadeSub = max(-dirDot, 0.0) * edgeBand * uRimShade * endBoost * 0.14;
    tintedRgb = clamp(tintedRgb + half3(half(lightAdd - shadeSub)), half3(0.0), half3(1.0));

    half edgeAA = half(1.0 - smoothstep(-0.5, 0.5, sd));
    return half4(tintedRgb * edgeAA, edgeAA);
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class LiquidLensEffectHolder {
    private val shader: RuntimeShader? = runCatching {
        RuntimeShader(LIQUID_LENS_AGSL)
    }.onFailure { err ->
        Log.w("NovaLiquidLens", "AGSL shader compilation failed; falling back", err)
    }.getOrNull()

    fun buildRenderEffect(
        widthPx: Float,
        heightPx: Float,
        cornerRadiusPx: Float,
        params: NovaGlassResolvedParams,
        pinch: Float = 0f,
        isBarIndicator: Float = 0f,
        chromaticAberration: Float = 0f,
        thicknessOverride: Float? = null,
        refractiveIndexOverride: Float? = null,
        rimShadeEndsOverride: Float? = null
    ): RenderEffect? {
        val activeShader = shader ?: return null
        return runCatching {
            activeShader.setFloatUniform("uSize", widthPx.coerceAtLeast(1f), heightPx.coerceAtLeast(1f))
            activeShader.setFloatUniform("uCornerRadius", cornerRadiusPx)
            activeShader.setFloatUniform("uThickness", thicknessOverride ?: params.effectiveThickness)
            activeShader.setFloatUniform("uRefractiveIndex", refractiveIndexOverride ?: params.refractiveIndex)
            activeShader.setFloatUniform("uLightAngle", params.lightAngle)
            activeShader.setFloatUniform("uRimLight", params.rimLight)
            activeShader.setFloatUniform("uRimShade", params.rimShade)
            activeShader.setFloatUniform("uRimShadeEnds", rimShadeEndsOverride ?: params.rimShadeEnds)
            activeShader.setFloatUniform("uBodyShade", params.bodyShade)
            activeShader.setFloatUniform("uSaturation", params.saturation)
            activeShader.setFloatUniform("uEdgeAbsorption", params.edgeAbsorption)
            activeShader.setFloatUniform("uFrost", params.effectiveFrost)
            activeShader.setFloatUniform("uFrostOpacity", params.frostOpacity)
            activeShader.setFloatUniform("uPinch", pinch.coerceIn(0f, 1.5f))
            activeShader.setFloatUniform("uChromaticAberration", chromaticAberration.coerceIn(0f, 0.5f))
            activeShader.setFloatUniform("uIsBarIndicator", isBarIndicator.coerceIn(0f, 1f))
            activeShader.setFloatUniform(
                "uGlassColor",
                params.glassColor.red,
                params.glassColor.green,
                params.glassColor.blue,
                params.glassColor.alpha
            )
            RenderEffect.createRuntimeShaderEffect(activeShader, "uBackdrop")
        }.onFailure { err ->
            Log.w("NovaLiquidLens", "AGSL renderEffect failed; falling back", err)
        }.getOrNull()
    }
}

fun Modifier.liquidLensBackdropEffect(
    params: NovaGlassResolvedParams,
    cornerRadiusPx: Float,
    sizeState: IntSize,
    holder: LiquidLensEffectHolder?,
    pinch: Float = 0f,
    isBarIndicator: Float = 0f,
    chromaticAberration: Float = 0f
): Modifier {
    if (sizeState.width <= 0 || sizeState.height <= 0) return this
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && params.usesLiquidGlass && holder != null) {
        val fx = holder.buildRenderEffect(
            widthPx = sizeState.width.toFloat(),
            heightPx = sizeState.height.toFloat(),
            cornerRadiusPx = cornerRadiusPx,
            params = params,
            pinch = pinch,
            isBarIndicator = isBarIndicator,
            chromaticAberration = chromaticAberration
        )
        if (fx != null) {
            return this.graphicsLayer {
                renderEffect = fx.asComposeRenderEffect()
            }
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && params.surfaceBlurSigma > 0.1f) {
        val sigma = params.surfaceBlurSigma
        return this.graphicsLayer {
            renderEffect = RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP)
                .asComposeRenderEffect()
        }
    }
    return this
}
