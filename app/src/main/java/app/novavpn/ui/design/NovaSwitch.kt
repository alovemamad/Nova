package app.novavpn.ui.design

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp as lerpFloat
import app.novavpn.ui.glass.GlassSurfaceRole
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.NovaLiquidSwitchThumb
import app.novavpn.ui.glass.NovaMotion
import app.novavpn.ui.glass.isGlassRenderEffectSupported
import app.novavpn.ui.glass.resolveGlassSpec

/**
 * Unified Nova liquid-glass toggle switch (Round 28 V3 / P5).
 * - Track: 52×32dp, no extra border/outline. Off = white 0.16 (dark) / black 0.12 (light); On = full accent.
 * - Thumb: white liquid-glass disc (26dp) with soft shadow & rim, horizontal pinch on press, draggable, RTL-safe.
 * - Motion: `NovaMotion.glassMorphSpec()` spring; haptic on toggle; disabled alpha 0.38.
 */
@Composable
fun NovaSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    interactionSource: MutableInteractionSource? = null
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val currentChecked by rememberUpdatedState(checked)
    val currentOnChange by rememberUpdatedState(onCheckedChange)

    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()

    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(if (checked) 1f else 0f) }

    val trackWidth = 52.dp
    val trackHeight = 32.dp
    val thumbSize = 26.dp
    val trackPad = 3.dp
    val travelPx = with(density) { (trackWidth - thumbSize - trackPad * 2).toPx() }.coerceAtLeast(1f)

    val targetFraction = if (dragging) dragFraction else if (checked) 1f else 0f
    val animFraction by animateFloatAsState(
        targetValue = targetFraction,
        animationSpec = if (dragging || look.reduced) snap() else NovaMotion.glassMorphSpec(),
        label = "nova_switch_fraction"
    )
    val heldProgress by animateFloatAsState(
        targetValue = if ((pressed || dragging) && enabled) 1f else 0f,
        animationSpec = if (look.reduced) snap() else NovaMotion.glassPressSpec(),
        label = "nova_switch_held"
    )

    val offTrack = if (palette.isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.12f)
    val onTrack = palette.accent
    val trackTarget = lerp(offTrack, onTrack, animFraction.coerceIn(0f, 1f))
    val trackColor by animateColorAsState(
        targetValue = if (dragging) trackTarget else if (checked) onTrack else offTrack,
        animationSpec = if (dragging || look.reduced) snap() else NovaMotion.glassMorphSpec(),
        label = "nova_switch_track"
    )

    val interactive = enabled && onCheckedChange != null
    val touchModifier = if (onCheckedChange != null) {
        Modifier
            .minimumInteractiveComponentSize()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = source,
                indication = null,
                onValueChange = { next ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(next)
                }
            )
    } else {
        Modifier
    }

    val dragModifier = if (interactive && !isTv) {
        Modifier.pointerInput(isRtl, travelPx) {
            detectHorizontalDragGestures(
                onDragStart = {
                    dragging = true
                    dragFraction = if (currentChecked) 1f else 0f
                },
                onDragCancel = {
                    dragging = false
                },
                onDragEnd = {
                    val commitChecked = dragFraction >= 0.5f
                    dragging = false
                    if (commitChecked != currentChecked) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentOnChange?.invoke(commitChecked)
                    }
                },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    val delta = (dragAmount / travelPx) * if (isRtl) -1f else 1f
                    dragFraction = (dragFraction + delta).coerceIn(0f, 1f)
                }
            )
        }
    } else {
        Modifier
    }

    val wall = LocalGlassChrome.current?.wall
    val useLiquidThumb = !look.reduced && !isTv && wall != null && isGlassRenderEffectSupported()
    val controlSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CONTROL,
        isActive = checked,
        accentColor = onTrack,
        backdropAvailable = useLiquidThumb
    )

    Box(
        modifier = modifier
            .then(touchModifier)
            .then(dragModifier)
            .graphicsLayer { alpha = if (enabled) 1f else 0.38f }
            .width(trackWidth)
            .height(trackHeight)
            .clip(CircleShape)
            .background(trackColor, CircleShape)
            .padding(trackPad),
        contentAlignment = Alignment.CenterStart
    ) {
        val signedOffsetPx = if (isRtl) -animFraction * travelPx else animFraction * travelPx
        val pinchScaleX = lerpFloat(1f, 1.18f, heldProgress)
        val pinchScaleY = lerpFloat(1f, 0.94f, heldProgress)

        if (useLiquidThumb) {
            NovaLiquidSwitchThumb(
                thumbBackdrop = wall,
                controlSpec = controlSpec,
                heldProgress = heldProgress,
                scaleXValue = pinchScaleX,
                scaleYValue = pinchScaleY,
                velocityValue = 0f,
                reduceMotion = look.reduced,
                tintColor = Color.White,
                modifier = Modifier
                    .graphicsLayer { translationX = signedOffsetPx }
                    .size(thumbSize)
            )
        } else {
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        translationX = signedOffsetPx
                        scaleX = pinchScaleX
                        scaleY = pinchScaleY
                    }
                    .size(thumbSize)
                    .shadow(
                        elevation = 4.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.16f),
                        spotColor = Color.Black.copy(alpha = 0.18f)
                    )
                    .clip(CircleShape)
                    .background(Color.White, CircleShape)
                    .border(
                        width = 0.5.dp,
                        color = if (palette.isDark) Color.White.copy(alpha = 0.55f) else Color.Black.copy(alpha = 0.08f),
                        shape = CircleShape
                    )
            )
        }
    }
}
