package app.novavpn.ui.glass

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTokens
import com.example.R

object ConnectControlPolicy {
    fun isBusyState(state: VpnState): Boolean =
        state == VpnState.CONNECTING ||
            state == VpnState.VALIDATING ||
            state == VpnState.RECONNECTING ||
            state == VpnState.RECOVERING ||
            state == VpnState.DISCONNECTING

    fun isControlEnabled(state: VpnState): Boolean = !isBusyState(state)

    fun isActiveVisual(state: VpnState): Boolean =
        state == VpnState.CONNECTED ||
            state == VpnState.DEGRADED ||
            state == VpnState.PAUSED ||
            isBusyState(state)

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
    val palette = NovaPalette.current
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = ConnectControlPolicy.isBusyState(vpnState)
    val isError = vpnState == VpnState.ERROR
    val isPaused = vpnState == VpnState.PAUSED
    val animateSweep = isBusy && isResumed

    val stateAccent by animateColorAsState(
        targetValue = when {
            isConnected -> palette.green
            isBusy -> palette.blue
            isPaused -> palette.orange
            isError -> palette.red
            else -> palette.accent
        },
        animationSpec = tween(250),
        label = "orb_accent"
    )
    val orbFill by animateColorAsState(
        targetValue = when {
            isConnected -> palette.green.copy(alpha = if (palette.isDark) 0.18f else 0.12f)
            isBusy -> palette.blue.copy(alpha = if (palette.isDark) 0.16f else 0.10f)
            isPaused -> palette.orange.copy(alpha = if (palette.isDark) 0.18f else 0.12f)
            isError -> palette.red.copy(alpha = if (palette.isDark) 0.18f else 0.12f)
            else -> palette.elevated
        },
        animationSpec = tween(250),
        label = "orb_fill"
    )
    val ringBorder by animateColorAsState(
        targetValue = if (isConnected || isBusy || isPaused || isError) stateAccent else palette.divider,
        animationSpec = tween(250),
        label = "orb_ring_border"
    )

    val sweep: Float = if (animateSweep) {
        val inf = rememberInfiniteTransition(label = "orb_busy")
        val animSweep by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(1300, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sweep"
        )
        animSweep
    } else 0f

    val btnScale by animateFloatAsState(
        targetValue = if (isConnected) 1.02f else 1f,
        animationSpec = MornyeMotion.glassMorph(),
        label = "orb_scale"
    )

