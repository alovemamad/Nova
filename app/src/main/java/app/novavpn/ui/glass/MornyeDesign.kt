// Design tokens, continuous squircle geometry, two-pass glass rim, and tactile spring presets
// inspired by mornyeapp/Mornye (LGPL-3.0), adapted to Jetpack Compose for Nova.
package app.novavpn.ui.glass

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min

/**
 * Brand and grouped-surface palette bridged to Round 22 [app.novavpn.ui.design.NovaPalette].
 */
object MornyePalette {
    val DeepTeal = Color(0xFF1E4E4F)
    val Mist = Color(0xFFBBEBEC)
    val Ink = Color(0xFF000000)
    val Paper = Color(0xFFFFFFFF)

    // Dark grouped hierarchy (Mornye dark & AMOLED flat surfaces)
    val DarkBackground = app.novavpn.ui.design.NovaPalette.Dark.background
    val DarkSurface = app.novavpn.ui.design.NovaPalette.Amoled.background
    val DarkGrouped = app.novavpn.ui.design.NovaPalette.Dark.card
    val DarkGroupedHigh = app.novavpn.ui.design.NovaPalette.Dark.sheet
    val DarkGroupedHighest = app.novavpn.ui.design.NovaPalette.Dark.elevated
    val DarkSecondaryText = app.novavpn.ui.design.NovaPalette.Dark.textSecondary
    val DarkSeparator = app.novavpn.ui.design.NovaPalette.Dark.divider

    // Light grouped hierarchy (Mornye light flat surfaces)
    val LightSurface = app.novavpn.ui.design.NovaPalette.Light.card
    val LightGrouped = app.novavpn.ui.design.NovaPalette.Light.background
    val LightGroupedHigh = app.novavpn.ui.design.NovaPalette.Light.elevated
    val LightSecondaryText = app.novavpn.ui.design.NovaPalette.Light.textSecondary
    val LightSeparator = app.novavpn.ui.design.NovaPalette.Light.divider

    // Accent refinements aligned with Mornye tones
    val DarkRed = app.novavpn.ui.design.NovaPalette.Dark.red
    val LightRed = app.novavpn.ui.design.NovaPalette.Light.red
    val LightBlue = app.novavpn.ui.design.NovaPalette.Light.blue
    val LightGreen = app.novavpn.ui.design.NovaPalette.Light.green
}

/**
 * Spacing, radii, opacity, and typography constants bridged to [app.novavpn.ui.design.NovaTokens].
 */
object MornyeTokens {
    val radiusBadge: Dp = app.novavpn.ui.design.NovaTokens.radiusBadge
    val radiusThumb: Dp = app.novavpn.ui.design.NovaTokens.radiusThumb
    val radiusCover: Dp = app.novavpn.ui.design.NovaTokens.radiusCover
    val radiusControl: Dp = app.novavpn.ui.design.NovaTokens.radiusControl
    val radiusCard: Dp = app.novavpn.ui.design.NovaTokens.radiusCard
    val radiusGroup: Dp = app.novavpn.ui.design.NovaTokens.radiusGroup
    val radiusSheet: Dp = app.novavpn.ui.design.NovaTokens.radiusSheet
    val radiusTabBar: Dp = app.novavpn.ui.design.NovaTokens.radiusSheet

    val rowPaddingH: Dp = app.novavpn.ui.design.NovaTokens.rowPaddingH
    val rowPaddingV: Dp = app.novavpn.ui.design.NovaTokens.rowPaddingV
    val rowPaddingVCompact: Dp = app.novavpn.ui.design.NovaTokens.rowPaddingVCompact
    val rowIconSize: Dp = app.novavpn.ui.design.NovaTokens.badgeInlineSize
    val rowIconGap: Dp = app.novavpn.ui.design.NovaTokens.rowIconGap
    val rowIconDividerIndent: Dp = app.novavpn.ui.design.NovaTokens.rowIconDividerIndent
    val rowChevronSize: Dp = app.novavpn.ui.design.NovaTokens.rowChevronSize

    val headerExpandedTitleSize = app.novavpn.ui.design.NovaTokens.headerExpandedTitleSize
    val headerCollapsedTitleSize = app.novavpn.ui.design.NovaTokens.headerCollapsedTitleSize

    // Floating tab bar & sheet glass veil multipliers
    const val darkBackdropDimAlpha = 0.35f
    const val darkGlassOpacityScale = 0.82f
    const val lightGlassVeilScale = 0.88f
    const val chromeGlassOpacity = 0.60f
    const val navigationGlassOpacity = 0.38f
    const val overlayGlassOpacity = 0.78f
}

/**
 * Tactile spring specs matching MornyeMotion (critically damped / subtle elastic rebound).
 */
object MornyeMotion {
    const val effectsFastMs = 150
    const val effectsMs = 250

    fun <T> fast(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 620f
    )

    fun <T> standard(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 380f
    )

    fun <T> slow(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 180f
    )

    fun <T> snappy(): SpringSpec<T> = spring(
        dampingRatio = 0.85f,
        stiffness = 460f
    )

    /** Tactile glass swell + gentle elastic rebound (~25% bounce feel). */
    fun <T> glassPress(): SpringSpec<T> = spring(
        dampingRatio = 0.68f,
        stiffness = 420f
    )

    /** Smooth glass morph for folding bars, capsule switches, and expanding panels. */
    fun <T> glassMorph(): SpringSpec<T> = spring(
        dampingRatio = 0.76f,
        stiffness = 300f
    )
}

