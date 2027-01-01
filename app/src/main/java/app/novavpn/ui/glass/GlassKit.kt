package app.novavpn.ui.glass

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Indication
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.util.lerp as lerpFloat
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.util.fastCoerceAtMost
import androidx.compose.ui.util.fastCoerceIn
import app.novavpn.ui.design.NovaDivider
import app.novavpn.ui.design.NovaGroup
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaRow
import app.novavpn.ui.design.NovaSectionHeader
import app.novavpn.ui.design.NovaSwitchRow
import app.novavpn.ui.design.NovaTokens
import com.example.R
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberBackdrop
import com.kyant.backdrop.backdrops.rememberCombinedBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Top inner specular bevel highlight clipped cleanly to [shape] using ZedSecure's
 * shifted-difference slice technique so the upper glass lip catches crisp rim light.
 */
fun Modifier.glassHighlight(shape: Shape, color: Color, thickness: Dp = 1.dp): Modifier =
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val strokePx = thickness.toPx().coerceAtLeast(1f)
        val basePath = Path().apply { addOutline(outline) }
        val innerPath = Path().apply {
            addOutline(outline)
            translate(Offset(0f, strokePx * 1.15f))
        }
        val topSlice = Path().apply {
            op(basePath, innerPath, PathOperation.Difference)
        }
        val specularBrush = Brush.horizontalGradient(
            0f to color.copy(alpha = color.alpha * 0.55f),
            0.35f to color,
            0.65f to color,
            1f to color.copy(alpha = color.alpha * 0.55f)
        )
        onDrawWithContent {
            drawContent()
            drawPath(path = topSlice, brush = specularBrush)
        }
    }

fun glassRimBrush(look: GlassLook): Brush = Brush.linearGradient(
    0f to look.rimHi,
    0.28f to look.rimMid,
    0.48f to Color.Transparent,
    0.64f to Color.Transparent,
    1f to look.rimLo
)

fun Modifier.glassRim(shape: Shape, look: GlassLook, width: Dp = 1.dp): Modifier =
    border(width, glassRimBrush(look), shape)

private class GlassPressIndication(private val color: Color) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): DelegatableNode =
        GlassPressNode(interactionSource, color)

    override fun equals(other: Any?): Boolean = other is GlassPressIndication && other.color == color
    override fun hashCode(): Int = color.hashCode()
}

private class GlassPressNode(
    private val source: InteractionSource,
    private val color: Color
) : Modifier.Node(), DrawModifierNode {
    private var pressed = false

    override fun onAttach() {
        coroutineScope.launch {
            var count = 0
            source.interactions.collect { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> count++
                    is PressInteraction.Release, is PressInteraction.Cancel -> count = (count - 1).coerceAtLeast(0)
                }
                val now = count > 0
                if (now != pressed) {
                    pressed = now
                    invalidateDraw()
                }
            }
        }
    }

    override fun ContentDrawScope.draw() {
        if (pressed) drawRect(color)
        drawContent()
    }
}

@Composable
fun glassRowIndication(): Indication {
    val look = LocalGlassLook.current
    return remember(look.fill2) { GlassPressIndication(look.fill2) }
}

@Composable
fun Modifier.glassPress(source: InteractionSource, scale: Float = 1.05f): Modifier {
    val pressed by source.collectIsPressedAsState()
    val s by animateFloatAsState(
        targetValue = if (pressed) scale else 1f,
        animationSpec = MornyeMotion.glassPress(),
        label = "glass_press"
    )
    return graphicsLayer {
        scaleX = s
        scaleY = s
    }
}

@Composable
fun Modifier.liquidGlass(
    shape: Shape = mornyeSquircle(MornyeTokens.radiusCard),
    elevated: Boolean = false,
    tintOverride: Color? = null,
    backdrop: GlassBackdrop? = null
): Modifier {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val tiltState = LocalGlassTiltState.current
    val fallbackTilt = LocalGlassTiltOffset.current
    val baseSurface = tintOverride ?: if (elevated) look.pillSurface else look.cardSurface

    if (look.reduced || isTv) {
        val opaqueSurface = if (tintOverride != null && tintOverride.alpha < 1f) {
            tintOverride.compositeOver(look.solidSurface)
        } else if (tintOverride != null) {
            tintOverride
        } else {
            look.solidSurface
        }
        return this
            .clip(shape)
            .background(opaqueSurface, shape)
            .border(0.75.dp, look.separator, shape)
    }

    if (!look.translucent && tintOverride == null && !elevated) {
        return this
            .clip(shape)
            .background(look.solidSurface, shape)
            .border(0.6.dp, look.separator, shape)
    }

    val renderLiveBlur = backdrop != null &&
        (elevated || look.translucent) &&
        isGlassRenderEffectSupported()
    val hasLensSlot = rememberLensSlot(requested = renderLiveBlur)

    if (renderLiveBlur && backdrop != null) {
        val tiltEnabled = look.prefs.motionHighlights
        val lensParams = GlassLensPresets.forMaterial(look.prefs.material)
        val blurRadius = if (elevated) lensParams.blurRadius else (lensParams.blurRadius * 0.72f)
        val isTintedMat = look.prefs.material == app.novavpn.domain.model.GlassMaterial.TINTED
        val shadowRadius = (12.dp * lensParams.shadowStrength).coerceIn(6.dp, 26.dp)
        return this
            .clip(shape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(blurRadius.toPx())
                    if (hasLensSlot) {
                        val minSide = size.minDimension.coerceAtLeast(1f)
                        if (elevated) {
                            lens(
                                refractionHeight = lensParams.lensHeightPx(minSide),
                                refractionAmount = lensParams.lensAmountPx(minSide),
                                chromaticAberration = lensParams.dispersion > 0.01f
                            )
                        } else {
                            lens(
                                refractionHeight = (lensParams.lensHeightPx(minSide) * 0.62f).coerceAtLeast(4f),
                                refractionAmount = (lensParams.lensAmountPx(minSide) * 0.62f).coerceAtLeast(8f),
                                chromaticAberration = lensParams.dispersion > 0.01f
                            )
                        }
                    }
                },
                highlight = {
                    val angle = if (tiltEnabled) {
                        glassTiltAngleDegrees(tiltState?.value ?: fallbackTilt)
                    } else {
                        null
                    }
                    glassHighlightOf(angle)
                },
                shadow = if (elevated) {
                    { Shadow(radius = shadowRadius, color = look.shadow) }
                } else {
                    null
                },
                onDrawSurface = {
                    drawRect(baseSurface)
                    if (isTintedMat && tintOverride == null) {
                        drawRect(look.accent.copy(alpha = if (look.isDark) 0.12f else 0.07f))
                    }
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.White.copy(alpha = if (look.isDark) 0.14f else 0.28f),
                            0.42f to look.accent.copy(alpha = if (look.isDark) 0.04f else 0.03f),
                            1f to Color.Transparent
                        )
                    )
                }
            )
            .glassHighlight(shape, look.highlight.copy(alpha = look.highlight.alpha * 0.72f), 0.9.dp)
            .mornyeGlassRim(
                shape = shape,
                isDark = look.isDark,
                strokeWidth = if (elevated) 0.95.dp else 0.75.dp
            )
    }

    // No-backdrop or pre-API-31 path: translucent Mornye/ZedSecure glass card with specular top slice
    val specularAlpha = if (look.isDark) 0.09f else 0.16f
    val bottomAlpha = if (look.isDark) 0.03f else 0.04f
    val rimWidth = if (elevated) 0.9.dp else 0.7.dp

    return this
        .clip(shape)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val contactWidth = 0.5.dp.toPx()
            val rimPx = rimWidth.toPx().coerceAtLeast(contactWidth)
            val contactColor = Color.Black.copy(alpha = if (look.isDark) 0.36f else 0.08f)
            val rimBrush = glassRimBrush(look)

            onDrawBehind {
                val tilt = if (look.prefs.motionHighlights) {
                    tiltState?.value ?: fallbackTilt
                } else {
                    Offset.Zero
                }
                val shiftX = tilt.x * size.width * 0.16f
                val shiftY = tilt.y * size.height * 0.14f
                val sheenBrush = Brush.linearGradient(
                    colors = listOf(
                        Color.White.copy(alpha = specularAlpha),
                        Color.Transparent,
                        look.accent.copy(alpha = bottomAlpha)
                    ),
                    start = Offset(shiftX, shiftY),
                    end = Offset(size.width + shiftX, size.height + shiftY)
                )
                drawOutline(outline = outline, color = baseSurface)
                drawOutline(outline = outline, brush = sheenBrush)
                // Contact shadow stroke + directional Liquid Glass rim
                drawOutline(
                    outline = outline,
                    color = contactColor,
                    style = Stroke(width = contactWidth)
                )
                drawOutline(
                    outline = outline,
                    brush = rimBrush,
                    style = Stroke(width = rimPx)
                )
            }
        }
        .glassHighlight(shape, look.highlight.copy(alpha = look.highlight.alpha * 0.78f), 0.9.dp)
}