    val source = remember { MutableInteractionSource() }
    val desc = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    val wall = LocalGlassChrome.current?.wall
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.BUTTON,
        isActive = isConnected || isBusy || isPaused || isError,
        accentColor = stateAccent,
        backdropAvailable = wall != null
    )

    Box(
        modifier = modifier
            .size(180.dp)
            .semantics { contentDescription = desc }
            .testTag("connect_orb_button"),
        contentAlignment = Alignment.Center
    ) {
        if (isBusy) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val inset = 6.dp.toPx()
                drawArc(
                    color = stateAccent,
                    startAngle = sweep,
                    sweepAngle = 140f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2f, size.height - inset * 2f),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        Box(
            modifier = Modifier
                .size(152.dp)
                .glassPress(source, scale = 0.96f)
                .graphicsLayer {
                    scaleX = btnScale
                    scaleY = btnScale
                }
                .applyGlassSpec(
                    spec = buttonSpec,
                    shape = CircleShape,
                    backdrop = wall,
                    elevated = true,
                    tintOverride = orbFill
                )
                .border(
                    width = if (isConnected || isBusy || isPaused || isError) 1.5.dp else buttonSpec.rimWidth,
                    color = ringBorder,
                    shape = CircleShape
                )
                .tvFocusable(
                    shape = CircleShape,
                    scaleOnFocus = 1.05f,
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
                    tint = if (isConnected || isBusy || isPaused || isError) stateAccent else palette.accent,
                    modifier = Modifier.size(44.dp)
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
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary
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
    val palette = NovaPalette.current
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = ConnectControlPolicy.isBusyState(vpnState)
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val shape = RoundedCornerShape(36.dp)

    val stateAccent by animateColorAsState(
        targetValue = when {
            isConnected -> palette.green
            isBusy -> palette.blue
            isPaused -> palette.orange
            isError -> palette.red
            else -> palette.accent
        },
        animationSpec = tween(250),
        label = "zed_accent"
    )
    val cardFill by animateColorAsState(
        targetValue = when {
            isConnected -> palette.green.copy(alpha = if (palette.isDark) 0.16f else 0.10f)
            isBusy -> palette.blue.copy(alpha = if (palette.isDark) 0.14f else 0.08f)
            isPaused -> palette.orange.copy(alpha = if (palette.isDark) 0.16f else 0.10f)
            isError -> palette.red.copy(alpha = if (palette.isDark) 0.16f else 0.10f)
            else -> palette.elevated
        },
        animationSpec = tween(250),
        label = "zed_fill"
    )
    val traceAngle: Float = if (isBusy && isResumed) {
        val inf = rememberInfiniteTransition(label = "zed_busy")
        val anim by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart),
            label = "zed_trace"
        )
        anim
    } else 0f

    val scaleAnim by animateFloatAsState(
        targetValue = if (isConnected) 1.02f else 1f,
        animationSpec = MornyeMotion.glassMorph(),
        label = "zed_scale"
    )

    val source = remember { MutableInteractionSource() }
    val desc = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    val wall = LocalGlassChrome.current?.wall
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.BUTTON,
        isActive = isConnected || isBusy || isPaused || isError,
        accentColor = stateAccent,
        backdropAvailable = wall != null
    )

    Box(
        modifier = modifier
            .size(168.dp)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center
    ) {
        if (isBusy) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val inset = 2.dp.toPx()
                drawArc(
                    color = stateAccent,
                    startAngle = traceAngle,
                    sweepAngle = 150f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2f, size.height - inset * 2f),
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        Box(
            modifier = Modifier
                .size(152.dp)
                .glassPress(source, scale = 0.96f)
                .graphicsLayer {
                    scaleX = scaleAnim
                    scaleY = scaleAnim
                }
                .applyGlassSpec(
                    spec = buttonSpec,
                    shape = shape,
                    backdrop = wall,
                    elevated = true,
                    tintOverride = cardFill
                )
                .border(
                    width = if (isConnected || isBusy || isPaused || isError) 1.5.dp else buttonSpec.rimWidth,
                    color = if (isConnected || isBusy || isPaused || isError) stateAccent else palette.divider,
                    shape = shape
                )
                .tvFocusable(
                    shape = shape,
                    scaleOnFocus = 1.04f,
                    interactionSource = source,
                    indication = null,
                    role = Role.Button,
                    focusRequester = focusRequester,
                    onClick = onToggle
                )
                .testTag("connect_zed_button"),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(stateAccent.copy(alpha = if (palette.isDark) 0.22f else 0.14f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            isPaused -> GlassIcons.Pause
                            isConnected -> GlassIcons.Shield
                            else -> GlassIcons.Power
                        },
                        contentDescription = stringResource(R.string.ctrl_toggle_vpn),
                        tint = stateAccent,
                        modifier = Modifier.size(30.dp)
                    )
                }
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
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                    maxLines = 1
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
    val palette = NovaPalette.current
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = ConnectControlPolicy.isBusyState(vpnState)
    val pillShape = CircleShape
    val bgColor = when {
        isConnected -> palette.red.copy(alpha = if (palette.isDark) 0.20f else 0.12f)
        isBusy -> palette.elevated
        else -> palette.accent
    }
    val fgColor = when {
        isConnected -> palette.red
        isBusy -> palette.textPrimary
        else -> palette.onAccent
    }
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.BUTTON,
        isActive = isConnected || isBusy,
        accentColor = if (isConnected) palette.red else palette.accent,
        backdropAvailable = false
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(58.dp)
            .glassPress(source, scale = 0.97f)
            .applyGlassSpec(
                spec = buttonSpec,
                shape = pillShape,
                backdrop = null,
                elevated = true,
                tintOverride = bgColor
            )
            .tvFocusable(
                shape = pillShape,
                scaleOnFocus = 1.03f,
                interactionSource = source,
                indication = null,
                role = Role.Button,
                focusRequester = focusRequester,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggle()
                }
            )
            .testTag("connect_pill_button"),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = if (isConnected) GlassIcons.Power else GlassIcons.Bolt,
                contentDescription = null,
                tint = fgColor
            )
            Text(
                text = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = fgColor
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
    val palette = NovaPalette.current
    val density = LocalDensity.current
    val enabled = ConnectControlPolicy.isControlEnabled(vpnState)
    val isActive = ConnectControlPolicy.isActiveVisual(vpnState)
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val haptic = LocalHapticFeedback.current

    val startPx = with(density) { 8.dp.toPx() }
    val endPx = with(density) { 82.dp.toPx() }
    val travelPx = endPx - startPx
    val swipeThresholdPx = with(density) { 24.dp.toPx() }

    val animationScope = rememberCoroutineScope()
    var didDrag by remember { mutableStateOf(false) }

    val dampedDragAnimation = remember(animationScope) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = if (isActive) 1f else 0f,
            valueRange = 0f..1f,
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 1.08f,
            onDragStarted = {},
            onDragStopped = {
                if (enabled && didDrag) {
                    val dragDeltaPx = (targetValue - (if (isActive) 1f else 0f)) * travelPx
                    if (ConnectControlPolicy.shouldTriggerSwitchSwipe(dragDeltaPx, swipeThresholdPx, isActive)) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle()
                    }
                    didDrag = false
                }
                animateToValue(if (isActive) 1f else 0f)
            },
            onDrag = { _, dragAmount ->
                if (enabled) {
                    didDrag = true
                    val delta = (dragAmount.x / travelPx) * if (isLtr) 1f else -1f
                    updateValue((targetValue + delta).coerceIn(0f, 1f))
                }
            }
        )
    }

    LaunchedEffect(isActive) {
        dampedDragAnimation.animateToValue(if (isActive) 1f else 0f)
    }

    val thumbColor by animateColorAsState(
        targetValue = when {
            !enabled -> palette.blue
            isPaused -> palette.orange
            isActive -> palette.green
            isError -> palette.red
            else -> palette.textSecondary
        },
        animationSpec = tween(250),
        label = "switch_thumb_color"
    )
    val trackColor by animateColorAsState(
        targetValue = when {
            isPaused -> palette.orange.copy(alpha = 0.18f)
            isActive -> palette.green.copy(alpha = 0.18f)
            isError -> palette.red.copy(alpha = 0.14f)
            else -> palette.elevated
        },
        animationSpec = tween(250),
        label = "switch_track_color"
    )

    val switchShape = CircleShape
    val desc = stringResource(if (isActive) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)
    val source = remember { MutableInteractionSource() }
    val wall = LocalGlassChrome.current?.wall
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CONTROL,
        isActive = isActive || isPaused || isError,
        accentColor = thumbColor,
        backdropAvailable = wall != null
    )
    val animatedThumbColor by animateColorAsState(
        targetValue = thumbColor,
        animationSpec = NovaMotion.snappySpec(),
        label = "nova_switch_thumb_tint"
    )

    Box(
        modifier = modifier
            .width(148.dp)
            .height(74.dp)
            .applyGlassSpec(
                spec = buttonSpec,
                shape = switchShape,
                backdrop = wall,
                elevated = true,
                tintOverride = trackColor
            )
            .border(
                width = if (isActive || isPaused || isError) 1.dp else buttonSpec.rimWidth,
                color = if (isActive) thumbColor.copy(alpha = 0.45f) else palette.divider,
                shape = switchShape
            )
            .then(
                if (!isTv && enabled) {
                    Modifier
                        .clickable(
                            enabled = enabled,
                            interactionSource = source,
                            indication = null,
                            role = Role.Switch,
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggle()
                            }
                        )
                        .then(dampedDragAnimation.modifier)
                } else if (isTv) {
                    Modifier.tvFocusable(
                        shape = switchShape,
                        scaleOnFocus = 1.05f,
                        enabled = enabled,
                        interactionSource = source,
                        indication = null,
                        role = Role.Switch,
                        focusRequester = focusRequester,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggle()
                        }
                    )
                } else Modifier
            )
            .semantics {
                contentDescription = desc
                role = Role.Switch
                toggleableState = ToggleableState(isActive)
                onClick {
                    if (enabled) {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle()
                        true
                    } else false
                }
            }
            .testTag("connect_switch_button"),
        contentAlignment = Alignment.CenterStart
    ) {
        val currentX = lerp(startPx, endPx, dampedDragAnimation.value)
        NovaLiquidSwitchThumb(
            thumbBackdrop = wall,
            controlSpec = buttonSpec,
            heldProgress = dampedDragAnimation.pressProgress,
            scaleXValue = dampedDragAnimation.scaleX,
            scaleYValue = dampedDragAnimation.scaleY,
            velocityValue = dampedDragAnimation.velocity,
            reduceMotion = false,
            tintColor = animatedThumbColor,
            modifier = Modifier
                .graphicsLayer {
                    translationX = if (isLtr) currentX else -currentX
                }
                .size(58.dp)
                .testTag("connect_switch_thumb")
        ) {
            Icon(
                imageVector = GlassIcons.Power,
                contentDescription = stringResource(R.string.ctrl_toggle_vpn),
                tint = Color.White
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
    val palette = NovaPalette.current
    val enabled = ConnectControlPolicy.isControlEnabled(vpnState)
    val isActive = ConnectControlPolicy.isActiveVisual(vpnState)
    val isBusy = ConnectControlPolicy.isBusyState(vpnState)
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val haptic = LocalHapticFeedback.current
    val slideShape = CircleShape
    val desc = stringResource(if (isActive) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    val wall = LocalGlassChrome.current?.wall
    val buttonSpec = resolveGlassSpec(
        role = GlassSurfaceRole.BUTTON,
        isActive = isActive || isPaused || isError,
        accentColor = when {
            isBusy -> palette.blue
            isPaused -> palette.orange
            isActive || isError -> palette.red
            else -> palette.accent
        },
        backdropAvailable = wall != null
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp)
            .applyGlassSpec(
                spec = buttonSpec,
                shape = slideShape,
                backdrop = wall,
                elevated = true,
                tintOverride = palette.elevated
            )
            .then(
                if (isTv) {
                    Modifier.tvFocusable(
                        shape = slideShape,
                        scaleOnFocus = 1.03f,
                        enabled = enabled,
                        role = Role.Button,
                        focusRequester = focusRequester,
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggle()
                        }
                    )
                } else Modifier
            )
            .semantics { contentDescription = desc }
            .testTag("connect_slide_button")
    ) {
        val maxOffsetPx = with(density) { (maxWidth - 64.dp).toPx().coerceAtLeast(1f) }
        val animationScope = rememberCoroutineScope()
        var didDrag by remember { mutableStateOf(false) }

        val dampedDragAnimation = remember(animationScope, maxOffsetPx) {
            DampedDragAnimation(
                animationScope = animationScope,
                initialValue = if (isActive) 1f else 0f,
                valueRange = 0f..1f,
                visibilityThreshold = 0.001f,
                initialScale = 1f,
                pressedScale = 1.08f,
                onDragStarted = {},
                onDragStopped = {
                    if (enabled && didDrag) {
                        val dragDeltaPx = (targetValue - (if (isActive) 1f else 0f)) * maxOffsetPx
                        if (ConnectControlPolicy.shouldTriggerSlider(dragDeltaPx, maxOffsetPx, isActive)) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggle()
                        }
                        didDrag = false
                    }
                    animateToValue(if (isActive) 1f else 0f)
                },
                onDrag = { _, dragAmount ->
                    if (enabled) {
                        didDrag = true
                        val delta = (dragAmount.x / maxOffsetPx) * if (isLtr) 1f else -1f
                        updateValue((targetValue + delta).coerceIn(0f, 1f))
                    }
                }
            )
        }

        LaunchedEffect(isActive) {
            dampedDragAnimation.animateToValue(if (isActive) 1f else 0f)
        }

        val textAlpha = (1f - kotlin.math.abs(dampedDragAnimation.progress - (if (isActive) 1f else 0f)) * 1.8f).coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (!isTv && enabled) dampedDragAnimation.modifier else Modifier)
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
                color = palette.textSecondary.copy(alpha = textAlpha),
                modifier = Modifier.align(Alignment.Center)
            )

            val currentOffsetPx = dampedDragAnimation.value * maxOffsetPx
            val thumbColor by animateColorAsState(
                targetValue = when {
                    isBusy -> palette.blue
                    isPaused -> palette.orange
                    isActive -> palette.red
                    isError -> palette.red
                    else -> palette.accent
                },
                animationSpec = tween(250),
                label = "slide_thumb_color"
            )

            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .graphicsLayer {
                        translationX = if (isLtr) currentOffsetPx else -currentOffsetPx
                        scaleX = dampedDragAnimation.scaleX
                        scaleY = dampedDragAnimation.scaleY
                    }
                    .padding(4.dp)
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(thumbColor, CircleShape)
                    .testTag("connect_slide_thumb"),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.Power,
                    contentDescription = stringResource(R.string.ctrl_slide_desc),
                    tint = Color.White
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
    val palette = NovaPalette.current
    val downPath = remember { Path() }
    val downFillPath = remember { Path() }
    val upPath = remember { Path() }
    val upFillPath = remember { Path() }
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
    ) {
        if (samples.size < 2) return@Canvas
        val maxVal = samples.maxOf { maxOf(it.first, it.second) }.coerceAtLeast(1024L).toFloat()
        val stepX = size.width / (samples.size - 1).coerceAtLeast(1)

        downPath.reset()
        downFillPath.reset()
        upPath.reset()
        upFillPath.reset()

        samples.forEachIndexed { idx, (down, up) ->
            val x = idx * stepX
            val yDown = size.height - (down / maxVal) * (size.height * 0.84f) - 4f
            val yUp = size.height - (up / maxVal) * (size.height * 0.84f) - 4f
            if (idx == 0) {
                downPath.moveTo(x, yDown)
                downFillPath.moveTo(x, size.height)
                downFillPath.lineTo(x, yDown)
                upPath.moveTo(x, yUp)
                upFillPath.moveTo(x, size.height)
                upFillPath.lineTo(x, yUp)
            } else {
                downPath.lineTo(x, yDown)
                downFillPath.lineTo(x, yDown)
                upPath.lineTo(x, yUp)
                upFillPath.lineTo(x, yUp)
            }
        }
        val lastX = (samples.size - 1) * stepX
        downFillPath.lineTo(lastX, size.height)
        downFillPath.close()
        upFillPath.lineTo(lastX, size.height)
        upFillPath.close()

        drawPath(
            path = upFillPath,
            brush = Brush.verticalGradient(
                0f to palette.secondaryAccent.copy(alpha = 0.20f),
                1f to Color.Transparent
            )
        )
        drawPath(
            path = downFillPath,
            brush = Brush.verticalGradient(
                0f to palette.accent.copy(alpha = 0.28f),
                1f to Color.Transparent
            )
        )
        drawPath(
            path = upPath,
            color = palette.secondaryAccent.copy(alpha = 0.80f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
        drawPath(
            path = downPath,
            color = palette.accent,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}
