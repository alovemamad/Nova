// Adapted from mornyeapp/Mornye (LGPL-3.0), shaders/mornye_selection_mask.frag
package app.novavpn.ui.glass.shaders

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope

private const val SELECTION_MASK_AGSL = """
uniform float4 uRect; // left, top, right, bottom
uniform float uRadius;
uniform float uScale;
uniform half4 uColor;

float sdRoundedBox(float2 p, float2 halfSize, float r) {
    float2 q = abs(p) - halfSize + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

half4 main(float2 fragCoord) {
    float2 center = 0.5 * (uRect.xy + uRect.zw);
    float2 halfSize = 0.5 * max(uRect.zw - uRect.xy, float2(1.0)) * max(uScale, 0.01);
    float r = clamp(uRadius * max(uScale, 0.01), 0.0, min(halfSize.x, halfSize.y));
    float d = sdRoundedBox(fragCoord - center, halfSize, r);
    float coverage = 1.0 - smoothstep(-0.5, 0.5, d);
    return half4(uColor.rgb * (uColor.a * half(coverage)), uColor.a * half(coverage));
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class SelectionMaskShaderHolder {
    private val shader = RuntimeShader(SELECTION_MASK_AGSL)
    private val brush = ShaderBrush(shader)

    fun brushFor(rect: Rect, radiusPx: Float, scale: Float, color: Color): ShaderBrush {
        shader.setFloatUniform("uRect", rect.left, rect.top, rect.right, rect.bottom)
        shader.setFloatUniform("uRadius", radiusPx)
        shader.setFloatUniform("uScale", scale)
        shader.setFloatUniform("uColor", color.red, color.green, color.blue, color.alpha)
        return brush
    }
}

fun DrawScope.drawSelectionMaskPill(
    rect: Rect,
    radiusPx: Float,
    scale: Float,
    color: Color,
    holder: SelectionMaskShaderHolder?
) {
    if (rect.width <= 0f || rect.height <= 0f || color.alpha <= 0.001f) return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && holder != null) {
        drawRect(
            brush = holder.brushFor(rect, radiusPx, scale, color),
            topLeft = Offset.Zero,
            size = size
        )
    } else {
        val scaledW = rect.width * scale
        val scaledH = rect.height * scale
        val dx = (rect.width - scaledW) * 0.5f
        val dy = (rect.height - scaledH) * 0.5f
        drawRoundRect(
            color = color,
            topLeft = Offset(rect.left + dx, rect.top + dy),
            size = Size(scaledW.coerceAtLeast(1f), scaledH.coerceAtLeast(1f)),
            cornerRadius = CornerRadius(radiusPx * scale, radiusPx * scale)
        )
    }
}