/**
 * Unified Liquid Glass modifier driven by [GlassSpec]. Uses Kyant backdrop refraction
 * on API 31+ when [backdrop] and shader effects are enabled, and renders calibrated
 * gradient + rim + specular bevel highlight on API < 31 or reduced transparency.
 */
@Composable
fun Modifier.applyGlassSpec(
    spec: GlassSpec,
    shape: Shape,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.wall,
    elevated: Boolean = spec.role != GlassSurfaceRole.CARD,
    pressProgress: Float = 0f,
    tintOverride: Color? = null
): Modifier {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val tiltState = LocalGlassTiltState.current
    val fallbackTilt = LocalGlassTiltOffset.current
    val surfaceColor = tintOverride ?: spec.tintColor

    if (look.reduced || isTv) {
        val opaqueSurface = if (surfaceColor.alpha < 1f) {
            surfaceColor.compositeOver(look.solidSurface)
        } else {
            surfaceColor
        }
        return this
            .clip(shape)
            .background(opaqueSurface, shape)
            .border(spec.rimWidth, look.separator.copy(alpha = 0.75f), shape)
    }

    val renderLive = spec.enableBlur && backdrop != null && isGlassRenderEffectSupported()
    val hasLensSlot = rememberLensSlot(requested = spec.enableLens && renderLive)

    if (renderLive && backdrop != null) {
        val tiltEnabled = look.prefs.motionHighlights
        return this
            .clip(shape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    if (spec.enableVibrancy) vibrancy()
                    if (spec.blurRadius > 0.dp) blur(spec.blurRadius.toPx())
                    if (hasLensSlot) {
                        val minSide = size.minDimension.coerceAtLeast(1f)
                        lens(
                            refractionHeight = spec.resolveLensHeightPx(minSide, pressProgress),
                            refractionAmount = spec.resolveLensAmountPx(minSide, pressProgress),
                            chromaticAberration = spec.dispersion > 0.01f
                        )
                    }
                },
                highlight = {
                    if (!look.prefs.glassOutlines) return@drawBackdrop null
                    val angle = if (tiltEnabled) {
                        glassTiltAngleDegrees(tiltState?.value ?: fallbackTilt)
                    } else {
                        null
                    }
                    glassHighlightOf(angle)
                },
                shadow = if (elevated && spec.shadowRadius > 0.dp) {
                    { Shadow(radius = spec.shadowRadius, color = look.shadow) }
                } else {
                    null
                },
                onDrawSurface = {
                    drawRect(surfaceColor)
                    if (look.prefs.glassOutlines) {
                        drawRect(
                            Brush.verticalGradient(
                                0f to spec.specularColor.copy(alpha = spec.specularAlpha),
                                0.45f to look.accent.copy(alpha = if (look.isDark) 0.04f else 0.02f),
                                1f to Color.Transparent
                            )
                        )
                    }
                }
            )
            .then(
                if (look.prefs.glassOutlines && spec.rimWidth > 0.dp) {
                    Modifier
                        .glassHighlight(shape, spec.specularColor.copy(alpha = (spec.specularAlpha * 1.4f).coerceIn(0.10f, 0.55f)), 0.9.dp)
                        .border(
                            width = spec.rimWidth,
                            brush = Brush.verticalGradient(
                                0f to spec.rimTopColor,
                                0.5f to Color.Transparent,
                                1f to spec.rimBottomColor
                            ),
                            shape = shape
                        )
                } else {
                    Modifier
                }
            )
    }

    // API < 31 or overlay-window path (e.g. Dialog/Sheet without window backdrop): translucent fill + gradient sheen + rim
    return this
        .clip(shape)
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val showRim = look.prefs.glassOutlines && spec.rimWidth > 0.dp
            val rimPx = if (showRim) spec.rimWidth.toPx().coerceAtLeast(1f) else 0f
            val contactWidth = 0.5.dp.toPx()
            val contactColor = Color.Black.copy(alpha = if (look.isDark) 0.34f else 0.08f)
            val rimBrush = Brush.verticalGradient(
                0f to spec.rimTopColor,
                0.5f to Color.Transparent,
                1f to spec.rimBottomColor
            )
            val fillGradient = Brush.verticalGradient(
                0f to surfaceColor.copy(alpha = (surfaceColor.alpha + 0.04f).coerceIn(0f, 1f)),
                1f to surfaceColor
            )
            val sheenGradient = Brush.verticalGradient(
                0f to spec.specularColor.copy(alpha = spec.specularAlpha * 0.72f),
                0.48f to Color.Transparent,
                1f to look.accent.copy(alpha = if (look.isDark) 0.03f else 0.02f)
            )
            onDrawBehind {
                drawOutline(outline = outline, brush = fillGradient)
                if (showRim) {
                    drawOutline(outline = outline, brush = sheenGradient)
                    drawOutline(outline = outline, color = contactColor, style = Stroke(width = contactWidth))
                    drawOutline(outline = outline, brush = rimBrush, style = Stroke(width = rimPx))
                }
            }
        }
        .then(
            if (look.prefs.glassOutlines && spec.rimWidth > 0.dp) {
                Modifier.glassHighlight(shape, spec.specularColor.copy(alpha = (spec.specularAlpha * 1.1f).coerceIn(0.08f, 0.48f)), 0.85.dp)
            } else {
                Modifier
            }
        )
}

