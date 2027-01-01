// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/top_bar_frost.dart
package app.novavpn.ui.glass

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.NovaMotion
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur

/**
 * Computes P6 top bar frost progress:
 * `clamp((shrinkOffset - (max - min - lead)) / 32, 0, 1)`
 */
fun computeTopBarFrostProgress(
    shrinkOffsetPx: Float,
    maxExtentPx: Float,
    minExtentPx: Float,
    leadPx: Float
): Float = ((shrinkOffsetPx - (maxExtentPx - minExtentPx - leadPx)) / 32f).coerceIn(0f, 1f)

@Composable
fun rememberTopBarFrostProgress(
    listState: LazyListState,
    maxExtent: Dp = 120.dp,
    minExtent: Dp = 56.dp,
    lead: Dp = 56.dp
): Float {
    val density = LocalDensity.current
    val maxPx = with(density) { maxExtent.toPx() }
    val minPx = with(density) { minExtent.toPx() }
    val leadPx = with(density) { lead.toPx() }
    val progress by remember(listState, maxPx, minPx, leadPx) {
        derivedStateOf {
            val offsetPx = if (listState.firstVisibleItemIndex > 0) {
                maxPx
            } else {
                listState.firstVisibleItemScrollOffset.toFloat()
            }
            computeTopBarFrostProgress(
                shrinkOffsetPx = offsetPx,
                maxExtentPx = maxPx,
                minExtentPx = minPx,
                leadPx = leadPx
            )
        }
    }
    return progress
}

/**
 * P6 TopBarFrost scrim/backdrop behind a pinned or sticky top header (`top_bar_frost.dart` port):
 * - At rest (`progress <= 0f`): executes ZERO filters / ZERO draw cost.
 * - Blur-capable (API 31+): `sigma = 10 * t`, `fill = surface * 0.30 * t`, plus `24.dp` bottom feather (`DstIn` gradient).
 * - Non-blur fallback (< 31 or reduced transparency): multi-stop `easeInOut` gradient `[0, .25, .5, .75, 1]` fading to `fadeBelow`.
 */
@Composable
fun TopBarFrostOverlay(
    progress: Float,
    surfaceColor: Color,
    modifier: Modifier = Modifier,
    backdrop: GlassBackdrop? = null,
    featherHeight: Dp = 24.dp,
    fadeBelowColor: Color = Color.Transparent,
    content: @Composable ColumnScope.() -> Unit
) {
    val t = progress.coerceIn(0f, 1f)
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val canBlur = !isTv &&
        !look.reduced &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        (look.effectiveClarity > 0f || look.prefs.alwaysBlur)

    Box(modifier = modifier.fillMaxWidth()) {
        if (t > 0.001f) {
            if (canBlur) {
                val sigmaPx = 10f * t
                val backdropMod = if (backdrop != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Modifier.drawBackdrop(
                        backdrop = backdrop,
                        shape = { RectangleShape },
                        effects = {
                            blur(sigmaPx.dp.toPx())
                        },
                        onDrawSurface = {
                            drawRect(surfaceColor.copy(alpha = (0.30f * t).coerceIn(0f, 1f)))
                        }
                    )
                } else {
                    Modifier.graphicsLayer {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && sigmaPx > 0.1f) {
                            renderEffect = AndroidRenderEffect.createBlurEffect(
                                sigmaPx,
                                sigmaPx,
                                Shader.TileMode.CLAMP
                            ).asComposeRenderEffect()
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clipToBounds()
                        .graphicsLayer {
                            compositingStrategy = CompositingStrategy.Offscreen
                        }
                        .drawWithContent {
                            drawContent()
                            val fPx = featherHeight.toPx().coerceIn(1f, size.height)
                            val featherStart = ((size.height - fPx) / size.height).coerceIn(0f, 1f)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0f to Color.White,
                                    featherStart to Color.White,
                                    1f to Color.Transparent
                                ),
                                blendMode = BlendMode.DstIn
                            )
                        }
                ) {
                    Canvas(modifier = Modifier.matchParentSize().then(backdropMod)) {
                        if (backdrop == null) {
                            drawRect(surfaceColor.copy(alpha = (0.30f * t).coerceIn(0f, 1f)))
                        }
                    }
                }
            } else {
                // Non-blur fallback: [0, .25, .5, .75, 1] stops eased with easeInOut down to fadeBelow
                val stops = floatArrayOf(0f, 0.25f, 0.50f, 0.75f, 1.0f)
                val colorStops = stops.map { s ->
                    val eased = NovaMotion.easeInOutCubic.transform(1f - s)
                    val alpha = (0.94f * t * eased).coerceIn(0f, 1f)
                    val target = surfaceColor.copy(alpha = alpha)
                    s to if (s >= 0.99f) fadeBelowColor else target
                }.toTypedArray()
                Canvas(modifier = Modifier.matchParentSize()) {
                    drawRect(brush = Brush.verticalGradient(*colorStops))
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            content = content
        )
    }
}
