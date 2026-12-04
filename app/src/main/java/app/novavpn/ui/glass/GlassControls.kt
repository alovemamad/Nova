package app.novavpn.ui.glass

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.FocusRequester
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.VpnState
import com.example.R
import kotlin.math.roundToInt

object ConnectControlPolicy {
    fun isBusyState(state: VpnState): Boolean =
        state == VpnState.CONNECTING ||
            state == VpnState.RECONNECTING ||
            state == VpnState.RECOVERING

    fun isControlEnabled(state: VpnState): Boolean = !isBusyState(state)

    fun isActiveVisual(state: VpnState): Boolean =
        state == VpnState.CONNECTED || state == VpnState.PAUSED || isBusyState(state)

    fun sliderThresholdPx(maxOffsetPx: Float): Float = (maxOffsetPx * 0.42f).coerceAtLeast(1f)

    fun shouldTriggerSlider(
        dragDeltaPx: Float,
        maxOffsetPx: Float,
        currentlyActive: Boolean
    ): Boolean {
        val threshold = sliderThresholdPx(maxOffsetPx)
        return if (!currentlyActive) {
            dragDeltaPx >= threshold
        } else {
            dragDeltaPx <= -threshold
        }
    }

    fun shouldTriggerSwitchSwipe(
        dragDeltaPx: Float,
        thresholdPx: Float,
        currentlyActive: Boolean
    ): Boolean = if (!currentlyActive) dragDeltaPx >= thresholdPx else dragDeltaPx <= -thresholdPx
}

@Composable
fun NovaConnectControl(
    controlType: GlassConnectControl,
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val haptic = LocalHapticFeedback.current
    val triggeredToggle = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        onToggle()
    }

    when (controlType) {
        GlassConnectControl.ORB -> NovaOrbControl(vpnState, triggeredToggle, modifier, focusRequester)
        GlassConnectControl.ZED_GLASS -> NovaZedGlassControl(vpnState, triggeredToggle, modifier, focusRequester)
        GlassConnectControl.BUTTON -> NovaPillButtonControl(vpnState, triggeredToggle, modifier, focusRequester)
        GlassConnectControl.SWITCH -> NovaSwitchControl(vpnState, triggeredToggle, modifier, focusRequester)
        GlassConnectControl.SLIDER -> NovaSlideControl(vpnState, triggeredToggle, modifier, focusRequester)
    }
}

@Composable
private fun NovaOrbControl(
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = vpnState == VpnState.CONNECTING || vpnState == VpnState.RECONNECTING || vpnState == VpnState.RECOVERING
    val isError = vpnState == VpnState.ERROR
    val isPaused = vpnState == VpnState.PAUSED
    val animateMotion = (isConnected || isBusy) && isResumed

    val ringColor by animateColorAsState(
        targetValue = when {
            isConnected -> look.accent
            isBusy -> look.secondaryAccent
            isPaused -> look.warning
            isError -> look.danger
            else -> look.cardBorder
        },
        animationSpec = tween(420),
        label = "orb_color"
    )

    val pulse: Float
    val sweep: Float
    if (animateMotion) {
        val inf = rememberInfiniteTransition(label = "orb_pulse")
        val animPulse by inf.animateFloat(
            initialValue = 1f,
            targetValue = 1.12f,
            animationSpec = infiniteRepeatable(
                animation = tween(if (isBusy) 900 else 2200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulse"
        )
        val animSweep by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(if (isBusy) 1500 else 5000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sweep"
        )
        pulse = animPulse
        sweep = animSweep
    } else {
        pulse = 1f
        sweep = 0f
    }

    val btnScale by animateFloatAsState(
        targetValue = if (isConnected) 1.03f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMediumLow),
        label = "scale"
    )

    val source = remember { MutableInteractionSource() }
    val desc = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    Box(
        modifier = modifier
            .size(216.dp)
            .semantics { contentDescription = desc }
            .testTag("connect_orb_button"),
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = pulse
                    scaleY = pulse
                }
        ) {
            val r = size.minDimension / 2f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(ringColor.copy(alpha = 0.30f), Color.Transparent),
                    center = center,
                    radius = r
                ),
                radius = r
            )
            if (isBusy || isConnected) {
                drawArc(
                    brush = Brush.sweepGradient(
                        colors = listOf(
                            Color.Transparent,
                            look.accent.copy(alpha = 0.90f),
                            look.secondaryAccent.copy(alpha = 0.90f),
                            Color.Transparent
                        )
                    ),
                    startAngle = sweep,
                    sweepAngle = 220f,
                    useCenter = false,
                    style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        Box(
            modifier = Modifier
                .size(154.dp)
                .glassPress(source, scale = 0.93f)
                .graphicsLayer {
                    scaleX = btnScale
                    scaleY = btnScale
                }
                .liquidGlass(shape = CircleShape, elevated = true, backdrop = wallBackdrop)
                .tvFocusable(
                    shape = CircleShape,
                    scaleOnFocus = 1.06f,
                    interactionSource = source,
                    indication = null,
                    role = Role.Button,
                    focusRequester = focusRequester,
                    onClick = onToggle
                ),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = when {
                        isPaused -> GlassIcons.Pause
                        isConnected -> GlassIcons.Shield
                        else -> GlassIcons.Power
                    },
                    contentDescription = null,
                    tint = when {
                        isConnected -> look.accent
                        isBusy -> look.secondaryAccent
                        isPaused -> look.warning
                        isError -> look.danger
                        else -> look.textPrimary
                    },
                    modifier = Modifier.size(46.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(
                        when {
                            isConnected -> R.string.ctrl_active
                            isBusy -> R.string.ctrl_linking
                            isPaused -> R.string.ctrl_paused
                            isError -> R.string.ctrl_retry
                            else -> R.string.ctrl_connect
                        }
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary
                )
            }
        }
    }
}

