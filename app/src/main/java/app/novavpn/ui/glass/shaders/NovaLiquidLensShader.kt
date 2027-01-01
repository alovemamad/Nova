// Adapted from sdegenaar/liquid_glass_widgets (MIT), shaders/liquid_glass_render.frag, shaders/interactive_indicator.frag & shaders/lens_content_warp.frag
package app.novavpn.ui.glass.shaders

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntSize
import app.novavpn.ui.glass.NovaGlassResolvedParams

private const val LIQUID_LENS_AGSL = """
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
uniform float uFrostClamp;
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
        ) * 0.25h;
        lensSample = mix(lensSample, fBlur, half(clamp(uFrostOpacity * 0.65, 0.0, 0.65)));
    }

    // Unpremultiply backdrop color before grading
    half bgAlpha = max(lensSample.a, 1e-4h);
    half3 bgRgb = lensSample.rgb / bgAlpha;

    // Tint & veil mix
    half tintAlpha = uGlassColor.a;
    half3 tintedRgb = mix(bgRgb, uGlassColor.rgb, tintAlpha);

    // Saturation & bodyShade
    half luma = dot(tintedRgb, half3(0.2126h, 0.7152h, 0.0722h));
    tintedRgb = mix(half3(luma), tintedRgb, half(clamp(uSaturation, 0.0, 2.5)));
    half lumaAfter = dot(tintedRgb, half3(0.2126h, 0.7152h, 0.0722h));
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
    tintedRgb = clamp(tintedRgb + half3(half(lightAdd - shadeSub)), 0.0h, 1.0h);

    half edgeAA = half(1.0 - smoothstep(-0.5, 0.5, sd));
    return half4(tintedRgb * edgeAA, edgeAA);
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class LiquidLensEffectHolder {
    private val shader = RuntimeShader(LIQUID_LENS_AGSL)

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
    ): RenderEffect {
        shader.setFloatUniform("uSize", widthPx.coerceAtLeast(1f), heightPx.coerceAtLeast(1f))
        shader.setFloatUniform("uCornerRadius", cornerRadiusPx)
        shader.setFloatUniform("uThickness", thicknessOverride ?: params.effectiveThickness)
        shader.setFloatUniform("uRefractiveIndex", refractiveIndexOverride ?: params.refractiveIndex)
        shader.setFloatUniform("uLightAngle", params.lightAngle)
        shader.setFloatUniform("uRimLight", params.rimLight)
        shader.setFloatUniform("uRimShade", params.rimShade)
        shader.setFloatUniform("uRimShadeEnds", rimShadeEndsOverride ?: params.rimShadeEnds)
        shader.setFloatUniform("uBodyShade", params.bodyShade)
        shader.setFloatUniform("uSaturation", params.saturation)
        shader.setFloatUniform("uEdgeAbsorption", params.edgeAbsorption)
        shader.setFloatUniform("uFrost", params.effectiveFrost)
        shader.setFloatUniform("uFrostOpacity", params.frostOpacity)
        shader.setFloatUniform("uFrostClamp", params.frostClamp)
        shader.setFloatUniform("uPinch", pinch.coerceIn(0f, 1.5f))
        shader.setFloatUniform("uChromaticAberration", chromaticAberration.coerceIn(0f, 0.5f))
        shader.setFloatUniform("uIsBarIndicator", isBarIndicator.coerceIn(0f, 1f))
        shader.setFloatUniform(
            "uGlassColor",
            params.glassColor.red,
            params.glassColor.green,
            params.glassColor.blue,
            params.glassColor.alpha
        )
        return RenderEffect.createRuntimeShaderEffect(shader, "uBackdrop")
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
        return this.graphicsLayer {
            renderEffect = fx.asComposeRenderEffect()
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
