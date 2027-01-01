// Adapted from mornyeapp/Mornye (LGPL-3.0), shaders/mornye_motion_glass.frag
package app.novavpn.ui.glass.shaders

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.IntSize

internal const val MOTION_GLASS_AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float uRadius;
uniform half4 uTint;
uniform float uSaturation;
uniform float uBodyShade;

half4 main(float2 fragCoord) {
    float d = max(uRadius, 0.0);
    float2 across = float2(0.92388, 0.38268) * d;
    float2 down   = float2(-0.38268, 0.92388) * d;
    float2 diagA  = (across + down) * 0.70710678;
    float2 diagB  = (across - down) * 0.70710678;

    float2 safeMax = max(uSize - float2(1.0), float2(1.0));
    half4 blur = uBackdrop.eval(clamp(fragCoord, float2(0.0), safeMax)) * half(0.20);
    blur += (
        uBackdrop.eval(clamp(fragCoord + across, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord - across, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord + down, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord - down, float2(0.0), safeMax))
    ) * half(0.12);
    blur += (
        uBackdrop.eval(clamp(fragCoord + diagA, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord - diagA, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord + diagB, float2(0.0), safeMax)) +
        uBackdrop.eval(clamp(fragCoord - diagB, float2(0.0), safeMax))
    ) * half(0.08);

    half one = half(1.0);
    half eps = half(0.0001);
    half outAlpha = uTint.a + blur.a * (one - uTint.a);
    half3 unpremulBlur = blur.rgb / max(blur.a, eps);
    half3 body = (uTint.rgb * uTint.a + unpremulBlur * blur.a * (one - uTint.a)) / max(outAlpha, eps);

    half3 lumaWeights = half3(0.2126, 0.7152, 0.0722);
    half luma = dot(body, lumaWeights);
    body = mix(half3(luma), body, half(uSaturation));
    half lumaShade = dot(body, lumaWeights);
    body *= half(1.0 - clamp(uBodyShade, 0.0, 0.95) * float(lumaShade * lumaShade));

    return half4(clamp(body, half3(0.0), half3(1.0)) * outAlpha, outAlpha);
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class MotionGlassEffectHolder {
    private val shader: RuntimeShader? = runCatching {
        RuntimeShader(MOTION_GLASS_AGSL)
    }.onFailure { err ->
        Log.w("NovaMotionGlass", "AGSL shader compilation failed; falling back", err)
    }.getOrNull()

    fun buildRenderEffect(
        widthPx: Float,
        heightPx: Float,
        sigma: Float,
        density: Float,
        tint: Color,
        saturation: Float,
        bodyShade: Float
    ): RenderEffect? {
        val activeShader = shader ?: return null
        return runCatching {
            val radius = (sigma * density * 1.5f).coerceIn(0f, 32f)
            activeShader.setFloatUniform("uSize", widthPx.coerceAtLeast(1f), heightPx.coerceAtLeast(1f))
            activeShader.setFloatUniform("uRadius", radius)
            activeShader.setFloatUniform("uTint", tint.red, tint.green, tint.blue, tint.alpha)
            activeShader.setFloatUniform("uSaturation", saturation.coerceIn(0f, 3f))
            activeShader.setFloatUniform("uBodyShade", bodyShade.coerceIn(0f, 0.95f))
            RenderEffect.createRuntimeShaderEffect(activeShader, "uBackdrop")
        }.onFailure { err ->
            Log.w("NovaMotionGlass", "AGSL renderEffect failed; falling back", err)
        }.getOrNull()
    }
}

fun Modifier.motionGlassEffect(
    sigma: Float,
    density: Float,
    tint: Color,
    saturation: Float,
    bodyShade: Float,
    sizeState: IntSize,
    holder: MotionGlassEffectHolder?
): Modifier {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && holder != null) {
        val w = sizeState.width.toFloat().coerceAtLeast(1f)
        val h = sizeState.height.toFloat().coerceAtLeast(1f)
        val fx = holder.buildRenderEffect(w, h, sigma, density, tint, saturation, bodyShade)
        if (fx != null) {
            return this.graphicsLayer {
                renderEffect = fx.asComposeRenderEffect()
            }
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sigma > 0.1f) {
        return this.graphicsLayer {
            renderEffect = RenderEffect.createBlurEffect(sigma, sigma, Shader.TileMode.CLAMP)
                .asComposeRenderEffect()
        }
    }
    return this
}