private val LocalInsideGlassCard = compositionLocalOf { false }

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = NovaTokens.radiusCard,
    elevated: Boolean = false,
    tintOverride: Color? = null,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.wall,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = NovaPalette.current
    val base = palette.activeCard()
    val containerColor = when {
        tintOverride == null -> base
        tintOverride.alpha < 1f -> tintOverride.compositeOver(base)
        else -> tintOverride
    }
    val shape = RoundedCornerShape(cornerRadius)
    val spec = resolveGlassSpec(
        role = GlassSurfaceRole.CARD,
        isActive = tintOverride != null || elevated,
        accentColor = tintOverride,
        backdropAvailable = elevated && backdrop != null
    )
    Box(
        modifier = modifier
            .then(
                if (elevated) {
                    Modifier.applyGlassSpec(
                        spec = spec,
                        shape = shape,
                        backdrop = backdrop,
                        elevated = true,
                        tintOverride = tintOverride
                    )
                } else {
                    Modifier
                        .clip(shape)
                        .background(containerColor, shape)
                        .border(
                            width = if (tintOverride != null) spec.rimWidth else NovaTokens.hairlineWidth,
                            color = if (tintOverride != null) {
                                palette.divider.copy(alpha = 0.65f)
                            } else {
                                palette.divider.copy(alpha = 0.35f)
                            },
                            shape = shape
                        )
                }
            )
    ) {
        CompositionLocalProvider(LocalInsideGlassCard provides true) {
            content()
        }
    }
}

@Composable
fun GlassSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null
) {
    NovaSectionHeader(
        title = title,
        modifier = modifier,
        trailing = trailing
    )
}

@Composable
fun GlassGroup(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    NovaGroup(
        title = title,
        modifier = modifier,
        content = content
    )
}

@Composable
fun GlassRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    NovaRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        iconTint = iconTint,
        onClick = onClick,
        modifier = modifier,
        focusRequester = focusRequester,
        trailing = trailing
    )
}

@Composable
fun GlassDivider(insetStart: Dp = NovaTokens.rowPaddingH) {
    NovaDivider(insetStart = insetStart, insetEnd = NovaTokens.rowPaddingH)
}

/**
 * Unified optical liquid-glass switch thumb (P5): pinch = 1 - (1 - held)^2 when held,
 * shared by both [GlassSwitch] and [NovaSwitchControl].
 */