@Composable
private fun NovaZedGlassControl(
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = vpnState == VpnState.CONNECTING || vpnState == VpnState.RECONNECTING || vpnState == VpnState.RECOVERING
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val animateMotion = (isConnected || isBusy) && isResumed
    val shape = RoundedCornerShape(46.dp)

    val glowColor by animateColorAsState(
        targetValue = when {
            isConnected -> look.accent
            isBusy -> look.secondaryAccent
            isPaused -> look.warning
            isError -> look.danger
            else -> Color.Transparent
        },
        animationSpec = tween(420),
        label = "zed_glow"
    )

    val shinePhase: Float
    val breathe: Float
    if (animateMotion) {
        val inf = rememberInfiniteTransition(label = "zed_motion")
        val animShine by inf.animateFloat(
            initialValue = -0.35f,
            targetValue = 1.35f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (isBusy) 1300 else 3200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "zed_shine"
        )
        val animBreathe by inf.animateFloat(
            initialValue = 0.72f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "zed_breathe"
        )
        shinePhase = animShine
        breathe = animBreathe
    } else {
        shinePhase = -0.35f
        breathe = 0.85f
    }

    val source = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .size(216.dp)
            .glassPress(source, scale = 0.94f)
            .testTag("connect_zed_button"),
        contentAlignment = Alignment.Center
    ) {
        if (glowColor.alpha > 0f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val r = size.minDimension / 2f
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to glowColor.copy(alpha = 0.48f * breathe),
                        0.55f to look.secondaryAccent.copy(alpha = 0.22f * breathe),
                        1f to Color.Transparent,
                        center = center,
                        radius = r
                    ),
                    radius = r
                )
            }
        }

        Box(
            modifier = Modifier
                .size(182.dp)
                .liquidGlass(
                    shape = shape,
                    elevated = true,
                    tintOverride = if (isConnected) look.accent.copy(alpha = 0.18f) else null,
                    backdrop = wallBackdrop
                )
                .tvFocusable(
                    shape = shape,
                    scaleOnFocus = 1.06f,
                    interactionSource = source,
                    indication = null,
                    role = Role.Button,
                    focusRequester = focusRequester,
                    onClick = onToggle
                ),
            contentAlignment = Alignment.Center
        ) {
            if (animateMotion) {
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(shape)
                ) {
                    val cx = size.width * shinePhase
                    drawRect(
                        brush = Brush.linearGradient(
                            0f to Color.Transparent,
                            0.42f to Color.Transparent,
                            0.5f to Color.White.copy(alpha = if (isBusy) 0.34f else 0.16f),
                            0.58f to Color.Transparent,
                            1f to Color.Transparent,
                            start = Offset(cx - size.width * 0.4f, 0f),
                            end = Offset(cx + size.width * 0.4f, size.height)
                        )
                    )
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = when {
                        isPaused -> GlassIcons.Pause
                        isConnected -> GlassIcons.Shield
                        else -> GlassIcons.Sparkles
                    },
                    contentDescription = stringResource(R.string.ctrl_toggle_vpn),
                    tint = when {
                        isConnected -> look.accent
                        isBusy -> look.secondaryAccent
                        isPaused -> look.warning
                        isError -> look.danger
                        else -> look.textPrimary
                    },
                    modifier = Modifier.size(48.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(
                        when {
                            isConnected -> R.string.ctrl_protected
                            isBusy -> R.string.ctrl_linking
                            isPaused -> R.string.ctrl_paused
                            isError -> R.string.ctrl_retry
                            else -> R.string.ctrl_tap_shield
                        }
                    ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = look.textPrimary
                )
            }
        }
    }
}

