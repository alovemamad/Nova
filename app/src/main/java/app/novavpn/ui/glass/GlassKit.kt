package app.novavpn.ui.glass

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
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

private val LocalInsideGlassCard = compositionLocalOf { false }

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = MornyeTokens.radiusCard,
    elevated: Boolean = false,
    tintOverride: Color? = null,
    backdrop: GlassBackdrop? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val insideCard = LocalInsideGlassCard.current
    val chromeWall = LocalGlassChrome.current?.wall
    val resolvedBackdrop = backdrop ?: if (
        !insideCard &&
        !look.reduced &&
        look.prefs.glassLists &&
        isGlassRenderEffectSupported()
    ) {
        chromeWall
    } else {
        null
    }
    Box(
        modifier = modifier.liquidGlass(
            shape = mornyeSquircle(cornerRadius),
            elevated = elevated,
            tintOverride = tintOverride,
            backdrop = resolvedBackdrop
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
    val look = LocalGlassLook.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.2.sp),
            color = look.textSecondary,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted,
                maxLines = 1
            )
        }
    }
}

@Composable
fun GlassGroup(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            GlassSectionHeader(title = title)
        }
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                content = content
            )
        }
    }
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
    val look = LocalGlassLook.current
    val source = remember { MutableInteractionSource() }
    val pressIndication = glassRowIndication()
    val rowShape = RoundedCornerShape(14.dp)
    val clickableMod = if (onClick != null) {
        modifier.tvFocusable(
            shape = rowShape,
            scaleOnFocus = 1.02f,
            interactionSource = source,
            indication = pressIndication,
            role = Role.Button,
            focusRequester = focusRequester,
            onClick = onClick
        )
    } else {
        modifier
    }

    val effectiveTint = iconTint ?: look.accent
    val iconShape = mornyeSquircle(MornyeTokens.radiusCover)
    val iconBrush = remember(effectiveTint) {
        Brush.verticalGradient(
            0f to lerpColor(effectiveTint, Color.White, 0.24f),
            0.62f to effectiveTint,
            1f to lerpColor(effectiveTint, Color.Black, 0.14f)
        )
    }

    Row(
        modifier = clickableMod
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(MornyeTokens.rowIconSize)
                    .clip(iconShape)
                    .background(iconBrush)
                    .glassHighlight(iconShape, Color.White.copy(alpha = 0.42f), 0.5.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(19.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = look.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(12.dp))
            trailing()
        }
    }
}