@Composable
fun NovaLiquidSwitchThumb(
    thumbBackdrop: GlassBackdrop?,
    controlSpec: GlassSpec,
    heldProgress: Float,
    scaleXValue: Float,
    scaleYValue: Float,
    velocityValue: Float,
    reduceMotion: Boolean,
    tintColor: Color = Color.White,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit = {}
) {
    val look = LocalGlassLook.current
    val capsule = CircleShape
    val held = heldProgress.coerceIn(0f, 1f)
    val pinch = 1f - (1f - held) * (1f - held)
    val hasSwitchLensSlot = rememberLensSlot(
        requested = thumbBackdrop != null && controlSpec.enableLens && !reduceMotion
    )

    val visualModifier = if (thumbBackdrop != null && !reduceMotion && !look.reduced && isGlassRenderEffectSupported()) {
        Modifier.drawBackdrop(
            backdrop = thumbBackdrop,
            shape = { capsule },
            effects = {
                blur(8f.dp.toPx() * (1f - pinch))
                if (hasSwitchLensSlot) {
                    lens(
                        refractionHeight = (5f.dp.toPx() * (0.35f + 0.65f * pinch)),
                        refractionAmount = (10f.dp.toPx() * (0.35f + 0.65f * pinch)),
                        chromaticAberration = controlSpec.dispersion > 0.01f
                    )
                }
            },
            highlight = {
                if (!look.prefs.glassOutlines) return@drawBackdrop null
                Highlight.Ambient.copy(
                    width = Highlight.Ambient.width / 1.5f,
                    blurRadius = Highlight.Ambient.blurRadius / 1.5f,
                    alpha = pinch
                )
            },
            shadow = {
                Shadow(
                    radius = controlSpec.shadowRadius.coerceAtLeast(4.dp),
                    color = Color.Black.copy(alpha = 0.08f)
                )
            },
            innerShadow = {
                InnerShadow(
                    radius = 4f.dp * pinch,
                    alpha = pinch
                )
            },
            layerBlock = {
                scaleX = scaleXValue
                scaleY = scaleYValue
                val velocity = velocityValue / 50f
                scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
            },
            onDrawSurface = {
                drawRect(tintColor.copy(alpha = (1f - pinch * 0.78f).coerceIn(0.18f, 1f)))
            }
        )
    } else {
        Modifier
            .graphicsLayer {
                if (!reduceMotion) {
                    scaleX = scaleXValue + 0.08f * pinch
                    scaleY = scaleYValue + 0.05f * pinch
                }
                alpha = lerpFloat(1f, 0.88f, pinch)
            }
            .clip(capsule)
            .background(tintColor, capsule)
            .border(
                width = if (look.prefs.glassOutlines) 0.6.dp else 0.dp,
                color = if (look.prefs.glassOutlines) Color.Black.copy(alpha = if (look.isDark) 0.20f else 0.10f) else Color.Transparent,
                shape = capsule
            )
    }

    Box(
        modifier = modifier
            .then(visualModifier)
            .then(
                if (look.prefs.glassOutlines) {
                    Modifier.glassHighlight(capsule, Color.White.copy(alpha = 0.85f), 0.75.dp)
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center,
        content = content
    )
}

@Composable
fun GlassSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val capsule = CircleShape
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val wall = LocalGlassChrome.current?.wall
    val reduceMotion = remember(context, look.prefs.motionHighlights) {
        !look.prefs.motionHighlights || GlassPerfGate.snapshotDeviceSignals(context).reduceAnimations
    }
    val useLiquid = !look.reduced && isGlassRenderEffectSupported() && !isTv

    val isDark = look.isDark
    val systemGreen = if (isDark) Color(0xFF30D158) else Color(0xFF34C759)
    val isGreenAccent = (look.accent.green > 0.6f && look.accent.red < 0.4f)
    val accentColor = if (isGreenAccent) systemGreen else look.accent
    val controlSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CONTROL,
        isActive = checked,
        accentColor = accentColor,
        backdropAvailable = useLiquid
    )

    val touchModifier = if (onCheckedChange != null) {
        Modifier.minimumInteractiveComponentSize()
    } else {
        Modifier
    }

    if (!useLiquid) {
        val source = interactionSource ?: remember { MutableInteractionSource() }
        val pressed by source.collectIsPressedAsState()
        val track by animateColorAsState(
            targetValue = if (checked) accentColor else look.fill,
            animationSpec = if (reduceMotion) snap() else NovaMotion.snappySpec(),
            label = "glass_switch_track"
        )
        val endPx = with(density) { 34.dp.toPx() }
        val startPx = with(density) { 2.dp.toPx() }
        val topPadPx = with(density) { 2.dp.toPx() }.roundToInt()
        val targetThumbX = when {
            checked && isLtr -> endPx
            checked && !isLtr -> startPx
            !checked && isLtr -> startPx
            else -> endPx
        }
        val thumbX by animateFloatAsState(
            targetValue = targetThumbX,
            animationSpec = if (reduceMotion) snap() else NovaMotion.snappySpec(),
            label = "glass_switch_knob"
        )
        val heldProgress by animateFloatAsState(
            targetValue = if (!reduceMotion && pressed && enabled) 1f else 0f,
            animationSpec = if (reduceMotion) snap() else NovaMotion.glassPressSpec(),
            label = "glass_switch_press"
        )
        val trackBrush = Brush.verticalGradient(
            0f to lerpColor(track, Color.White, if (isDark) 0.12f else 0.18f),
            1f to track
        )
        Box(
            modifier = modifier
                .then(touchModifier)
                .size(width = 64.dp, height = 28.dp)
                .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
                .then(
                    if (isTv && onCheckedChange != null) {
                        Modifier.tvFocusVisual(shape = capsule, scaleOnFocus = 1.08f)
                    } else {
                        Modifier
                    }
                )
                .clip(capsule)
                .background(trackBrush, capsule)
                .border(
                    width = controlSpec.rimWidth,
                    color = if (checked) accentColor.copy(alpha = 0.85f) else look.separator,
                    shape = capsule
                )
                .then(
                    if (onCheckedChange != null) {
                        Modifier.toggleable(
                            value = checked,
                            interactionSource = source,
                            indication = null,
                            enabled = enabled,
                            role = Role.Switch,
                            onValueChange = { next ->
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCheckedChange(next)
                            }
                        )
                    } else {
                        Modifier
                    }
                )
        ) {
            NovaLiquidSwitchThumb(
                thumbBackdrop = null,
                controlSpec = controlSpec,
                heldProgress = heldProgress,
                scaleXValue = 1f + 0.14f * heldProgress,
                scaleYValue = 1f + 0.08f * heldProgress,
                velocityValue = 0f,
                reduceMotion = reduceMotion,
                modifier = Modifier
                    .offset { IntOffset(thumbX.roundToInt(), topPadPx) }
                    .size(width = 28.dp, height = 24.dp)
            )
        }
        return
    }

    val trackColor = if (isDark) Color(0xFF787880).copy(alpha = 0.36f) else Color(0xFF787878).copy(alpha = 0.20f)
    val animatedTrackBase by animateColorAsState(
        targetValue = if (checked) accentColor else trackColor,
        animationSpec = if (reduceMotion) snap() else NovaMotion.snappySpec(),
        label = "glass_switch_track_liquid"
    )
    val dragWidth = with(density) { 20f.dp.toPx() }
    val animationScope = rememberCoroutineScope()
    val currentChecked by rememberUpdatedState(checked)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnCheckedChange by rememberUpdatedState(onCheckedChange)
    val currentIsLtr by rememberUpdatedState(isLtr)
    val currentHaptic by rememberUpdatedState(haptic)
    var didDrag by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(if (checked) 1f else 0f) }

    val dampedDragAnimation = remember(animationScope, reduceMotion) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = fraction,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = if (reduceMotion) 1f else 1.5f,
            onDragStarted = { didDrag = false },
            onDragStopped = {
                val cb = currentOnCheckedChange
                if (currentEnabled && cb != null) {
                    if (didDrag) {
                        val newChecked = targetValue >= 0.5f
                        fraction = if (newChecked) 1f else 0f
                        if (newChecked != currentChecked) {
                            currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        cb(newChecked)
                        didDrag = false
                    } else {
                        val newChecked = !currentChecked
                        fraction = if (newChecked) 1f else 0f
                        currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        cb(newChecked)
                    }
                }
            },
            onDrag = { _, dragAmount ->
                if (currentEnabled && currentOnCheckedChange != null) {
                    if (!didDrag && dragAmount.x != 0f) {
                        didDrag = true
                    }
                    if (didDrag) {
                        val delta = dragAmount.x / dragWidth
                        fraction =
                            if (currentIsLtr) (fraction + delta).fastCoerceIn(0f, 1f)
                            else (fraction - delta).fastCoerceIn(0f, 1f)
                    }
                }
            }
        )
    }

    LaunchedEffect(dampedDragAnimation) {
        snapshotFlow { fraction }
            .collectLatest { f ->
                dampedDragAnimation.updateValue(f)
            }
    }
    LaunchedEffect(checked) {
        val target = if (checked) 1f else 0f
        if (target != fraction) {
            fraction = target
            if (reduceMotion) {
                dampedDragAnimation.updateValue(target)
            } else {
                dampedDragAnimation.animateToValue(target)
            }
        }
    }

    val trackBackdrop = rememberLayerBackdrop()
    val trackRefractBackdrop = rememberBackdrop(trackBackdrop) { drawBackdrop ->
        val held = if (reduceMotion) 0f else dampedDragAnimation.pressProgress
        val pinch = 1f - (1f - held) * (1f - held)
        val sX = lerpFloat(2f / 3f, 0.75f, pinch)
        val sY = lerpFloat(0f, 0.75f, pinch)
        scale(sX, sY) {
            drawBackdrop()
        }
    }
    val thumbBackdrop: GlassBackdrop = if (wall != null) {
        rememberCombinedBackdrop(wall, trackRefractBackdrop)
    } else {
        trackRefractBackdrop
    }

    Box(
        modifier = modifier
            .then(touchModifier)
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .layerBackdrop(trackBackdrop)
                .clip(capsule)
                .drawBehind {
                    val f = dampedDragAnimation.value
                    val base = lerpColor(trackColor, accentColor, f)
                    val blended = lerpColor(animatedTrackBase, base, 0.65f)
                    drawRect(
                        Brush.verticalGradient(
                            0f to lerpColor(blended, Color.White, 0.08f),
                            1f to blended
                        )
                    )
                }
                .border(
                    width = controlSpec.rimWidth,
                    color = if (checked) accentColor.copy(alpha = 0.50f) else look.cardBorder.copy(alpha = 0.55f),
                    shape = capsule
                )
                .size(64f.dp, 28f.dp)
        )

        NovaLiquidSwitchThumb(
            thumbBackdrop = thumbBackdrop,
            controlSpec = controlSpec,
            heldProgress = dampedDragAnimation.pressProgress,
            scaleXValue = dampedDragAnimation.scaleX,
            scaleYValue = dampedDragAnimation.scaleY,
            velocityValue = dampedDragAnimation.velocity,
            reduceMotion = reduceMotion,
            modifier = Modifier
                .graphicsLayer {
                    val f = dampedDragAnimation.value
                    val padding = 2f.dp.toPx()
                    translationX =
                        if (isLtr) lerpFloat(padding, padding + dragWidth, f)
                        else lerpFloat(-padding, -(padding + dragWidth), f)
                }
                .semantics {
                    role = Role.Switch
                    toggleableState = ToggleableState(checked)
                    if (onCheckedChange != null) {
                        onClick {
                            if (enabled) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onCheckedChange(!checked)
                                true
                            } else {
                                false
                            }
                        }
                    }
                }
                .then(
                    if (enabled && onCheckedChange != null) {
                        dampedDragAnimation.modifier
                    } else {
                        Modifier
                    }
                )
                .size(40f.dp, 24f.dp)
        )
    }
}

