package app.novavpn.ui.glass

import android.os.Build
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.statusBars
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.GlassWallpaper
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur

@Immutable
class GlassChromeBackdrops(
    val wall: LayerBackdrop,
    val content: LayerBackdrop,
    val combined: CombinedBackdrop
)

val LocalGlassChrome = staticCompositionLocalOf<GlassChromeBackdrops?> { null }
val LocalGlassTiltState = staticCompositionLocalOf<State<Offset>?> { null }
val LocalGlassTiltOffset = compositionLocalOf { Offset.Zero }
val LocalGlassTiltAngle = compositionLocalOf { 45f }

@Composable
fun rememberGlassChromeBackdrops(): GlassChromeBackdrops {
    val wall = rememberLayerBackdrop()
    val content = rememberLayerBackdrop()
    val combined = rememberCombinedBackdrop(wall, content)
    return remember(wall, content, combined) {
        GlassChromeBackdrops(wall = wall, content = content, combined = combined)
    }
}

@Composable
fun GlassWallpaperLayer(
    backdrop: LayerBackdrop? = LocalGlassChrome.current?.wall,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val stops = remember(look.prefs.wallpaper, look.isDark, look.dynamicColor, colorScheme) {
        wallpaperStops(look.prefs.wallpaper, look.isDark, look.dynamicColor, colorScheme)
    }
    val batterySaver = GlassPerfGate.isBatterySaverActive()
    val glowPair = remember(
        look.prefs.wallpaper,
        look.isDark,
        look.dynamicColor,
        look.accent,
        look.secondaryAccent,
        batterySaver
    ) {
        wallpaperGlowPair(
            wallpaper = look.prefs.wallpaper,
            isDark = look.isDark,
            dynamicColor = look.dynamicColor,
            accent = look.accent,
            secondaryAccent = look.secondaryAccent,
            batterySaver = batterySaver
        )
    }
    val tiltState = LocalGlassTiltState.current
    val fallbackTilt = LocalGlassTiltOffset.current
    val photoId = look.prefs.wallpaperImage

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val targetW = constraints.maxWidth
        val targetH = constraints.maxHeight
        var loadedPhoto by remember(photoId, targetW, targetH) {
            mutableStateOf<Pair<String, ImageBitmap>?>(
                peekCachedWallpaper(photoId, targetW, targetH)?.let { photoId to it }
            )
        }

        LaunchedEffect(photoId, targetW, targetH) {
            if (photoId.isBlank()) {
                loadedPhoto = null
                return@LaunchedEffect
            }
            val bitmap = loadWallpaper(
                context = context,
                id = photoId,
                targetWidthPx = targetW,
                targetHeightPx = targetH
            )
            loadedPhoto = if (bitmap != null) photoId to bitmap else null
        }

        val activePhoto = if (photoId.isNotBlank()) loadedPhoto else null

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                .background(Brush.verticalGradient(colors = stops))
        ) {
            Crossfade(
                targetState = activePhoto,
                animationSpec = tween(durationMillis = 350),
                label = "wallpaper_layer_crossfade"
            ) { photoState ->
                if (photoState == null) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Brush.verticalGradient(colors = stops))
                    ) {
                        val skipGlow = look.prefs.wallpaper == GlassWallpaper.PLAIN ||
                            (look.prefs.wallpaper == GlassWallpaper.BLACK && batterySaver) ||
                            (glowPair.first == Color.Transparent && glowPair.second == Color.Transparent)
                        if (!skipGlow) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val tilt = tiltState?.value ?: fallbackTilt
                                val tiltX = tilt.x * 0.04f
                                val tiltY = tilt.y * 0.03f

                                // Primary upper atmospheric silk lobe
                                ellipseGlow(
                                    cx = 0.80f + tiltX,
                                    cy = 0.14f + tiltY,
                                    rx = 0.96f,
                                    ry = 0.44f,
                                    color = glowPair.first
                                )
                                // Secondary mid-lower counter-lobe
                                ellipseGlow(
                                    cx = 0.14f - tiltX,
                                    cy = 0.54f - tiltY,
                                    rx = 0.92f,
                                    ry = 0.44f,
                                    color = glowPair.second
                                )
                                // Tertiary bottom luminous sheen lobe for floating tab bar refraction
                                ellipseGlow(
                                    cx = 0.62f + tiltX * 0.6f,
                                    cy = 0.92f + tiltY * 0.5f,
                                    rx = 0.86f,
                                    ry = 0.34f,
                                    color = glowPair.first.copy(alpha = glowPair.first.alpha * 0.65f)
                                )

                                // Flowing Mornye silk aurora ribbon #1 (sweeping diagonal upper crest)
                                val w = size.width
                                val h = size.height
                                val ribbon1 = Path().apply {
                                    moveTo(-w * 0.1f, h * 0.24f)
                                    cubicTo(
                                        w * 0.25f, h * (0.04f + tiltY * 0.8f),
                                        w * 0.68f, h * (0.40f - tiltY * 0.6f),
                                        w * 1.12f, h * 0.16f
                                    )
                                    lineTo(w * 1.12f, h * 0.34f)
                                    cubicTo(
                                        w * 0.68f, h * (0.56f - tiltY * 0.6f),
                                        w * 0.22f, h * (0.20f + tiltY * 0.8f),
                                        -w * 0.1f, h * 0.40f
                                    )
                                    close()
                                }
                                drawPath(
                                    path = ribbon1,
                                    brush = Brush.linearGradient(
                                        colors = listOf(
                                            glowPair.second.copy(alpha = glowPair.second.alpha * 0.58f),
                                            glowPair.first.copy(alpha = glowPair.first.alpha * 0.72f),
                                            Color.White.copy(alpha = if (look.isDark) 0.10f else 0.28f)
                                        ),
                                        start = Offset(0f, h * 0.10f),
                                        end = Offset(w, h * 0.44f)
                                    )
                                )

                                // Flowing Mornye silk aurora ribbon #2 (lower graceful counter-arc)
                                val ribbon2 = Path().apply {
                                    moveTo(-w * 0.1f, h * 0.66f)
                                    cubicTo(
                                        w * 0.32f, h * (0.46f - tiltY * 0.5f),
                                        w * 0.70f, h * (0.82f + tiltY * 0.5f),
                                        w * 1.12f, h * 0.60f
                                    )
                                    lineTo(w * 1.12f, h * 0.82f)
                                    cubicTo(
                                        w * 0.72f, h * (0.98f + tiltY * 0.4f),
                                        w * 0.28f, h * (0.64f - tiltY * 0.5f),
                                        -w * 0.1f, h * 0.84f
                                    )
                                    close()
                                }
                                drawPath(
                                    path = ribbon2,
                                    brush = Brush.linearGradient(
                                        colors = listOf(
                                            glowPair.first.copy(alpha = glowPair.first.alpha * 0.42f),
                                            glowPair.second.copy(alpha = glowPair.second.alpha * 0.64f),
                                            Color.Transparent
                                        ),
                                        start = Offset(0f, h * 0.58f),
                                        end = Offset(w, h * 0.90f)
                                    )
                                )

                                // Delicate diagonal luminous sheen ray across upper screen
                                drawRect(
                                    brush = Brush.linearGradient(
                                        0.0f to Color.Transparent,
                                        0.38f to Color.White.copy(alpha = if (look.isDark) 0.045f else 0.18f),
                                        0.52f to Color.White.copy(alpha = if (look.isDark) 0.02f else 0.08f),
                                        1.0f to Color.Transparent,
                                        start = Offset(0f, 0f),
                                        end = Offset(w * 0.9f, h * 0.55f)
                                    )
                                )

                                // Gentle Mornye depth vignette to preserve crisp card & label contrast
                                val vignetteColor = if (look.isDark) Color.Black else Color.White
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        0.00f to vignetteColor.copy(alpha = if (look.isDark) 0.16f else 0.06f),
                                        0.28f to Color.Transparent,
                                        0.76f to Color.Transparent,
                                        1.00f to vignetteColor.copy(alpha = if (look.isDark) 0.24f else 0.10f)
                                    )
                                )
                            }
                        }
                    }
                } else {
                    val scrim = look.wallpaperTheme?.scrim ?: WallpaperScrim(
                        color = if (look.isDark) Color.Black else Color.White,
                        alpha = if (look.reduced) 0.55f else 0.40f,
                        edgeAlpha = 0.14f,
                        needsExtraBlur = false
                    )
                    val parallaxModifier = if (look.prefs.motionHighlights && !look.reduced) {
                        Modifier.graphicsLayer {
                            val tilt = tiltState?.value ?: fallbackTilt
                            scaleX = 1.06f
                            scaleY = 1.06f
                            translationX = tilt.x.coerceIn(-1f, 1f) * size.width * 0.025f
                            translationY = tilt.y.coerceIn(-1f, 1f) * size.height * 0.025f
                        }
                    } else {
                        Modifier
                    }
                    val blurModifier = if (scrim.needsExtraBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Modifier.blur(8.dp)
                    } else {
                        Modifier
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        Image(
                            bitmap = photoState.second,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .then(parallaxModifier)
                                .then(blurModifier)
                        )
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRect(color = scrim.color.copy(alpha = scrim.alpha))
                            if (scrim.edgeAlpha > 0f) {
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        0f to scrim.color.copy(alpha = scrim.edgeAlpha),
                                        0.24f to Color.Transparent
                                    )
                                )
                                drawRect(
                                    brush = Brush.verticalGradient(
                                        0.72f to Color.Transparent,
                                        1f to scrim.color.copy(alpha = scrim.edgeAlpha)
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.ellipseGlow(cx: Float, cy: Float, rx: Float, ry: Float, color: Color) {
    if (color.alpha <= 0f) return
    val radiusX = size.width * rx
    val radiusY = size.height * ry
    if (radiusX <= 0f || radiusY <= 0f) return
    val center = Offset(size.width * cx, size.height * cy)
    scale(scaleX = radiusX / radiusY, scaleY = 1f, pivot = center) {
        drawCircle(
            brush = Brush.radialGradient(
                0f to color,
                0.55f to color.copy(alpha = color.alpha * 0.28f),
                0.85f to Color.Transparent,
                center = center,
                radius = radiusY
            ),
            radius = radiusY,
            center = center
        )
    }
}

@Composable
fun GlassTopEdge(
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.combined,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val height = if (top > 0.dp) top + 14.dp else 28.dp
    val base = if (look.wallpaperTheme?.isActive == true) {
        look.wallpaperTheme.scrim.color
    } else {
        wallpaperStops(
            look.prefs.wallpaper,
            look.isDark,
            look.dynamicColor,
            MaterialTheme.colorScheme
        ).first()
    }

    if (backdrop == null || look.reduced || !isGlassRenderEffectSupported()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(height)
                .drawBehind {
                    drawRect(
                        Brush.verticalGradient(
                            0f to base.copy(alpha = 0.88f),
                            0.55f to base.copy(alpha = 0.56f),
                            1f to Color.Transparent
                        )
                    )
                }
        )
        return
    }

    val fade = remember {
        Brush.verticalGradient(0f to Color.Black, 0.55f to Color.Black, 1f to Color.Transparent)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RectangleShape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RectangleShape },
                effects = { blur(16.dp.toPx()) },
                highlight = null,
                shadow = null,
                onDrawSurface = { drawRect(base.copy(alpha = 0.34f)) },
                onDrawFront = { drawRect(fade, blendMode = BlendMode.DstIn) }
            )
    )
}

