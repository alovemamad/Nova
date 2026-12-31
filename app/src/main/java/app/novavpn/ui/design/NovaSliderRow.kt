// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_row.dart
package app.novavpn.ui.design

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassPerfGate
import app.novavpn.ui.glass.GlassSurfaceRole
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.MornyeMotion
import app.novavpn.ui.glass.applyGlassSpec
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.resolveGlassSpec
import kotlin.math.roundToInt

/**
 * Mornye slider row with two-ended [startLabel]/[endLabel] captions, live value pill,
 * and translucent Liquid Glass slider driven by [GlassSurfaceRole.CONTROL].
 */
@Composable
fun NovaSliderRow(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    startLabel: String,
    endLabel: String,
    modifier: Modifier = Modifier,
    valueLabel: String? = null,
    steps: Int = 0,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    sliderTestTag: String? = null
) {
    val palette = NovaPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
        verticalArrangement = Arrangement.spacedBy(4.dp)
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
                        modifier = Modifier.size(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconTint ?: palette.accent,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!desc.isNullOrBlank()) {
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (!valueLabel.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(NovaTokens.gapSm))
                GlassBadge(text = valueLabel, color = palette.accent)
            }
        }
        GlassControlSlider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (sliderTestTag != null) Modifier.testTag(sliderTestTag) else Modifier)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = startLabel,
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted
            )
            Text(
                text = endLabel,
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted
            )
        }
    }
}

@Composable
private fun GlassControlSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    modifier: Modifier = Modifier
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reduceMotion = remember(context, look.prefs.motionHighlights) {
        !look.prefs.motionHighlights || GlassPerfGate.snapshotDeviceSignals(context).reduceAnimations
    }
    val controlSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CONTROL,
        isActive = true,
        accentColor = palette.accent,
        backdropAvailable = false
    )

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-4f)
    val rawFraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    var dragging by remember { mutableStateOf(false) }

    fun snapFraction(fraction: Float): Float {
        val clamped = fraction.coerceIn(0f, 1f)
        if (steps <= 0) return clamped
        val totalIntervals = steps + 1
        return (clamped * totalIntervals).roundToInt().toFloat() / totalIntervals.toFloat()
    }

    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)
    val thumbScale by animateFloatAsState(
        targetValue = if (!reduceMotion && dragging) 1.16f else 1f,
        animationSpec = if (reduceMotion) snap() else MornyeMotion.glassPress(),
        label = "glass_slider_thumb_scale"
    )

    BoxWithConstraints(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .progressSemantics(value = value, valueRange = valueRange, steps = steps)
            .semantics {
                setProgress { target ->
                    val newVal = valueRange.start + snapFraction((target - valueRange.start) / span) * span
                    currentOnValueChange(newVal.coerceIn(valueRange.start, valueRange.endInclusive))
                    true
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        val thumbSize = 24.dp
        val availableWidth = maxWidth
        val thumbPx = with(density) { thumbSize.toPx() }
        val totalPx = with(density) { availableWidth.toPx() }
        val usablePx = (totalPx - thumbPx).coerceAtLeast(1f)

        val gestureMod = Modifier
            .pointerInput(usablePx, thumbPx, isRtl, steps, valueRange) {
                detectTapGestures { offset ->
                    val raw = ((offset.x - thumbPx / 2f) / usablePx).coerceIn(0f, 1f)
                    val directed = if (isRtl) 1f - raw else raw
                    val snapped = snapFraction(directed)
                    val nextVal = (valueRange.start + snapped * span).coerceIn(valueRange.start, valueRange.endInclusive)
                    if (nextVal != currentValue) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        currentOnValueChange(nextVal)
                    }
                }
            }
            .pointerInput(usablePx, thumbPx, isRtl, steps, valueRange) {
                detectHorizontalDragGestures(
                    onDragStart = { startOffset ->
                        dragging = true
                        val raw = ((startOffset.x - thumbPx / 2f) / usablePx).coerceIn(0f, 1f)
                        val directed = if (isRtl) 1f - raw else raw
                        val snapped = snapFraction(directed)
                        val nextVal = (valueRange.start + snapped * span).coerceIn(valueRange.start, valueRange.endInclusive)
                        currentOnValueChange(nextVal)
                    },
                    onDragEnd = { dragging = false },
                    onDragCancel = { dragging = false },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val raw = ((change.position.x - thumbPx / 2f) / usablePx).coerceIn(0f, 1f)
                        val directed = if (isRtl) 1f - raw else raw
                        val snapped = snapFraction(directed)
                        val nextVal = (valueRange.start + snapped * span).coerceIn(valueRange.start, valueRange.endInclusive)
                        if (nextVal != currentValue) {
                            currentOnValueChange(nextVal)
                        }
                    }
                )
            }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .then(gestureMod),
            contentAlignment = Alignment.CenterStart
        ) {
            // Inactive translucent glass track
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(palette.elevated.copy(alpha = 0.85f), CircleShape)
                    .border(NovaTokens.hairlineWidth, look.cardBorder.copy(alpha = 0.55f), CircleShape)
            )
            // Active filled track segment
            val fillWidth = (thumbSize / 2) + (availableWidth - thumbSize) * rawFraction
            Box(
                modifier = Modifier
                    .width(fillWidth)
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.horizontalGradient(
                            0f to palette.accent.copy(alpha = 0.80f),
                            1f to palette.accent
                        ),
                        CircleShape
                    )
                    .glassHighlight(CircleShape, Color.White.copy(alpha = 0.45f), 0.75.dp)
            )
            // Liquid Glass thumb
            val offsetX = usablePx * rawFraction
            Box(
                modifier = Modifier
                    .offset {
                        val signedX = if (isRtl) -offsetX else offsetX
                        IntOffset(signedX.roundToInt(), 0)
                    }
                    .size(thumbSize)
                    .graphicsLayer {
                        scaleX = thumbScale
                        scaleY = thumbScale
                    }
                    .applyGlassSpec(
                        spec = controlSpec,
                        shape = CircleShape,
                        backdrop = null,
                        elevated = true,
                        tintOverride = Color.White.copy(alpha = if (look.isDark) 0.92f else 0.96f)
                    )
            )
        }
    }
}