/**
 * Continuous-corner squircle silhouette matching Apple/Mornye superellipse geometry.
 * Smooths corner curvature with extended cubic Bezier control points (factor ~1.28)
 * so fill, clip, rim, and ambient shadow all share one crisp contour.
 */
@Immutable
class MornyeSquircleShape(
    cornerRadius: Dp,
    private val smoothing: Float = 0.6f
) : androidx.compose.foundation.shape.CornerBasedShape(
    topStart = androidx.compose.foundation.shape.CornerSize(cornerRadius),
    topEnd = androidx.compose.foundation.shape.CornerSize(cornerRadius),
    bottomEnd = androidx.compose.foundation.shape.CornerSize(cornerRadius),
    bottomStart = androidx.compose.foundation.shape.CornerSize(cornerRadius)
) {
    private val baseCornerRadius: Dp = cornerRadius

    override fun createOutline(
        size: Size,
        topStart: Float,
        topEnd: Float,
        bottomEnd: Float,
        bottomStart: Float,
        layoutDirection: LayoutDirection
    ): Outline {
        val w = size.width
        val h = size.height
        val maxR = min(w, h) * 0.5f
        val r = maxOf(topStart, topEnd, bottomEnd, bottomStart).coerceIn(0f, maxR)

        if (r <= 0.5f) {
            val rectPath = Path().apply {
                addRect(androidx.compose.ui.geometry.Rect(0f, 0f, w, h))
            }
            return Outline.Generic(rectPath)
        }

        // Extended shoulder distance yields the signature continuous-curvature transition.
        val s = smoothing.coerceIn(0f, 1f)
        val p = (r * (1f + 0.28f * s)).coerceAtMost(maxR)
        val handle = r * (0.44f - 0.14f * s)

        val path = Path().apply {
            moveTo(p, 0f)
            lineTo(w - p, 0f)
            // Top-right corner
            cubicTo(w - handle, 0f, w, handle, w, p)
            lineTo(w, h - p)
            // Bottom-right corner
            cubicTo(w, h - handle, w - handle, h, w - p, h)
            lineTo(p, h)
            // Bottom-left corner
            cubicTo(handle, h, 0f, h - handle, 0f, h - p)
            lineTo(0f, p)
            // Top-left corner
            cubicTo(0f, handle, handle, 0f, p, 0f)
            close()
        }
        return Outline.Generic(path)
    }

    override fun copy(
        topStart: androidx.compose.foundation.shape.CornerSize,
        topEnd: androidx.compose.foundation.shape.CornerSize,
        bottomEnd: androidx.compose.foundation.shape.CornerSize,
        bottomStart: androidx.compose.foundation.shape.CornerSize
    ): androidx.compose.foundation.shape.CornerBasedShape = MornyeSquircleShape(
        cornerRadius = baseCornerRadius,
        smoothing = smoothing
    )

    override fun equals(other: Any?): Boolean =
        other is MornyeSquircleShape &&
            baseCornerRadius == other.baseCornerRadius &&
            smoothing == other.smoothing

    override fun hashCode(): Int = 31 * baseCornerRadius.hashCode() + smoothing.hashCode()
}

fun mornyeSquircle(
    radius: Dp = MornyeTokens.radiusCard,
    smoothing: Float = 0.6f
): androidx.compose.foundation.shape.CornerBasedShape =
    MornyeSquircleShape(cornerRadius = radius, smoothing = smoothing)

/**
 * Two-pass glass rim ported from Mornye's `_MornyeGlassRim`:
 * 1) Subtle outer contact stroke (0.5dp dark edge separating glass from any backdrop)
 * 2) Inner illuminated vertical gradient stroke catching top & bottom light.
 */
fun Modifier.mornyeGlassRim(
    shape: Shape,
    isDark: Boolean,
    strokeWidth: Dp = 0.85.dp
): Modifier = drawWithCache {
    val outline = shape.createOutline(size, layoutDirection, this)
    val contactWidth = 0.5.dp.toPx()
    val rimWidth = strokeWidth.toPx().coerceAtLeast(contactWidth)
    val contactColor = Color.Black.copy(alpha = if (isDark) 0.42f else 0.10f)

    val rimBrush = Brush.verticalGradient(
        0.00f to Color.White.copy(alpha = if (isDark) 0.34f else 0.88f),
        0.20f to Color.White.copy(alpha = if (isDark) 0.10f else 0.32f),
        0.50f to Color.Transparent,
        0.84f to Color.White.copy(alpha = if (isDark) 0.08f else 0.24f),
        1.00f to Color.White.copy(alpha = if (isDark) 0.20f else 0.48f)
    )

    onDrawWithContent {
        drawContent()
        drawOutline(
            outline = outline,
            color = contactColor,
            style = Stroke(width = contactWidth)
        )
        drawOutline(
            outline = outline,
            brush = rimBrush,
            style = Stroke(width = rimWidth)
        )
    }
}

/**
 * Paint-only liquid press response inspired by `MornyeGlassPress`:
 * swells proportionally to the control's shorter edge (capped between 2dp and 5dp feel)
 * and rebounds with the crisp `MornyeMotion.glassPress` spring without shifting layout bounds.
 */
@Composable
fun Modifier.mornyeGlassPress(
    source: InteractionSource,
    enabled: Boolean = true,
    swellScale: Float = 1.045f
): Modifier {
    if (!enabled) return this
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) swellScale else 1f,
        animationSpec = MornyeMotion.glassPress(),
        label = "mornye_glass_press"
    )
    return graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}