/**
 * Progressive bottom scroll-edge blur (up to 16dp) placed beneath the floating tab bar
 * on long scrolling screens (Profiles, Settings, Diagnostics).
 */
@Composable
fun GlassBottomEdge(
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.combined,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val height = (bottom + 76.dp).coerceAtLeast(88.dp)
    val base = if (look.wallpaperTheme?.isActive == true) {
        look.wallpaperTheme.scrim.color
    } else {
        wallpaperStops(
            look.prefs.wallpaper,
            look.isDark,
            look.dynamicColor,
            MaterialTheme.colorScheme
        ).last()
    }

    if (backdrop == null || look.reduced || LocalIsTv.current || !isGlassRenderEffectSupported()) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(height)
                .drawBehind {
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.55f to base.copy(alpha = 0.42f),
                            1f to base.copy(alpha = 0.78f)
                        )
                    )
                }
        )
        return
    }

    val fade = remember {
        Brush.verticalGradient(0f to Color.Transparent, 0.45f to Color.Black, 1f to Color.Black)
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(RectangleShape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { RectangleShape },
                effects = { blur(16.dp.toPx()) },
                highlight = null,
                shadow = null,
                onDrawSurface = { drawRect(base.copy(alpha = 0.28f)) },
                onDrawFront = { drawRect(fade, blendMode = BlendMode.DstIn) }
            )
    )
}