@Composable
fun GlassSwitchRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    NovaSwitchRow(
        title = title,
        desc = subtitle,
        icon = icon,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier
    )
}

@Composable
fun <T> GlassSegmented(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    firstOptionFocusRequester: FocusRequester? = null
) {
    if (options.isEmpty()) return
    val isTv = LocalIsTv.current
    val look = LocalGlassLook.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val selectedIdx = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val animationScope = rememberCoroutineScope()

    val palette = NovaPalette.current
    val context = LocalContext.current
    val reduceMotion = remember(context, look.prefs.motionHighlights) {
        !look.prefs.motionHighlights || GlassPerfGate.snapshotDeviceSignals(context).reduceAnimations
    }
    val controlSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CONTROL,
        isActive = true,
        backdropAvailable = false
    )
    val trackShape = RoundedCornerShape(NovaTokens.radiusControl)
    val thumbShape = RoundedCornerShape(NovaTokens.radiusCover)
    val trackColor = if (palette.isDark) Color(0xFF2C2C2E) else palette.elevated

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(if (isTv) 50.dp else 44.dp)
            .clip(trackShape)
            .background(trackColor, trackShape)
            .border(NovaTokens.hairlineWidth, look.cardBorder.copy(alpha = 0.55f), trackShape)
            .padding(3.dp)
    ) {
        val slotWidth = maxWidth / options.size
        val slotWidthPx = with(density) { slotWidth.toPx() }

        val currentOptions by rememberUpdatedState(options)
        val currentSelectedIdx by rememberUpdatedState(selectedIdx)
        val currentOnSelect by rememberUpdatedState(onSelect)
        val currentIsRtl by rememberUpdatedState(isRtl)
        val currentSlotWidthPx by rememberUpdatedState(slotWidthPx)
        val currentHaptic by rememberUpdatedState(haptic)

        var lastDispatchedIdx by remember(options.size) { mutableIntStateOf(selectedIdx) }
        SideEffect {
            lastDispatchedIdx = selectedIdx
        }

        var didDrag by remember { mutableStateOf(false) }
        var downPosition by remember { mutableStateOf<Offset?>(null) }
        var cumulativeDragPx by remember { mutableFloatStateOf(0f) }

        val dampedDragAnimation = remember(animationScope, options.size, reduceMotion) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = currentSelectedIdx.toFloat(),
                valueRange = 0f..(options.size - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = if (reduceMotion) 1f else 1.06f,
                onDragStarted = { pos ->
                    downPosition = pos
                    didDrag = false
                    cumulativeDragPx = 0f
                },
                onDragStopped = {
                    val opts = currentOptions
                    val targetIdx = if (didDrag) {
                        targetValue.roundToInt().coerceIn(0, opts.lastIndex)
                    } else {
                        val wPx = currentSlotWidthPx
                        val tapX = downPosition?.x
                        if (tapX != null && wPx > 0f) {
                            val rawSlot = (tapX / wPx).toInt().coerceIn(0, opts.lastIndex)
                            if (currentIsRtl) (opts.lastIndex - rawSlot) else rawSlot
                        } else {
                            currentSelectedIdx
                        }
                    }
                    if (targetIdx != lastDispatchedIdx) {
                        lastDispatchedIdx = targetIdx
                        currentHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentOnSelect(opts[targetIdx].first)
                    }
                    animateToValue(targetIdx.toFloat())
                    didDrag = false
                    downPosition = null
                    cumulativeDragPx = 0f
                },
                onDrag = { _, dragAmount ->
                    val dist = hypot(dragAmount.x, dragAmount.y)
                    if (dist <= 0f) return@DampedDragAnimation
                    cumulativeDragPx += dist
                    if (!didDrag && cumulativeDragPx > touchSlop) {
                        didDrag = true
                    }
                    if (didDrag && currentSlotWidthPx > 0f) {
                        val delta = (dragAmount.x / currentSlotWidthPx) * if (currentIsRtl) -1f else 1f
                        updateValue((targetValue + delta).coerceIn(0f, (currentOptions.size - 1).toFloat()))
                    }
                }
            )
        }

        LaunchedEffect(selectedIdx) {
            val target = selectedIdx.toFloat()
            if (abs(dampedDragAnimation.targetValue - target) > 0.01f) {
                dampedDragAnimation.animateToValue(target)
            }
        }

        val thumbSurface = if (palette.isDark) palette.elevated else palette.card

        Box(
            modifier = Modifier
                .width(slotWidth)
                .fillMaxHeight()
                .graphicsLayer {
                    val frac = dampedDragAnimation.value
                    translationX = if (isRtl) -frac * slotWidthPx else frac * slotWidthPx
                    scaleX = dampedDragAnimation.scaleX
                    scaleY = dampedDragAnimation.scaleY
                }
                .applyGlassSpec(
                    spec = controlSpec,
                    shape = thumbShape,
                    backdrop = null,
                    elevated = false,
                    tintOverride = thumbSurface
                )
        )

        Row(
            modifier = Modifier
                .fillMaxSize()
                .then(if (isTv) Modifier.focusGroup() else Modifier)
                .then(if (!isTv) dampedDragAnimation.modifier else Modifier)
                .selectableGroup()
        ) {
            options.forEachIndexed { index, (value, label) ->
                val isSelected = value == selected
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .tvFocusVisual(
                            shape = thumbShape,
                            scaleOnFocus = 1.04f,
                            focusRequester = if (index == 0) firstOptionFocusRequester else null
                        )
                        .clip(thumbShape)
                        .selectable(
                            selected = isSelected,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            role = Role.Tab,
                            onClick = {
                                if (index != lastDispatchedIdx) {
                                    lastDispatchedIdx = index
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(value)
                                    dampedDragAnimation.animateToValue(index.toFloat())
                                }
                            }
                        )
                        .padding(horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) look.textPrimary else look.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}

@Composable
fun GlassCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    tint: Color? = null,
    backdrop: GlassBackdrop? = null,
    focusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val haptic = LocalHapticFeedback.current
    val isTv = LocalIsTv.current
    val capsule = CircleShape
    val wall = backdrop ?: LocalGlassChrome.current?.wall
    val animationScope = rememberCoroutineScope()
    val interactiveHighlight = remember(animationScope) {
        InteractiveHighlight(animationScope = animationScope)
    }

    val useLiquid = !look.reduced && isGlassRenderEffectSupported() && wall != null && !isTv

    if (useLiquid) {
        val buttonTint = tint ?: Color.Unspecified
        Box(
            modifier = modifier
                .minimumInteractiveComponentSize()
                .size(size)
                .drawBackdrop(
                    backdrop = wall,
                    shape = { capsule },
                    effects = {
                        vibrancy()
                        blur(2f.dp.toPx())
                        if (isGlassLensSupported()) {
                            lens(12f.dp.toPx(), 24f.dp.toPx())
                        }
                    },
                    layerBlock = {
                        val width = this.size.width
                        val height = this.size.height
                        val progress = interactiveHighlight.pressProgress
                        val scale = lerpFloat(1f, 1f + 4f.dp.toPx() / height, progress)

                        val maxOffset = this.size.minDimension
                        val initialDerivative = 0.05f
                        val offset = interactiveHighlight.offset
                        translationX = maxOffset * tanh(initialDerivative * offset.x / maxOffset)
                        translationY = maxOffset * tanh(initialDerivative * offset.y / maxOffset)

                        val maxDragScale = 4f.dp.toPx() / height
                        val offsetAngle = atan2(offset.y, offset.x)
                        scaleX = scale + maxDragScale * abs(cos(offsetAngle) * offset.x / this.size.maxDimension) *
                            (width / height).fastCoerceAtMost(1f)
                        scaleY = scale + maxDragScale * abs(sin(offsetAngle) * offset.y / this.size.maxDimension) *
                            (height / width).fastCoerceAtMost(1f)
                    },
                    onDrawSurface = {
                        if (buttonTint.isSpecified) {
                            drawRect(buttonTint, blendMode = BlendMode.Hue)
                            drawRect(buttonTint.copy(alpha = 0.24f))
                        }
                        drawRect(look.pillSurface.copy(alpha = (look.pillSurface.alpha * 0.85f).coerceIn(0.32f, 0.78f)))
                        drawRect(
                            Brush.verticalGradient(
                                0f to Color.White.copy(alpha = if (look.isDark) 0.14f else 0.30f),
                                0.5f to Color.Transparent
                            )
                        )
                    }
                )
                .glassHighlight(capsule, look.highlight.copy(alpha = 0.82f), 0.9.dp)
                .mornyeGlassRim(shape = capsule, isDark = look.isDark, strokeWidth = 0.9.dp)
                .clickable(
                    interactionSource = null,
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    }
                )
                .then(interactiveHighlight.modifier)
                .then(interactiveHighlight.gestureModifier),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint ?: look.textPrimary,
                modifier = Modifier.size(21.dp)
            )
        }
    } else {
        val source = remember { MutableInteractionSource() }
        Box(
            modifier = modifier
                .minimumInteractiveComponentSize()
                .glassPress(source, scale = 1.06f)
                .size(size)
                .liquidGlass(shape = capsule, elevated = true, backdrop = backdrop)
                .tvFocusable(
                    shape = capsule,
                    scaleOnFocus = 1.08f,
                    interactionSource = source,
                    indication = ripple(bounded = true, color = look.accent),
                    role = Role.Button,
                    focusRequester = focusRequester,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = tint ?: look.textPrimary,
                modifier = Modifier.size(21.dp)
            )
        }
    }
}

