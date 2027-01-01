// Adapted from mornyeapp/Mornye (LGPL-3.0), shaders/mornye_banner_silk.frag
package app.novavpn.ui.glass.shaders

import android.graphics.RuntimeShader
import android.os.Build
import android.util.Log
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush

internal const val BANNER_SILK_AGSL = """
uniform float uWidth;
uniform float uHeight;
uniform float uPhase;
uniform float uSeed;
uniform half4 uStart;
uniform half4 uEnd;
uniform half4 uGlow;
uniform float uDepth;

half4 main(float2 fragCoord) {
    float2 uv = float2(
        clamp(fragCoord.x / max(uWidth, 1.0), 0.0, 1.0),
        clamp(fragCoord.y / max(uHeight, 1.0), 0.0, 1.0)
    );
    float diag = uv.x * 0.72 + uv.y * 0.28;
    half3 base = mix(uStart.rgb, uEnd.rgb, half(diag));

    float angle = uSeed * 6.28318 + uPhase;
    float w1 = sin(uv.x * 4.2 + angle + cos(uv.y * 3.1 - uPhase * 0.7));
    float w2 = cos(uv.y * 5.0 - angle * 0.6 + sin(uv.x * 3.6 + uPhase));
    float silk = smoothstep(-0.6, 0.9, (w1 * 0.55 + w2 * 0.45) * 0.5 + 0.5);

    float depthWave = sin((uv.x * 2.4 - uv.y * 1.9) + uPhase * 0.5 + uSeed);
    float sheen = clamp(silk * (0.45 + uDepth * 0.55) + depthWave * 0.08 * uDepth, 0.0, 1.0);
    half3 outColor = mix(base, uGlow.rgb, half(sheen * 0.58 * float(uGlow.a)));
    return half4(outColor, half(1.0));
}
"""

/**
 * Compact silk gradient backdrop used strictly inside the Appearance live preview card
 * and small onboarding hero stage (API 33+ AGSL BannerSilk; linear gradient below API 33 or on fallback).
 */
@Composable
fun BannerSilkBackground(
    startColor: Color,
    endColor: Color,
    glowColor: Color,
    modifier: Modifier = Modifier,
    phase: Float = 0.4f,
    seed: Float = 1.37f,
    depth: Float = 0.72f
) {
    val shaderAndBrush = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        remember {
            runCatching {
                val s = RuntimeShader(BANNER_SILK_AGSL)
                s to ShaderBrush(s)
            }.onFailure { err ->
                Log.w("NovaBannerSilk", "AGSL shader compilation failed; falling back", err)
            }.getOrNull()
        }
    } else {
        null
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shaderAndBrush != null) {
        val (shader, brush) = shaderAndBrush
        Canvas(modifier = modifier) {
            val ok = runCatching {
                shader.setFloatUniform("uWidth", size.width.coerceAtLeast(1f))
                shader.setFloatUniform("uHeight", size.height.coerceAtLeast(1f))
                shader.setFloatUniform("uPhase", phase)
                shader.setFloatUniform("uSeed", seed)
                shader.setFloatUniform("uStart", startColor.red, startColor.green, startColor.blue, startColor.alpha)
                shader.setFloatUniform("uEnd", endColor.red, endColor.green, endColor.blue, endColor.alpha)
                shader.setFloatUniform("uGlow", glowColor.red, glowColor.green, glowColor.blue, glowColor.alpha)
                shader.setFloatUniform("uDepth", depth)
            }.isSuccess
            if (ok) {
                drawRect(brush = brush)
            } else {
                drawRect(
                    brush = Brush.linearGradient(
                        0f to startColor,
                        0.5f to glowColor.copy(alpha = 0.38f),
                        1f to endColor
                    )
                )
            }
        }
    } else {
        Box(
            modifier = modifier.background(
                Brush.linearGradient(
                    0f to startColor,
                    0.5f to glowColor.copy(alpha = 0.38f),
                    1f to endColor
                )
            )
        )
    }
}