@Composable
private fun NovaPillButtonControl(
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val isConnected = vpnState == VpnState.CONNECTED
    val source = remember { MutableInteractionSource() }
    val bg = if (isConnected) look.accent.copy(alpha = 0.24f) else look.secondaryAccent.copy(alpha = 0.22f)
    val pillShape = RoundedCornerShape(32.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .glassPress(source, scale = 0.97f)
            .liquidGlass(shape = pillShape, elevated = true, tintOverride = bg, backdrop = wallBackdrop)
            .tvFocusable(
                shape = pillShape,
                scaleOnFocus = 1.04f,
                interactionSource = source,
                indication = null,
                role = Role.Button,
                focusRequester = focusRequester,
                onClick = onToggle
            )
            .testTag("connect_pill_button"),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = GlassIcons.Bolt,
                contentDescription = null,
                tint = if (isConnected) look.accent else look.textPrimary
            )
            Text(
                text = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = look.textPrimary
            )
        }
    }
}

@Composable
fun NovaSwitchControl(
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val isTv = LocalIsTv.current
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val density = LocalDensity.current
    val enabled = ConnectControlPolicy.isControlEnabled(vpnState)
    val isActive = ConnectControlPolicy.isActiveVisual(vpnState)
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val source = remember { MutableInteractionSource() }
    val startPx = with(density) { 8.dp.toPx() }
    val endPx = with(density) { 82.dp.toPx() }
    val swipeThresholdPx = with(density) { 24.dp.toPx() }
    var dragX by remember { mutableFloatStateOf(0f) }

    val targetX = ((if (isActive) endPx else startPx) + dragX).coerceIn(startPx, endPx)
    val thumbX by animateFloatAsState(
        targetValue = targetX,
        animationSpec = spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow),
        label = "switch_thumb"
    )
    val switchShape = RoundedCornerShape(37.dp)
    val desc = stringResource(if (isActive) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    Box(
        modifier = modifier
            .width(148.dp)
            .height(74.dp)
            .clip(switchShape)
            .glassPress(source, scale = 0.95f)
            .liquidGlass(
                shape = switchShape,
                elevated = true,
                tintOverride = when {
                    isPaused -> look.warning.copy(alpha = 0.22f)
                    isActive -> look.accent.copy(alpha = 0.25f)
                    isError -> look.danger.copy(alpha = 0.16f)
                    else -> null
                },
                backdrop = wallBackdrop
            )
            .then(
                if (!isTv && enabled) {
                    Modifier.pointerInput(enabled, isActive, swipeThresholdPx) {
                        detectHorizontalDragGestures(
                            onDragEnd = {
                                if (ConnectControlPolicy.shouldTriggerSwitchSwipe(dragX, swipeThresholdPx, isActive)) {
                                    onToggle()
                                }
                                dragX = 0f
                            },
                            onDragCancel = { dragX = 0f },
                            onHorizontalDrag = { change, delta ->
                                change.consume()
                                dragX = (dragX + delta).coerceIn(-(endPx - startPx), (endPx - startPx))
                            }
                        )
                    }
                } else {
                    Modifier
                }
            )
            .tvFocusable(
                shape = switchShape,
                scaleOnFocus = 1.06f,
                enabled = enabled,
                interactionSource = source,
                indication = null,
                role = Role.Switch,
                focusRequester = focusRequester,
                onClick = onToggle
            )
            .semantics { contentDescription = desc }
            .testTag("connect_switch_button"),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbX.roundToInt(), 0) }
                .size(58.dp)
                .clip(CircleShape)
                .background(
                    when {
                        !enabled -> look.secondaryAccent.copy(alpha = 0.85f)
                        isPaused -> look.warning
                        isActive -> look.accent
                        isError -> look.danger
                        else -> look.textSecondary.copy(alpha = 0.78f)
                    }
                )
                .glassHighlight(CircleShape, Color.White.copy(alpha = 0.55f), 0.8.dp)
                .testTag("connect_switch_thumb"),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = GlassIcons.Power,
                contentDescription = stringResource(R.string.ctrl_toggle_vpn),
                tint = Color(0xFF041412)
            )
        }
    }
}