@Composable
fun GlassCapsuleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    prominent: Boolean = false,
    enabled: Boolean = true,
    tint: Color? = null,
    @Suppress("UNUSED_PARAMETER") backdrop: GlassBackdrop? = null,
    focusRequester: FocusRequester? = null
) {
    val palette = app.novavpn.ui.design.NovaPalette.current
    val haptic = LocalHapticFeedback.current
    val capsule = CircleShape
    val accent = tint ?: palette.accent
    val resolvedBackdrop = backdrop ?: LocalGlassChrome.current?.wall
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.BUTTON,
        isActive = prominent,
        accentColor = accent,
        backdropAvailable = !prominent && resolvedBackdrop != null
    )
    val bgColor = when {
        prominent -> accent
        tint != null && tint.isSpecified -> tint.copy(alpha = 0.16f)
        else -> buttonSpec.tintColor
    }
    val fgColor = when {
        prominent -> palette.onAccent
        tint != null && tint.isSpecified -> tint
        else -> palette.textPrimary
    }
    val source = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .glassPress(source, scale = 0.97f)
            .defaultMinSize(minHeight = 48.dp)
            .applyGlassSpec(
                spec = buttonSpec,
                shape = capsule,
                backdrop = if (prominent) null else resolvedBackdrop,
                elevated = prominent,
                tintOverride = bgColor
            )
            .tvFocusable(
                shape = capsule,
                scaleOnFocus = 1.04f,
                enabled = enabled,
                role = Role.Button,
                interactionSource = source,
                indication = ripple(bounded = true, color = accent),
                focusRequester = focusRequester,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
            )
            .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
            .padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = fgColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun GlassBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    showDot: Boolean = false
) {
    val palette = app.novavpn.ui.design.NovaPalette.current
    val capsule = CircleShape
    Surface(
        modifier = modifier,
        shape = capsule,
        color = color.copy(alpha = if (palette.isDark) 0.16f else 0.12f),
        border = BorderStroke(app.novavpn.ui.design.NovaTokens.hairlineWidth, color.copy(alpha = 0.28f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (showDot) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(color)
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun GlassModalDialog(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    initialFocusRequester: FocusRequester? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val hostView = LocalView.current
    val parentLastFocus = LocalLastTvFocusRequester.current
    val returnTarget = remember(isTv) { if (isTv) parentLastFocus?.value else null }
    val closeRequester = remember { FocusRequester() }
    val dialogFocusState = remember { mutableStateOf<FocusRequester?>(null) }

    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    DisposableEffect(Unit) {
        onDispose {
            if (isTv) {
                hostView.post { runCatching { returnTarget?.requestFocus() } }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true)
    ) {
        BackHandler(onBack = onDismissRequest)
        if (isTv && visible) {
            LaunchedEffect(visible, initialFocusRequester) {
                delay(60)
                val focusedPrimary = initialFocusRequester != null &&
                    runCatching { initialFocusRequester.requestFocus() }.isSuccess
                if (!focusedPrimary) {
                    runCatching { closeRequester.requestFocus() }
                }
            }
        }
        val sheetPalette = NovaPalette.current
        CompositionLocalProvider(
            LocalGlassChrome provides null,
            NovaPalette.LocalInsideSheet provides true,
            LocalLastTvFocusRequester provides dialogFocusState
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = fadeIn(tween(NovaTokens.motionFastMs)) + scaleIn(
                    initialScale = 0.94f,
                    animationSpec = NovaTokens.gentleSpring()
                ),
                exit = fadeOut(tween(NovaTokens.motionFastMs)) + scaleOut(targetScale = 0.96f)
            ) {
                val modalShape = RoundedCornerShape(NovaTokens.radiusSheet)
                val modalSpec = resolveGlassSpec(
                    role = GlassSurfaceRole.SURFACE,
                    backdropAvailable = false
                )
                Box(
                    modifier = modifier
                        .padding(horizontal = if (isTv) 32.dp else 20.dp, vertical = 24.dp)
                        .widthIn(max = if (isTv) 680.dp else 520.dp)
                        .then(if (isTv) Modifier.heightIn(max = 480.dp) else Modifier)
                        .fillMaxWidth()
                        .applyGlassSpec(
                            spec = modalSpec,
                            shape = modalShape,
                            backdrop = null,
                            elevated = true,
                            tintOverride = sheetPalette.sheet
                        )
                        .then(if (isTv) Modifier.focusGroup() else Modifier)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(NovaTokens.rowPaddingH)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                if (icon != null) {
                                    Box(
                                        modifier = Modifier
                                            .size(34.dp)
                                            .clip(RoundedCornerShape(NovaTokens.radiusCover))
                                            .background(sheetPalette.accent.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            tint = sheetPalette.accent,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(NovaTokens.gapMd))
                                }
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = sheetPalette.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            GlassCircleButton(
                                icon = GlassIcons.Close,
                                contentDescription = stringResource(R.string.common_close),
                                onClick = onDismissRequest,
                                size = 40.dp,
                                focusRequester = closeRequester
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        content()
                    }
                }
            }
        }
    }
}

@Composable
fun GlassSheet(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    initialFocusRequester: FocusRequester? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val hostView = LocalView.current
    val parentLastFocus = LocalLastTvFocusRequester.current
    val returnTarget = remember(isTv) { if (isTv) parentLastFocus?.value else null }
    val closeRequester = remember { FocusRequester() }
    val dialogFocusState = remember { mutableStateOf<FocusRequester?>(null) }

    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible = true }

    DisposableEffect(Unit) {
        onDispose {
            if (isTv) {
                hostView.post { runCatching { returnTarget?.requestFocus() } }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = isTv,
            dismissOnBackPress = true
        )
    ) {
        BackHandler(onBack = onDismissRequest)
        if (isTv && visible) {
            LaunchedEffect(visible, initialFocusRequester) {
                delay(60)
                val focusedPrimary = initialFocusRequester != null &&
                    runCatching { initialFocusRequester.requestFocus() }.isSuccess
                if (!focusedPrimary) {
                    runCatching { closeRequester.requestFocus() }
                }
            }
        }
        val sheetPalette = NovaPalette.current
        CompositionLocalProvider(
            LocalGlassChrome provides null,
            NovaPalette.LocalInsideSheet provides true,
            LocalLastTvFocusRequester provides dialogFocusState
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(look.dim.copy(alpha = look.dim.alpha * 0.72f))
                    .then(
                        if (!isTv) {
                            Modifier.clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onDismissRequest
                            )
                        } else {
                            Modifier
                        }
                    ),
                contentAlignment = if (isTv) Alignment.Center else Alignment.BottomCenter
            ) {
                AnimatedVisibility(
                    visible = visible,
                    enter = slideInVertically(
                        initialOffsetY = { it / 2 },
                        animationSpec = NovaTokens.gentleSpring()
                    ) + fadeIn(tween(NovaTokens.motionMediumMs)),
                    exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(tween(NovaTokens.motionFastMs))
                ) {
                    val sheetShape = if (isTv) {
                        RoundedCornerShape(NovaTokens.radiusSheet)
                    } else {
                        RoundedCornerShape(
                            topStart = NovaTokens.radiusSheet,
                            topEnd = NovaTokens.radiusSheet
                        )
                    }
                    val sheetSpec = resolveGlassSpec(
                        role = GlassSurfaceRole.SURFACE,
                        backdropAvailable = false
                    )
                    Box(
                        modifier = modifier
                            .then(if (isTv) Modifier.padding(horizontal = 32.dp, vertical = 20.dp) else Modifier)
                            .widthIn(max = if (isTv) 720.dp else 600.dp)
                            .fillMaxWidth()
                            .heightIn(max = if (isTv) 470.dp else 680.dp)
                            .applyGlassSpec(
                                spec = sheetSpec,
                                shape = sheetShape,
                                backdrop = null,
                                elevated = true,
                                tintOverride = sheetPalette.sheet
                            )
                            .then(if (isTv) Modifier.focusGroup() else Modifier)
                            .then(
                                if (!isTv) {
                                    Modifier.clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {}
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            .then(if (!isTv) Modifier.navigationBarsPadding() else Modifier)
                            .padding(start = 20.dp, end = 20.dp, top = if (isTv) 18.dp else 10.dp, bottom = 20.dp)
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            if (!isTv) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.CenterHorizontally)
                                        .size(width = 40.dp, height = 4.dp)
                                        .clip(CircleShape)
                                        .background(sheetPalette.textMuted.copy(alpha = 0.55f))
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    if (icon != null) {
                                        Box(
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(RoundedCornerShape(NovaTokens.radiusCover))
                                                .background(sheetPalette.accent.copy(alpha = 0.14f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = icon,
                                                contentDescription = null,
                                                tint = sheetPalette.accent,
                                                modifier = Modifier.size(19.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(NovaTokens.gapMd))
                                    }
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = sheetPalette.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                GlassCircleButton(
                                    icon = GlassIcons.Close,
                                    contentDescription = stringResource(R.string.common_close),
                                    onClick = onDismissRequest,
                                    size = 40.dp,
                                    focusRequester = closeRequester
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            content()
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun novaOutlinedTextFieldColors(transparentContainer: Boolean = false): TextFieldColors {
    val look = LocalGlassLook.current
    val container = if (transparentContainer) Color.Transparent else look.fill2
    val border = if (transparentContainer) Color.Transparent else look.separator
    val focusedBorder = if (transparentContainer) Color.Transparent else look.accent.copy(alpha = 0.65f)
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = look.textPrimary,
        unfocusedTextColor = look.textPrimary,
        disabledTextColor = look.textMuted,
        focusedContainerColor = container,
        unfocusedContainerColor = container,
        disabledContainerColor = look.fill.copy(alpha = 0.35f),
        cursorColor = look.accent,
        focusedBorderColor = focusedBorder,
        unfocusedBorderColor = border,
        disabledBorderColor = Color.Transparent,
        focusedLabelColor = look.accent,
        unfocusedLabelColor = look.textSecondary,
        disabledLabelColor = look.textMuted,
        focusedPlaceholderColor = look.textMuted,
        unfocusedPlaceholderColor = look.textMuted,
        focusedSupportingTextColor = look.textSecondary,
        unfocusedSupportingTextColor = look.textSecondary,
        focusedLeadingIconColor = look.accent,
        unfocusedLeadingIconColor = look.textSecondary,
        focusedTrailingIconColor = look.accent,
        unfocusedTrailingIconColor = look.textSecondary
    )
}

@Composable
fun GlassOptionPill(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val palette = app.novavpn.ui.design.NovaPalette.current
    val shape = CircleShape
    val bgColor = if (selected) palette.accent.copy(alpha = 0.16f) else palette.elevated
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 40.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(bgColor, shape)
            .border(
                width = if (selected) 1.dp else app.novavpn.ui.design.NovaTokens.hairlineWidth,
                color = if (selected) palette.accent else palette.divider,
                shape = shape
            )
            .then(
                if (enabled) {
                    Modifier.tvFocusable(shape = shape, scaleOnFocus = 1.04f, onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) palette.accent else palette.textSecondary,
            maxLines = 1
        )
    }
}

/**
 * Shared-edge grouped list shape (Spec §3c): rounded outer corners, flat inner joints.
 */
fun groupedItemShape(
    index: Int,
    count: Int,
    outerRadius: Dp = 26.dp,
    innerRadius: Dp = 6.dp
): CornerBasedShape = when {
    count <= 1 -> RoundedCornerShape(outerRadius)
    index <= 0 -> RoundedCornerShape(
        topStart = outerRadius,
        topEnd = outerRadius,
        bottomStart = innerRadius,
        bottomEnd = innerRadius
    )
    index >= count - 1 -> RoundedCornerShape(
        topStart = innerRadius,
        topEnd = innerRadius,
        bottomStart = outerRadius,
        bottomEnd = outerRadius
    )
    else -> RoundedCornerShape(innerRadius)
}

/**
 * Expandable Control Center style row with rotating chevron arrow (Spec §3c).
 */
@Composable
fun GlassExpandableRow(
    title: String,
    subtitle: String? = null,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    trailingSummary: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val arrowRotation by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "expand_chevron"
    )
    Column(modifier = modifier.fillMaxWidth()) {
        GlassRow(
            title = title,
            subtitle = subtitle,
            icon = icon,
            iconTint = iconTint,
            onClick = onToggle,
            trailing = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (!trailingSummary.isNullOrBlank()) {
                        Text(
                            text = trailingSummary,
                            style = MaterialTheme.typography.labelMedium,
                            color = look.textMuted,
                            maxLines = 1
                        )
                    }
                    Icon(
                        imageVector = GlassIcons.ChevronRight,
                        contentDescription = null,
                        tint = look.textSecondary,
                        modifier = Modifier
                            .size(16.dp)
                            .graphicsLayer { rotationZ = arrowRotation }
                    )
                }
            }
        )
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(tween(180)) + expandVertically(spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)),
            exit = fadeOut(tween(120)) + shrinkVertically(tween(160))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                content = content
            )
        }
    }
}

/**
 * Liquid glass chip with optional selected checkmark and dismiss (X) button (Spec §3b).
 */
@Composable
fun GlassChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: ImageVector? = null,
    onDismiss: (() -> Unit)? = null,
    dismissContentDescription: String? = null,
    enabled: Boolean = true,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.wall
) {
    val look = LocalGlassLook.current
    val shape = CircleShape
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val tint = if (selected) look.accent.copy(alpha = if (look.isDark) 0.28f else 0.22f) else null

    Row(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.45f)
            .glassPress(source, scale = 1.05f)
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 36.dp)
            .novaGlass(
                shape = shape,
                backdrop = backdrop,
                elevated = selected,
                tintOverride = tint,
                pressProgress = if (pressed) 1f else 0f
            )
            .border(
                width = if (selected) 1.dp else 0.65.dp,
                color = if (selected) look.accent.copy(alpha = 0.65f) else look.cardBorder,
                shape = shape
            )
            .clickable(
                enabled = enabled,
                interactionSource = source,
                indication = ripple(bounded = true, color = look.accent),
                role = Role.Button,
                onClick = onClick
            )
            .padding(start = 12.dp, end = if (onDismiss != null) 4.dp else 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        val effectiveLeading = if (selected) GlassIcons.Check else leadingIcon
        if (effectiveLeading != null) {
            Icon(
                imageVector = effectiveLeading,
                contentDescription = null,
                tint = if (selected) look.accent else look.textSecondary,
                modifier = Modifier.size(14.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) look.textPrimary else look.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (onDismiss != null) {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable(
                        enabled = enabled,
                        role = Role.Button,
                        onClick = onDismiss
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.Close,
                    contentDescription = dismissContentDescription ?: stringResource(R.string.common_close),
                    tint = look.textSecondary,
                    modifier = Modifier.size(12.dp)
                )
            }
        }
    }
}

/**
 * In-tree liquid glass toast capsule rendered inside the same Compose tree
 * so it can refract the live underlying backdrop (Spec §3d).
 */
@Composable
fun GlassToastBanner(
    message: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.combined
) {
    val look = LocalGlassLook.current
    val shape = CircleShape
    val surfaceSpec = resolveGlassSpec(
        role = GlassSurfaceRole.SURFACE,
        backdropAvailable = backdrop != null
    )
    Row(
        modifier = modifier
            .widthIn(max = 460.dp)
            .padding(horizontal = 16.dp)
            .applyGlassSpec(
                spec = surfaceSpec,
                shape = shape,
                backdrop = backdrop,
                elevated = true,
                tintOverride = if (look.isDark) Color(0xCC12151E) else Color(0xCCF4F7FC)
            )
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = look.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = look.accent,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onAction)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}