@Composable
fun GlassDivider(insetStart: Dp = 16.dp) {
    val look = LocalGlassLook.current
    HorizontalDivider(
        modifier = Modifier.padding(start = insetStart, end = 16.dp),
        thickness = 0.5.dp,
        color = look.separator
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
    val capsule = CircleShape
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val wall = LocalGlassChrome.current?.wall
    val useLiquid = !look.reduced && isGlassRenderEffectSupported() && wall != null

    if (!useLiquid) {
        val source = interactionSource ?: remember { MutableInteractionSource() }
        val pressed by source.collectIsPressedAsState()
        val track by animateColorAsState(
            targetValue = if (checked) look.accent else look.fill,
            animationSpec = tween(220),
            label = "glass_switch_track"
        )
        val endPx = with(density) { 34.dp.toPx() }
        val startPx = with(density) { 2.dp.toPx() }
        val topPadPx = with(density) { 2.dp.toPx() }.roundToInt()
        val thumbX by animateFloatAsState(
            targetValue = if (checked) endPx else startPx,
            animationSpec = spring(dampingRatio = 0.6f, stiffness = 380f),
            label = "glass_switch_knob"
        )
        val squash by animateFloatAsState(
            targetValue = if (pressed && enabled) 1f else 0f,
            animationSpec = spring(dampingRatio = 0.6f, stiffness = 380f),
            label = "glass_switch_press"
        )
        Box(
            modifier = modifier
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
                .background(track)
                .border(0.6.dp, if (checked) look.accent else look.separator, capsule)
                .then(
                    if (onCheckedChange != null) {
                        Modifier.toggleable(
                            value = checked,
                            interactionSource = source,
                            indication = null,
                            enabled = enabled,
                            role = Role.Switch,
                            onValueChange = onCheckedChange
                        )
                    } else {
                        Modifier
                    }
                )
        ) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(thumbX.roundToInt(), topPadPx) }
                    .size(width = 28.dp, height = 24.dp)
                    .graphicsLayer {
                        scaleX = 1f + 0.18f * squash
                        scaleY = 1f + 0.10f * squash
                    }
                    .clip(capsule)
                    .background(lerpColor(Color.White, Color.White.copy(alpha = 0.78f), squash))
                    .border(0.5.dp, Color.Black.copy(alpha = 0.08f), capsule)
                    .glassHighlight(capsule, Color.White, 0.8.dp)
            )
        }
        return
    }

    val isDark = look.isDark
    val systemGreen = if (isDark) Color(0xFF30D158) else Color(0xFF34C759)
    val isGreenAccent = (look.accent.green > 0.6f && look.accent.red < 0.4f)
    val accentColor = if (isGreenAccent) systemGreen else look.accent
    val trackColor = if (isDark) Color(0xFF787880).copy(alpha = 0.36f) else Color(0xFF787878).copy(alpha = 0.20f)

    val dragWidth = with(density) { 20f.dp.toPx() }
    val animationScope = rememberCoroutineScope()
    val currentChecked by rememberUpdatedState(checked)
    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnCheckedChange by rememberUpdatedState(onCheckedChange)
    val currentIsLtr by rememberUpdatedState(isLtr)
    var didDrag by remember { mutableStateOf(false) }
    var fraction by remember { mutableFloatStateOf(if (checked) 1f else 0f) }

    val dampedDragAnimation = remember(animationScope) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = fraction,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.5f,
            onDragStarted = { didDrag = false },
            onDragStopped = {
                val cb = currentOnCheckedChange
                if (currentEnabled && cb != null) {
                    if (didDrag) {
                        val newChecked = targetValue >= 0.5f
                        fraction = if (newChecked) 1f else 0f
                        cb(newChecked)
                        didDrag = false
                    } else {
                        val newChecked = !currentChecked
                        fraction = if (newChecked) 1f else 0f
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
            dampedDragAnimation.animateToValue(target)
        }
    }

    val trackBackdrop = rememberLayerBackdrop()

    Box(
        modifier = modifier
            .graphicsLayer { alpha = if (enabled) 1f else 0.4f }
            .then(
                if (isTv && onCheckedChange != null) {
                    Modifier
                        .tvFocusVisual(shape = capsule, scaleOnFocus = 1.08f)
                        .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .layerBackdrop(trackBackdrop)
                .clip(capsule)
                .drawBehind {
                    val f = dampedDragAnimation.value
                    drawRect(lerpColor(trackColor, accentColor, f))
                }
                .size(64f.dp, 28f.dp)
        )

        Box(
            Modifier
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
                                onCheckedChange(!checked)
                                true
                            } else {
                                false
                            }
                        }
                    }
                }
                .then(
                    if (enabled && onCheckedChange != null && !isTv) {
                        dampedDragAnimation.modifier
                    } else {
                        Modifier
                    }
                )
                .drawBackdrop(
                    backdrop = rememberCombinedBackdrop(
                        wall,
                        rememberBackdrop(trackBackdrop) { drawBackdrop ->
                            val progress = dampedDragAnimation.pressProgress
                            val scaleX = lerpFloat(2f / 3f, 0.75f, progress)
                            val scaleY = lerpFloat(0f, 0.75f, progress)
                            scale(scaleX, scaleY) {
                                drawBackdrop()
                            }
                        }
                    ),
                    shape = { capsule },
                    effects = {
                        val progress = dampedDragAnimation.pressProgress
                        blur(8f.dp.toPx() * (1f - progress))
                        if (isGlassLensSupported()) {
                            lens(
                                5f.dp.toPx() * progress,
                                10f.dp.toPx() * progress,
                                chromaticAberration = true
                            )
                        }
                    },
                    highlight = {
                        val progress = dampedDragAnimation.pressProgress
                        Highlight.Ambient.copy(
                            width = Highlight.Ambient.width / 1.5f,
                            blurRadius = Highlight.Ambient.blurRadius / 1.5f,
                            alpha = progress
                        )
                    },
                    shadow = {
                        Shadow(
                            radius = 4f.dp,
                            color = Color.Black.copy(alpha = 0.05f)
                        )
                    },
                    innerShadow = {
                        val progress = dampedDragAnimation.pressProgress
                        InnerShadow(
                            radius = 4f.dp * progress,
                            alpha = progress
                        )
                    },
                    layerBlock = {
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                        val velocity = dampedDragAnimation.velocity / 50f
                        scaleX /= 1f - (velocity * 0.75f).fastCoerceIn(-0.2f, 0.2f)
                        scaleY *= 1f - (velocity * 0.25f).fastCoerceIn(-0.2f, 0.2f)
                    },
                    onDrawSurface = {
                        val progress = dampedDragAnimation.pressProgress
                        drawRect(Color.White.copy(alpha = 1f - progress))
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
    val isTv = LocalIsTv.current
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    GlassRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        onClick = {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onCheckedChange(!checked)
        },
        modifier = modifier
    ) {
        GlassSwitch(
            checked = checked,
            onCheckedChange = if (isTv) {
                null
            } else {
                {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(it)
                }
            },
            interactionSource = source
        )
    }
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
    val capsule = RoundedCornerShape(22.dp)
    val thumbShape = RoundedCornerShape(19.dp)
    val selectedIdx = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val animationScope = rememberCoroutineScope()

    val trackBackdrop = LocalGlassChrome.current?.wall
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(if (isTv) 50.dp else 44.dp)
            .liquidGlass(
                shape = capsule,
                elevated = false,
                tintOverride = if (look.reduced) (if (look.isDark) Color(0xFF2C2C2E) else Color(0xFFE9E9EE)) else look.fill2,
                backdrop = if (isTv) null else trackBackdrop
            )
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

        val dampedDragAnimation = remember(animationScope, options.size) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = currentSelectedIdx.toFloat(),
                valueRange = 0f..(options.size - 1).toFloat(),
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 1.06f,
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

        val thumbBrush = remember(
            look.isDark,
            look.accent,
            look.secondaryAccent,
            look.thumb,
            look.prefs.material
        ) {
            if (look.isDark) {
                Brush.horizontalGradient(
                    listOf(look.accent.copy(alpha = 0.30f), look.secondaryAccent.copy(alpha = 0.24f))
                )
            } else {
                val base = lerpColor(look.thumb, look.accent, 0.14f)
                Brush.horizontalGradient(listOf(base, lerpColor(base, look.secondaryAccent, 0.08f)))
            }
        }

        val wall = LocalGlassChrome.current?.wall
        val useThumbBackdrop = !look.reduced && isGlassRenderEffectSupported() && wall != null && !isTv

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
                .clip(thumbShape)
                .background(thumbBrush)
                .then(
                    if (useThumbBackdrop && wall != null) {
                        Modifier.drawBackdrop(
                            backdrop = wall,
                            shape = { thumbShape },
                            effects = {
                                val progress = dampedDragAnimation.pressProgress
                                if (progress > 0f && isGlassLensSupported()) {
                                    lens(
                                        6f.dp.toPx() * progress,
                                        12f.dp.toPx() * progress,
                                        chromaticAberration = true
                                    )
                                }
                            },
                            highlight = {
                                val progress = dampedDragAnimation.pressProgress
                                Highlight.Ambient.copy(alpha = 0.35f + 0.65f * progress)
                            },
                            innerShadow = {
                                val progress = dampedDragAnimation.pressProgress
                                if (progress > 0f) {
                                    InnerShadow(radius = 4f.dp * progress, alpha = progress)
                                } else {
                                    null
                                }
                            }
                        )
                    } else {
                        Modifier.glassHighlight(thumbShape, look.highlight, 0.75.dp)
                    }
                )
                .border(
                    width = 0.8.dp,
                    color = look.accent.copy(alpha = if (look.isDark) 0.62f else 0.44f),
                    shape = thumbShape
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
    backdrop: GlassBackdrop? = null,
    focusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val haptic = LocalHapticFeedback.current
    val isTv = LocalIsTv.current
    val capsule = CircleShape
    val accent = tint ?: look.accent
    val bgOverride = if (prominent) accent.copy(alpha = 0.24f) else null
    val wall = backdrop ?: LocalGlassChrome.current?.wall
    val animationScope = rememberCoroutineScope()
    val interactiveHighlight = remember(animationScope) {
        InteractiveHighlight(animationScope = animationScope)
    }

    val useLiquid = !look.reduced && isGlassRenderEffectSupported() && wall != null && !isTv

    if (useLiquid) {
        Row(
            modifier = modifier
                .defaultMinSize(minHeight = 48.dp)
                .drawBackdrop(
                    backdrop = wall,
                    shape = { capsule },
                    effects = {
                        val lensParams = GlassLensPresets.forMaterial(look.prefs.material)
                        val progress = interactiveHighlight.pressProgress
                        vibrancy()
                        blur(if (prominent) lensParams.blurRadius.toPx() * 0.65f else 4f.dp.toPx())
                        if (isGlassLensSupported()) {
                            val minSide = size.minDimension.coerceAtLeast(1f)
                            val scale = if (prominent) 1f else 0.62f
                            lens(
                                refractionHeight = lensParams.lensHeightPx(minSide, progress) * scale,
                                refractionAmount = lensParams.lensAmountPx(minSide, progress) * scale,
                                chromaticAberration = lensParams.dispersion > 0.01f
                            )
                        }
                    },
                    layerBlock = if (enabled) {
                        {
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
                        }
                    } else null,
                    onDrawSurface = {
                        if (bgOverride != null) {
                            drawRect(bgOverride)
                        } else if (tint != null && tint.isSpecified) {
                            drawRect(tint, blendMode = BlendMode.Hue)
                            drawRect(tint.copy(alpha = 0.28f))
                        }
                        drawRect(look.pillSurface.copy(alpha = (look.pillSurface.alpha * 0.80f).coerceIn(0.34f, 0.76f)))
                        drawRect(
                            Brush.verticalGradient(
                                0f to Color.White.copy(alpha = if (look.isDark) 0.14f else 0.28f),
                                0.5f to Color.Transparent
                            )
                        )
                    }
                )
                .glassHighlight(capsule, look.highlight.copy(alpha = 0.80f), 0.9.dp)
                .mornyeGlassRim(shape = capsule, isDark = look.isDark, strokeWidth = 0.9.dp)
                .clickable(
                    interactionSource = null,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onClick()
                    }
                )
                .then(
                    if (enabled) {
                        Modifier
                            .then(interactiveHighlight.modifier)
                            .then(interactiveHighlight.gestureModifier)
                    } else Modifier
                )
                .graphicsLayer { alpha = if (enabled) 1f else 0.45f }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (prominent) accent else look.textPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = look.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    } else {
        val source = remember { MutableInteractionSource() }
        Row(
            modifier = modifier
                .glassPress(source, scale = 1.06f)
                .defaultMinSize(minHeight = 48.dp)
                .liquidGlass(shape = capsule, elevated = prominent, tintOverride = bgOverride, backdrop = backdrop)
                .tvFocusable(
                    shape = capsule,
                    scaleOnFocus = 1.05f,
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
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (prominent) accent else look.textPrimary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = look.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun GlassBadge(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    showDot: Boolean = false
) {
    val look = LocalGlassLook.current
    val capsule = CircleShape
    Surface(
        modifier = modifier.glassHighlight(capsule, look.highlight.copy(alpha = 0.45f), 0.6.dp),
        shape = capsule,
        color = color.copy(alpha = if (look.isDark) 0.18f else 0.14f),
        border = BorderStroke(0.65.dp, color.copy(alpha = if (look.isDark) 0.36f else 0.28f))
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
        CompositionLocalProvider(
            LocalGlassChrome provides null,
            LocalLastTvFocusRequester provides dialogFocusState
        ) {
            AnimatedVisibility(
                visible = visible,
                enter = fadeIn(tween(200)) + scaleIn(
                    initialScale = 0.93f,
                    animationSpec = spring(dampingRatio = 0.6f, stiffness = 380f)
                ),
                exit = fadeOut(tween(150)) + scaleOut(targetScale = 0.95f)
            ) {
                GlassCard(
                    cornerRadius = 28.dp,
                    elevated = true,
                    tintOverride = look.sheet,
                    backdrop = null,
                    modifier = modifier
                        .padding(horizontal = if (isTv) 32.dp else 20.dp, vertical = 24.dp)
                        .widthIn(max = if (isTv) 680.dp else 520.dp)
                        .then(if (isTv) Modifier.heightIn(max = 480.dp) else Modifier)
                        .fillMaxWidth()
                        .then(if (isTv) Modifier.focusGroup() else Modifier)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp)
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
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(look.accent.copy(alpha = 0.16f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            tint = look.accent,
                                            modifier = Modifier.size(19.dp)
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(10.dp))
                                }
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = look.textPrimary,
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
        CompositionLocalProvider(
            LocalGlassChrome provides null,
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
                        animationSpec = spring(dampingRatio = 0.6f, stiffness = 380f)
                    ) + fadeIn(tween(180)),
                    exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut(tween(140))
                ) {
                    val sheetShape = if (isTv) {
                        RoundedCornerShape(28.dp)
                    } else {
                        RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)
                    }
                    Box(
                        modifier = modifier
                            .then(if (isTv) Modifier.padding(horizontal = 32.dp, vertical = 20.dp) else Modifier)
                            .widthIn(max = if (isTv) 720.dp else 600.dp)
                            .fillMaxWidth()
                            .heightIn(max = if (isTv) 470.dp else 680.dp)
                            .liquidGlass(shape = sheetShape, elevated = true, tintOverride = look.sheet, backdrop = null)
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
                                        .background(look.textMuted.copy(alpha = 0.55f))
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
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(look.accent.copy(alpha = 0.16f)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = icon,
                                                contentDescription = null,
                                                tint = look.accent,
                                                modifier = Modifier.size(19.dp)
                                            )
                                        }
                                        Spacer(modifier = Modifier.width(10.dp))
                                    }
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = look.textPrimary,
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
    val look = LocalGlassLook.current
    val shape = CircleShape
    val bgBrush = if (selected) {
        Brush.horizontalGradient(
            colors = listOf(
                look.accent.copy(alpha = if (look.isDark) 0.36f else 0.24f),
                look.secondaryAccent.copy(alpha = if (look.isDark) 0.26f else 0.18f)
            )
        )
    } else {
        Brush.horizontalGradient(colors = listOf(look.fill2, look.fill2))
    }
    Row(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .defaultMinSize(minHeight = 38.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(shape)
            .background(bgBrush)
            .border(
                width = if (selected) 1.25.dp else 0.8.dp,
                color = if (selected) look.accent.copy(alpha = 0.82f) else look.separator,
                shape = shape
            )
            .then(
                if (enabled) {
                    Modifier.tvFocusable(shape = shape, scaleOnFocus = 1.05f, onClick = onClick)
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
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) look.textPrimary else look.textSecondary,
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
    Row(
        modifier = modifier
            .widthIn(max = 460.dp)
            .padding(horizontal = 16.dp)
            .novaGlass(
                shape = shape,
                backdrop = backdrop,
                elevated = true,
                tintOverride = if (look.isDark) Color(0xCC12151E) else Color(0xCCF4F7FC)
            )
            .border(0.85.dp, look.cardBorder, shape)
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