@Composable
fun NovaSlideControl(
    vpnState: VpnState,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val isTv = LocalIsTv.current
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val enabled = ConnectControlPolicy.isControlEnabled(vpnState)
    val isActive = ConnectControlPolicy.isActiveVisual(vpnState)
    val isBusy = ConnectControlPolicy.isBusyState(vpnState)
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val density = LocalDensity.current
    var dragX by remember(vpnState) { mutableFloatStateOf(0f) }
    val animatedDragX by animateFloatAsState(
        targetValue = dragX,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "slider_snap"
    )
    val slideShape = RoundedCornerShape(32.dp)
    val desc = stringResource(if (isActive) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .clip(slideShape)
            .liquidGlass(shape = slideShape, elevated = true, backdrop = wallBackdrop)
            .then(
                if (isTv) {
                    Modifier.tvFocusable(
                        shape = slideShape,
                        scaleOnFocus = 1.04f,
                        enabled = enabled,
                        role = Role.Button,
                        focusRequester = focusRequester,
                        onClick = onToggle
                    )
                } else {
                    Modifier
                }
            )
            .semantics { contentDescription = desc }
            .testTag("connect_slide_button")
    ) {
        val maxOffsetPx = with(density) { (maxWidth - 64.dp).toPx().coerceAtLeast(1f) }
        val baseOffset = if (isActive) maxOffsetPx else 0f
        val currentOffset = (baseOffset + animatedDragX).coerceIn(0f, maxOffsetPx)

        // Whole-track horizontal drag detector anchored to the stationary track so the thumb
        // can animate/offset cleanly without losing pointer capture inside LazyColumn.
        val trackGestureMod = if (!isTv && enabled) {
            Modifier.pointerInput(enabled, isActive, maxOffsetPx) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        if (ConnectControlPolicy.shouldTriggerSlider(dragX, maxOffsetPx, isActive)) {
                            onToggle()
                        }
                        dragX = 0f
                    },
                    onDragCancel = { dragX = 0f },
                    onHorizontalDrag = { change, delta ->
                        change.consume()
                        dragX = (dragX + delta).coerceIn(-maxOffsetPx, maxOffsetPx)
                    }
                )
            }
        } else {
            Modifier
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(trackGestureMod)
        ) {
            Text(
                text = stringResource(
                    when {
                        isBusy -> R.string.ctrl_linking
                        isTv && isActive -> R.string.ctrl_press_to_disconnect
                        isTv -> R.string.ctrl_press_to_toggle
                        isActive -> R.string.slide_to_disconnect
                        else -> R.string.slide_to_connect
                    }
                ),
                style = MaterialTheme.typography.titleMedium,
                color = look.textSecondary,
                modifier = Modifier.align(Alignment.Center)
            )

            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .offset { IntOffset(currentOffset.roundToInt(), 0) }
                    .padding(4.dp)
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            isBusy -> look.secondaryAccent
                            isPaused -> look.warning
                            isActive -> look.danger
                            isError -> look.danger
                            else -> look.accent
                        }
                    )
                    .glassHighlight(CircleShape, Color.White.copy(alpha = 0.55f), 0.8.dp)
                    .testTag("connect_slide_thumb"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.Power,
                    contentDescription = stringResource(R.string.ctrl_slide_desc),
                    tint = Color(0xFF041412)
                )
            }
        }
    }
}

@Composable
fun SpeedSparkline(
    samples: List<Pair<Long, Long>>,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val downPath = remember { Path() }
    val upPath = remember { Path() }
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
    ) {
        if (samples.size < 2) return@Canvas
        val maxVal = samples.maxOf { maxOf(it.first, it.second) }.coerceAtLeast(1024L).toFloat()
        val stepX = size.width / (samples.size - 1).coerceAtLeast(1)

        downPath.reset()
        upPath.reset()
        samples.forEachIndexed { idx, (down, up) ->
            val x = idx * stepX
            val yDown = size.height - (down / maxVal) * (size.height * 0.85f) - 4f
            val yUp = size.height - (up / maxVal) * (size.height * 0.85f) - 4f
            if (idx == 0) {
                downPath.moveTo(x, yDown)
                upPath.moveTo(x, yUp)
            } else {
                downPath.lineTo(x, yDown)
                upPath.lineTo(x, yUp)
            }
        }
        drawPath(
            path = upPath,
            color = look.secondaryAccent.copy(alpha = 0.75f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
        drawPath(
            path = downPath,
            color = look.accent,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}
