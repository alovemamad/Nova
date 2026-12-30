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
import androidx.compose.foundation.border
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastCoerceAtMost
import androidx.compose.ui.util.lerp
import androidx.compose.ui.focus.FocusRequester
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh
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
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = vpnState == VpnState.CONNECTING || vpnState == VpnState.RECONNECTING || vpnState == VpnState.RECOVERING
    val isError = vpnState == VpnState.ERROR
    val isPaused = vpnState == VpnState.PAUSED
    val animateMotion = (isConnected || isBusy) && isResumed && !look.reduced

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
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 380f),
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
                .glassPress(source, scale = 1.06f)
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
    val isTv = LocalIsTv.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val isResumed = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val isConnected = vpnState == VpnState.CONNECTED
    val isBusy = vpnState == VpnState.CONNECTING ||
        vpnState == VpnState.VALIDATING ||
        vpnState == VpnState.RECONNECTING ||
        vpnState == VpnState.RECOVERING ||
        vpnState == VpnState.DISCONNECTING
    val isPaused = vpnState == VpnState.PAUSED
    val isError = vpnState == VpnState.ERROR
    val isVibrantBanner = isConnected || isBusy || isPaused || isError
    val animateMotion = (isBusy || isConnected) && isResumed && !look.reduced
    val shape = mornyeSquircle(36.dp, smoothing = 0.65f)
    val useLiveCrystal = wallBackdrop != null && !look.reduced && isGlassRenderEffectSupported() && !isTv
    val hasCrystalLens = rememberLensSlot(requested = useLiveCrystal)

    val auraTint by animateColorAsState(
        targetValue = when {
            isConnected -> Color(0xFF5CF4DF)
            isBusy -> Color(0xFF60C8FF)
            isPaused -> Color(0xFFFFCF66)
            isError -> Color(0xFFFF7A70)
            else -> look.accent
        },
        animationSpec = tween(420),
        label = "zed_crystal_aura"
    )
    val crystalVeil by animateColorAsState(
        targetValue = when {
            isVibrantBanner -> Color.White.copy(alpha = 0.22f)
            look.isDark -> Color(0xFF282E3A).copy(alpha = 0.42f)
            else -> Color.White.copy(alpha = 0.50f)
        },
        animationSpec = tween(360),
        label = "zed_crystal_veil"
    )
    val contentTint by animateColorAsState(
        targetValue = when {
            isVibrantBanner -> Color.White
            look.isDark -> Color.White
            else -> look.accent
        },
        animationSpec = tween(260),
        label = "zed_crystal_content"
    )

    val breath: Float
    val shimmerShift: Float
    val traceAngle: Float
    if (animateMotion) {
        val inf = rememberInfiniteTransition(label = "zed_crystal_motion")
        val animBreath by inf.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(if (isBusy) 880 else 2400, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "zed_breath"
        )
        val animShimmer by inf.animateFloat(
            initialValue = -0.35f,
            targetValue = 1.35f,
            animationSpec = infiniteRepeatable(
                animation = tween(if (isBusy) 1800 else 4200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "zed_shimmer"
        )
        val animTrace by inf.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(1400, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "zed_trace"
        )
        breath = animBreath
        shimmerShift = animShimmer
        traceAngle = animTrace
    } else {
        breath = if (isConnected) 0.5f else 0f
        shimmerShift = 0.35f
        traceAngle = 0f
    }

    val scaleAnim by animateFloatAsState(
        targetValue = if (isConnected) 1.03f else 1f,
        animationSpec = MornyeMotion.glassMorph(),
        label = "zed_scale"
    )

    val source = remember { MutableInteractionSource() }
    val desc = stringResource(if (isConnected) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)

    Box(
        modifier = modifier
            .size(188.dp)
            .semantics { contentDescription = desc },
        contentAlignment = Alignment.Center
    ) {
        // Soft ambient Liquid Glass halo & active orbital sweep behind crystal medallion
        Canvas(modifier = Modifier.fillMaxSize()) {
            val maxR = size.minDimension * 0.5f
            val auraAlpha = when {
                isVibrantBanner -> 0.34f + 0.16f * breath
                look.isDark -> 0.24f
                else -> 0.18f
            }
            drawCircle(
                brush = Brush.radialGradient(
                    0f to auraTint.copy(alpha = auraAlpha),
                    0.55f to auraTint.copy(alpha = auraAlpha * 0.35f),
                    1f to Color.Transparent,
                    center = center,
                    radius = maxR
                ),
                radius = maxR
            )
            if (isBusy) {
                val inset = 10.dp.toPx()
                drawArc(
                    brush = Brush.sweepGradient(
                        0f to Color.Transparent,
                        0.45f to Color.White.copy(alpha = 0.92f),
                        0.75f to auraTint.copy(alpha = 0.85f),
                        1f to Color.Transparent
                    ),
                    startAngle = traceAngle,
                    sweepAngle = 210f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - inset * 2f, size.height - inset * 2f),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // Sculpted Liquid Glass crystal container
        Box(
            modifier = Modifier
                .size(154.dp)
                .glassPress(source, scale = 0.95f)
                .graphicsLayer {
                    scaleX = scaleAnim
                    scaleY = scaleAnim
                }
                .then(
                    if (useLiveCrystal && wallBackdrop != null) {
                        Modifier
                            .clip(shape)
                            .drawBackdrop(
                                backdrop = wallBackdrop,
                                shape = { shape },
                                effects = {
                                    vibrancy()
                                    blur(if (isVibrantBanner) 10.dp.toPx() else 16.dp.toPx())
                                    if (hasCrystalLens) {
                                        val minSide = size.minDimension.coerceAtLeast(1f)
                                        lens(
                                            refractionHeight = (minSide * 0.12f).coerceIn(10f, 22f),
                                            refractionAmount = (minSide * 0.24f).coerceIn(18f, 38f),
                                            chromaticAberration = true
                                        )
                                    }
                                },
                                highlight = { Highlight.Default },
                                shadow = {
                                    Shadow(
                                        radius = 18.dp,
                                        color = if (isVibrantBanner) Color.Black.copy(alpha = 0.26f) else look.shadow
                                    )
                                },
                                onDrawSurface = { drawRect(crystalVeil) }
                            )
                    } else {
                        Modifier
                            .clip(shape)
                            .background(crystalVeil)
                    }
                )
                .glassHighlight(shape, Color.White.copy(alpha = if (isVibrantBanner) 0.92f else 0.78f), 1.1.dp)
                .mornyeGlassRim(shape = shape, isDark = look.isDark && !isVibrantBanner, strokeWidth = 1.dp)
                .tvFocusable(
                    shape = shape,
                    scaleOnFocus = 1.05f,
                    interactionSource = source,
                    indication = null,
                    role = Role.Button,
                    focusRequester = focusRequester,
                    onClick = onToggle
                )
                .testTag("connect_zed_button"),
            contentAlignment = Alignment.Center
        ) {
            // Optical caustics, diagonal shine sweep, top-left bloom & inner bezel sheen
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                // Top-left radial specular bloom (ZedSecure GlassZ signature gloss)
                drawCircle(
                    brush = Brush.radialGradient(
                        0f to Color.White.copy(alpha = if (isVibrantBanner) 0.42f else 0.34f),
                        0.45f to Color.White.copy(alpha = 0.10f),
                        1f to Color.Transparent,
                        center = Offset(w * 0.22f, h * 0.18f),
                        radius = w * 0.56f
                    ),
                    radius = w * 0.56f,
                    center = Offset(w * 0.22f, h * 0.18f)
                )
                // Prismatic chromatic caustic along bottom edge
                drawRect(
                    brush = Brush.linearGradient(
                        0f to Color.Transparent,
                        0.32f to auraTint.copy(alpha = 0.20f),
                        0.66f to look.secondaryAccent.copy(alpha = 0.18f),
                        1f to Color.Transparent,
                        start = Offset(w * (shimmerShift - 0.5f), h * 0.65f),
                        end = Offset(w * (shimmerShift + 0.5f), h)
                    )
                )
                // Diagonal crystal reflection band
                drawRect(
                    brush = Brush.linearGradient(
                        0f to Color.Transparent,
                        0.42f to Color.Transparent,
                        0.50f to Color.White.copy(alpha = if (isVibrantBanner) 0.22f else 0.16f),
                        0.58f to Color.Transparent,
                        1f to Color.Transparent,
                        start = Offset(w * (shimmerShift - 0.45f), 0f),
                        end = Offset(w * (shimmerShift + 0.55f), h)
                    )
                )
                // Delicate inner bevel ring
                val inset = 6.dp.toPx()
                val cr = 30.dp.toPx()
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        0f to Color.White.copy(alpha = 0.40f),
                        0.4f to Color.Transparent,
                        1f to Color.Black.copy(alpha = 0.14f)
                    ),
                    topLeft = Offset(inset, inset),
                    size = Size(w - inset * 2f, h - inset * 2f),
                    cornerRadius = CornerRadius(cr, cr),
                    style = Stroke(width = 1.dp.toPx())
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier.padding(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(
                            if (isVibrantBanner) Color.White.copy(alpha = 0.20f)
                            else look.accent.copy(alpha = if (look.isDark) 0.22f else 0.14f)
                        )
                        .border(
                            0.8.dp,
                            if (isVibrantBanner) Color.White.copy(alpha = 0.48f) else look.accent.copy(alpha = 0.42f),
                            CircleShape
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            isPaused -> GlassIcons.Pause
                            isConnected -> GlassIcons.Shield
                            else -> GlassIcons.Power
                        },
                        contentDescription = stringResource(R.string.ctrl_toggle_vpn),
                        tint = contentTint,
                        modifier = Modifier.size(32.dp)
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
                    fontWeight = FontWeight.Bold,
                    color = if (isVibrantBanner) Color.White else look.textPrimary,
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
    val isTv = LocalIsTv.current
    val look = LocalGlassLook.current
    val wallBackdrop = LocalGlassChrome.current?.wall
    val isConnected = vpnState == VpnState.CONNECTED
    val pillShape = mornyeSquircle(32.dp)
    val bg = if (isConnected) look.accent.copy(alpha = 0.24f) else look.secondaryAccent.copy(alpha = 0.22f)
    val haptic = LocalHapticFeedback.current
    val animationScope = rememberCoroutineScope()
    val interactiveHighlight = remember(animationScope) {
        InteractiveHighlight(animationScope = animationScope)
    }

    val useLiquid = !look.reduced && isGlassRenderEffectSupported() && wallBackdrop != null && !isTv

    if (useLiquid) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .height(64.dp)
                .drawBackdrop(
                    backdrop = wallBackdrop,
                    shape = { pillShape },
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
                        val scale = lerp(1f, 1f + 4f.dp.toPx() / height, progress)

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
                        val tintColor = if (isConnected) look.accent else look.secondaryAccent
                        drawRect(tintColor, blendMode = BlendMode.Hue)
                        drawRect(bg)
                    }
                )
                .clickable(
                    interactionSource = null,
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle()
                    }
                )
                .then(interactiveHighlight.modifier)
                .then(interactiveHighlight.gestureModifier)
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
    } else {
        val source = remember { MutableInteractionSource() }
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
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onToggle()
                    }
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
            pressedScale = 1.15f,
            onDragStarted = {},
            onDragStopped = {
                if (enabled) {
                    if (didDrag) {
                        val dragDeltaPx = (targetValue - (if (isActive) 1f else 0f)) * travelPx
                        if (ConnectControlPolicy.shouldTriggerSwitchSwipe(dragDeltaPx, swipeThresholdPx, isActive)) {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggle()
                        }
                        didDrag = false
                    }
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
        val target = if (isActive) 1f else 0f
        dampedDragAnimation.animateToValue(target)
    }

    val thumbColor by animateColorAsState(
        targetValue = when {
            !enabled -> look.secondaryAccent.copy(alpha = 0.85f)
            isPaused -> look.warning
            isActive -> look.accent
            isError -> look.danger
            else -> look.textSecondary.copy(alpha = 0.78f)
        },
        animationSpec = tween(250),
        label = "switch_thumb_color"
    )

    val switchShape = RoundedCornerShape(37.dp)
    val desc = stringResource(if (isActive) R.string.ctrl_disconnect_desc else R.string.ctrl_connect_desc)
    val source = remember { MutableInteractionSource() }

    Box(
        modifier = modifier
            .width(148.dp)
            .height(74.dp)
            .clip(switchShape)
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
                        scaleOnFocus = 1.06f,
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
                } else {
                    Modifier
                }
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
        Box(
            modifier = Modifier
                .graphicsLayer {
                    translationX = if (isLtr) currentX else -currentX
                    scaleX = dampedDragAnimation.scaleX
                    scaleY = dampedDragAnimation.scaleY
                }
                .size(58.dp)
                .clip(CircleShape)
                .background(thumbColor)
                .then(
                    if (!look.reduced && isGlassLensSupported() && wallBackdrop != null) {
                        Modifier.drawBackdrop(
                            backdrop = wallBackdrop,
                            shape = { CircleShape },
                            effects = {
                                val progress = dampedDragAnimation.pressProgress
                                if (progress > 0f) {
                                    lens(
                                        5f.dp.toPx() * progress,
                                        10f.dp.toPx() * progress,
                                        chromaticAberration = true
                                    )
                                }
                            },
                            highlight = {
                                val progress = dampedDragAnimation.pressProgress
                                Highlight.Ambient.copy(alpha = progress)
                            },
                            shadow = {
                                Shadow(radius = 4f.dp, color = Color.Black.copy(alpha = 0.1f))
                            },
                            innerShadow = {
                                val progress = dampedDragAnimation.pressProgress
                                InnerShadow(radius = 4f.dp * progress, alpha = progress)
                            },
                            onDrawSurface = {
                                drawRect(thumbColor.copy(alpha = 0.88f))
                            }
                        )
                    } else {
                        Modifier.glassHighlight(CircleShape, Color.White.copy(alpha = 0.55f), 0.8.dp)
                    }
                )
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
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val haptic = LocalHapticFeedback.current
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
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            onToggle()
                        }
                    )
                } else {
                    Modifier
                }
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
                pressedScale = 1.15f,
                onDragStarted = {},
                onDragStopped = {
                    if (enabled) {
                        if (didDrag) {
                            val dragDeltaPx = (targetValue - (if (isActive) 1f else 0f)) * maxOffsetPx
                            if (ConnectControlPolicy.shouldTriggerSlider(dragDeltaPx, maxOffsetPx, isActive)) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                onToggle()
                            }
                            didDrag = false
                        }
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

        val textAlpha = (1f - abs(dampedDragAnimation.progress - (if (isActive) 1f else 0f)) * 1.8f).coerceIn(0f, 1f)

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
                color = look.textSecondary.copy(alpha = textAlpha),
                modifier = Modifier.align(Alignment.Center)
            )

            val currentOffsetPx = dampedDragAnimation.value * maxOffsetPx
            val thumbColor by animateColorAsState(
                targetValue = when {
                    isBusy -> look.secondaryAccent
                    isPaused -> look.warning
                    isActive -> look.danger
                    isError -> look.danger
                    else -> look.accent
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
                    .background(thumbColor)
                    .then(
                        if (!look.reduced && isGlassLensSupported() && wallBackdrop != null) {
                            Modifier.drawBackdrop(
                                backdrop = wallBackdrop,
                                shape = { CircleShape },
                                effects = {
                                    val progress = dampedDragAnimation.pressProgress
                                    if (progress > 0f) {
                                        lens(
                                            6f.dp.toPx() * progress,
                                            12f.dp.toPx() * progress,
                                            chromaticAberration = true
                                        )
                                    }
                                },
                                highlight = {
                                    val progress = dampedDragAnimation.pressProgress
                                    Highlight.Ambient.copy(alpha = progress)
                                },
                                shadow = {
                                    Shadow(radius = 4f.dp, color = Color.Black.copy(alpha = 0.1f))
                                },
                                innerShadow = {
                                    val progress = dampedDragAnimation.pressProgress
                                    InnerShadow(radius = 4f.dp * progress, alpha = progress)
                                },
                                onDrawSurface = {
                                    drawRect(thumbColor.copy(alpha = 0.88f))
                                }
                            )
                        } else {
                            Modifier.glassHighlight(CircleShape, Color.White.copy(alpha = 0.55f), 0.8.dp)
                        }
                    )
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
                0f to look.secondaryAccent.copy(alpha = 0.20f),
                1f to Color.Transparent
            )
        )
        drawPath(
            path = downFillPath,
            brush = Brush.verticalGradient(
                0f to look.accent.copy(alpha = 0.28f),
                1f to Color.Transparent
            )
        )
        drawPath(
            path = upPath,
            color = look.secondaryAccent.copy(alpha = 0.80f),
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
        drawPath(
            path = downPath,
            color = look.accent,
            style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}
