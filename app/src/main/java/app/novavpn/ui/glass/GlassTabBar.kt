package app.novavpn.ui.glass

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.ui.design.MornyeChromeController
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTokens
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sign

@Serializable
sealed interface NovaDestination {
    @Serializable data object Home : NovaDestination
    @Serializable data object Profiles : NovaDestination
    @Serializable data object Firefox : NovaDestination
    @Serializable data object FirefoxAccount : NovaDestination
    @Serializable data object Stats : NovaDestination
    @Serializable data object Diagnostics : NovaDestination
    @Serializable data object Settings : NovaDestination
    @Serializable data object Extensions : NovaDestination
}

data class NovaTabSpec(
    val dest: NovaDestination,
    val tag: String,
    @StringRes val titleRes: Int,
    val iconSelected: ImageVector,
    val iconUnselected: ImageVector
)

val novaTabs = listOf(
    NovaTabSpec(NovaDestination.Home, "tab_home", R.string.nav_home, GlassIcons.House, GlassIcons.House),
    NovaTabSpec(NovaDestination.Profiles, "tab_profiles", R.string.nav_profiles, GlassIcons.Layers, GlassIcons.Layers),
    NovaTabSpec(NovaDestination.Firefox, "tab_fx", R.string.nav_fx, GlassIcons.PersonCircle, GlassIcons.PersonCircle),
    NovaTabSpec(NovaDestination.Stats, "tab_stats", R.string.nav_stats, GlassIcons.Gauge, GlassIcons.Gauge),
    NovaTabSpec(NovaDestination.Settings, "tab_settings", R.string.nav_settings, GlassIcons.Gear, GlassIcons.Gear)
)

internal fun tabIndexForPointerX(
    xPx: Float,
    padPx: Float,
    tabWidthPx: Float,
    tabCount: Int,
    isRtl: Boolean
): Int {
    if (tabCount <= 1 || tabWidthPx <= 0f) return 0
    val visualSlot = floor(((xPx - padPx) / tabWidthPx).toDouble())
        .toInt()
        .coerceIn(0, tabCount - 1)
    return if (isRtl) (tabCount - 1 - visualSlot) else visualSlot
}

internal fun visualSlotForTabIndex(
    tabIndex: Int,
    tabCount: Int,
    isRtl: Boolean
): Int {
    if (tabCount <= 1) return 0
    val clamped = tabIndex.coerceIn(0, tabCount - 1)
    return if (isRtl) (tabCount - 1 - clamped) else clamped
}

internal fun clampedBubbleLeftPx(
    pointerXPx: Float,
    bubbleWidthPx: Float,
    pillWidthPx: Float,
    overshootPx: Float
): Float {
    if (pillWidthPx <= 0f) return 0f
    val minLeft = -overshootPx
    val maxLeft = (pillWidthPx - bubbleWidthPx + overshootPx).coerceAtLeast(minLeft)
    return (pointerXPx - bubbleWidthPx / 2f).coerceIn(minLeft, maxLeft)
}

internal fun snapTabCenterXForIndex(
    tabIndex: Int,
    padPx: Float,
    tabWidthPx: Float,
    tabCount: Int,
    isRtl: Boolean
): Float {
    val slot = visualSlotForTabIndex(tabIndex, tabCount, isRtl)
    return padPx + tabWidthPx * (slot + 0.5f)
}

private sealed interface TabGestureStart {
    data class Tap(val xPx: Float) : TabGestureStart
    data class Drag(val xPx: Float) : TabGestureStart
    data object Yield : TabGestureStart
}

private suspend fun AwaitPointerEventScope.awaitTapOrHorizontalDrag(
    down: PointerInputChange,
    touchSlop: Float,
    holdTimeoutMs: Long = 175L
): TabGestureStart {
    var result: TabGestureStart = TabGestureStart.Drag(down.position.x)
    val completedInTimeout = withTimeoutOrNull(holdTimeoutMs) {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null) {
                result = TabGestureStart.Yield
                return@withTimeoutOrNull true
            }
            if (change.changedToUp()) {
                if (change.isConsumed) {
                    result = TabGestureStart.Yield
                } else {
                    change.consume()
                    result = TabGestureStart.Tap(change.position.x)
                }
                return@withTimeoutOrNull true
            }
            if (!change.pressed) {
                result = TabGestureStart.Yield
                return@withTimeoutOrNull true
            }
            val dx = change.position.x - down.position.x
            val dy = change.position.y - down.position.y
            if (hypot(dx, dy) > touchSlop) {
                if (abs(dy) > abs(dx)) {
                    result = TabGestureStart.Yield
                } else {
                    change.consume()
                    result = TabGestureStart.Drag(change.position.x)
                }
                return@withTimeoutOrNull true
            }
        }
    }
    if (completedInTimeout == null) {
        return TabGestureStart.Drag(down.position.x)
    }
    return result
}

@Composable
fun GlassTabBar(
    current: NovaDestination,
    onSelect: (NovaDestination) -> Unit,
    modifier: Modifier = Modifier,
    shrunk: Boolean = false,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.combined
) {
    val barHeight by animateDpAsState(
        targetValue = if (shrunk) NovaTokens.tabBarCompactSize else 64.dp,
        animationSpec = NovaTokens.fastSpring(),
        label = "tab_height"
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        val expandedWidth = maxWidth.coerceAtMost(520.dp)
        val compactWidth = 264.dp.coerceAtMost(expandedWidth)
        val targetWidth by animateDpAsState(
            targetValue = if (shrunk) compactWidth else expandedWidth,
            animationSpec = NovaTokens.fastSpring(),
            label = "tab_width"
        )
        GlassBottomTabPill(
            tabs = novaTabs,
            current = current,
            onSelect = onSelect,
            shrunk = shrunk,
            backdrop = backdrop,
            modifier = Modifier
                .width(targetWidth)
                .height(barHeight)
        )
    }
}

@Composable
private fun GlassBottomTabPill(
    tabs: List<NovaTabSpec>,
    current: NovaDestination,
    onSelect: (NovaDestination) -> Unit,
    shrunk: Boolean,
    backdrop: GlassBackdrop?,
    modifier: Modifier = Modifier
) {
    if (tabs.isEmpty()) return
    val isTv = LocalIsTv.current
    val look = LocalGlassLook.current
    val tiltState = LocalGlassTiltState.current
    val fallbackTilt = LocalGlassTiltOffset.current
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptic = LocalHapticFeedback.current
    val exported = rememberLayerBackdrop()
    val navigate by rememberUpdatedState(onSelect)
    val activeCurrent by rememberUpdatedState(current)

    var holding by remember { mutableStateOf(false) }
    var holdX by remember { mutableFloatStateOf(0f) }
    val currentIndex = tabs.indexOfFirst { it.dest == current }.coerceAtLeast(0)

    BoxWithConstraints(modifier = modifier) {
        val pad = 4.dp
        val padPx = with(density) { pad.toPx() }
        val pillWidth = maxWidth
        val widthPx = with(density) { pillWidth.toPx() }.coerceAtLeast(1f)
        val pillHeight = maxHeight
        val tabWidth = (maxWidth - pad * 2) / tabs.size
        val tabPx = with(density) { tabWidth.toPx() }.coerceAtLeast(1f)

        val hoverIndex = if (holding) {
            tabIndexForPointerX(holdX, padPx, tabPx, tabs.size, rtl)
        } else {
            -1
        }
        val pressProgress by animateFloatAsState(
            targetValue = if (holding) 1f else 0f,
            animationSpec = MornyeMotion.glassPress(),
            label = "tab_press_progress"
        )
        val currentCenterX = snapTabCenterXForIndex(currentIndex, padPx, tabPx, tabs.size, rtl)
        val dragFraction = if (holding) {
            ((holdX - currentCenterX) / widthPx).coerceIn(-1f, 1f)
        } else 0f
        val panelOffsetPx = with(density) { 4.dp.toPx() } * dragFraction.sign * EaseOut.transform(abs(dragFraction)) * pressProgress
        // Mornye asymmetric capsule swell on press/drag (subtle widen, crisp vertical bloom)
        val barScaleX = 1f + 0.025f * pressProgress
        val barScaleY = 1f + 0.06f * pressProgress

        val targetBubbleX = if (holding) holdX else currentCenterX
        val dampedBubbleX by animateFloatAsState(
            targetValue = targetBubbleX,
            animationSpec = MornyeMotion.glassPress(),
            label = "tab_damped_bubble_x"
        )
        val velocity = ((targetBubbleX - dampedBubbleX) / tabPx).coerceIn(-2f, 2f)

        val platterSlot by animateFloatAsState(
            targetValue = currentIndex.toFloat(),
            animationSpec = MornyeMotion.glassMorph(),
            label = "glass_bar_platter_slot"
        )
        val platterAlpha by animateFloatAsState(
            targetValue = if (holding) 0f else 1f,
            animationSpec = tween(MornyeMotion.effectsFastMs),
            label = "glass_bar_platter_alpha"
        )

        val palette = NovaPalette.current
        val shape = CircleShape
        val chromeSpec = resolveGlassSpec(
            role = GlassSurfaceRole.CHROME,
            backdropAvailable = backdrop != null
        )
        val canRenderLive = chromeSpec.enableBlur && backdrop != null
        val lensParams = GlassLensPresets.forMaterial(look.prefs.material)
        val hasBarLensSlot = rememberLensSlot(requested = chromeSpec.enableLens && canRenderLive)
        val surface = if (canRenderLive) {
            chromeSpec.tintColor
        } else {
            look.pillSurface
        }
        val hairlineColor = palette.divider.copy(alpha = if (palette.isDark) 0.55f else 0.70f)
        val tiltEnabled = look.prefs.motionHighlights && !look.reduced

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    translationX = panelOffsetPx
                    scaleX = barScaleX
                    scaleY = barScaleY
                }
                .then(
                    if (canRenderLive && backdrop != null) {
                        Modifier
                            .clip(shape)
                            .drawBackdrop(
                                backdrop = backdrop,
                                shape = { shape },
                                effects = {
                                    if (chromeSpec.enableVibrancy) vibrancy()
                                    if (chromeSpec.blurRadius > 0.dp) blur(chromeSpec.blurRadius.toPx())
                                    if (hasBarLensSlot) {
                                        val minSide = size.minDimension.coerceAtLeast(1f)
                                        lens(
                                            refractionHeight = chromeSpec.resolveLensHeightPx(minSide, pressProgress),
                                            refractionAmount = chromeSpec.resolveLensAmountPx(minSide, pressProgress),
                                            chromaticAberration = chromeSpec.dispersion > 0.01f
                                        )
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
                                shadow = { Shadow(radius = chromeSpec.shadowRadius, color = look.shadow) },
                                exportedBackdrop = exported,
                                onDrawSurface = {
                                    drawRect(surface)
                                    drawRect(
                                        Brush.verticalGradient(
                                            0f to chromeSpec.specularColor.copy(alpha = chromeSpec.specularAlpha),
                                            0.48f to Color.Transparent
                                        )
                                    )
                                }
                            )
                            .border(chromeSpec.rimWidth, hairlineColor, shape)
                    } else {
                        Modifier
                            .clip(shape)
                            .background(surface, shape)
                            .border(chromeSpec.rimWidth, hairlineColor, shape)
                    }
                )
                .then(
                    if (!isTv) {
                        Modifier.pointerInput(tabs, rtl, tabPx, padPx) {
                            val slop = viewConfiguration.touchSlop
                            awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.isConsumed) return@awaitEachGesture

                        when (val start = awaitTapOrHorizontalDrag(down, slop)) {
                            TabGestureStart.Yield -> return@awaitEachGesture
                            is TabGestureStart.Tap -> {
                                val targetIdx = tabIndexForPointerX(start.xPx, padPx, tabPx, tabs.size, rtl)
                                val dest = tabs[targetIdx].dest
                                if (dest != activeCurrent) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    navigate(dest)
                                }
                                return@awaitEachGesture
                            }
                            is TabGestureStart.Drag -> {
                                holdX = start.xPx
                                holding = true
                                var lastHovered = tabIndexForPointerX(holdX, padPx, tabPx, tabs.size, rtl)
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                try {
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (change.changedToUp()) {
                                            if (!change.isConsumed && event.type != PointerEventType.Exit) {
                                                change.consume()
                                                val targetIdx = tabIndexForPointerX(
                                                    change.position.x,
                                                    padPx,
                                                    tabPx,
                                                    tabs.size,
                                                    rtl
                                                )
                                                val dest = tabs[targetIdx].dest
                                                if (dest != activeCurrent) {
                                                    navigate(dest)
                                                }
                                            }
                                            break
                                        }
                                        if (!change.pressed) break
                                        holdX = change.position.x
                                        val newHovered = tabIndexForPointerX(holdX, padPx, tabPx, tabs.size, rtl)
                                        if (newHovered != lastHovered) {
                                            lastHovered = newHovered
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        }
                                        change.consume()
                                    }
                                } finally {
                                    holding = false
                                }
                            }
                        }
                    }
                }
            } else {
                Modifier
            }
        )
    ) {
            Box(
                modifier = Modifier
                    .padding(pad)
                    .fillMaxSize()
            ) {
                val platterColor = if (look.isDark) {
                    Color.White.copy(alpha = 0.14f)
                } else {
                    Color(0xFF000000).copy(alpha = 0.07f)
                }
                Box(
                    modifier = Modifier
                        .offset { IntOffset((platterSlot * tabPx).roundToInt(), 0) }
                        .width(tabWidth)
                        .fillMaxHeight()
                        .graphicsLayer { alpha = platterAlpha }
                        .clip(shape)
                        .background(platterColor)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .then(if (isTv) Modifier.focusGroup() else Modifier)
            ) {
                tabs.forEachIndexed { index, tab ->
                    val isSelected = tab.dest == current
                    val label = stringResource(tab.titleRes)
                    val color = when {
                        holding -> if (index == hoverIndex) look.accent else look.textPrimary
                        isSelected -> look.accent
                        else -> look.textSecondary
                    }
                    NovaTabCell(
                        tab = tab,
                        selected = isSelected,
                        shrunk = shrunk,
                        color = color,
                        label = label,
                        modifier = Modifier
                            .testTag(tab.tag)
                            .then(
                                if (isTv) {
                                    Modifier.tvFocusable(
                                        shape = shape,
                                        scaleOnFocus = 1.04f,
                                        role = Role.Tab,
                                        onClick = {
                                            if (!isSelected) {
                                                navigate(tab.dest)
                                            }
                                        }
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            .semantics(mergeDescendants = true) {
                                role = Role.Tab
                                selected = isSelected
                                contentDescription = label
                                onClick {
                                    if (!isSelected) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        navigate(tab.dest)
                                    }
                                    true
                                }
                            }
                    )
                }
            }
        }

        if (holding || pressProgress > 0.01f) {
            val bubbleWidth = tabWidth + 16.dp
            val bubblePx = with(density) { bubbleWidth.toPx() }
            val liftPx = with(density) { 6.dp.toPx() }
            val overshootPx = with(density) { 8.dp.toPx() }
            val left = clampedBubbleLeftPx(dampedBubbleX, bubblePx, widthPx, overshootPx)
            val bubbleShape = CircleShape
            val lensBackdrop = if (canRenderLive && backdrop != null) {
                rememberCombinedBackdrop(backdrop, exported)
            } else {
                null
            }
            val bubbleMod = Modifier
                .align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { IntOffset((left + panelOffsetPx).roundToInt(), (-liftPx * pressProgress).roundToInt()) }
                .size(bubbleWidth, pillHeight + 12.dp)
                .graphicsLayer {
                    alpha = pressProgress
                }

            Box(
                bubbleMod.then(
                    if (lensBackdrop != null && isGlassLensSupported()) {
                        Modifier
                            .clip(bubbleShape)
                            .drawBackdrop(
                                backdrop = lensBackdrop,
                                shape = { bubbleShape },
                                effects = {
                                    val minSide = size.minDimension.coerceAtLeast(1f)
                                    lens(
                                        refractionHeight = lensParams.lensHeightPx(minSide, pressProgress) * pressProgress,
                                        refractionAmount = lensParams.lensAmountPx(minSide, pressProgress) * pressProgress,
                                        chromaticAberration = lensParams.dispersion > 0.01f
                                    )
                                },
                                highlight = { Highlight.Default.copy(alpha = pressProgress) },
                                shadow = {
                                    Shadow(
                                        radius = 24.dp,
                                        offset = DpOffset(0.dp, 9.dp),
                                        color = Color.Black.copy(alpha = 0.28f * pressProgress)
                                    )
                                },
                                innerShadow = {
                                    InnerShadow(
                                        radius = 9.dp * pressProgress,
                                        alpha = pressProgress
                                    )
                                },
                                layerBlock = {
                                    val vel = velocity / 10f
                                    scaleX = 1f / (1f - (vel * 0.75f).coerceIn(-0.2f, 0.2f))
                                    scaleY = 1f * (1f - (vel * 0.25f).coerceIn(-0.2f, 0.2f))
                                },
                                onDrawBackdrop = { drawIt -> scale(1.20f, 1.20f, center) { drawIt() } },
                                onDrawSurface = {
                                    drawRect(
                                        Color.White.copy(
                                            alpha = (if (look.isDark) 0.06f else 0.16f) * (1f - pressProgress * 0.4f)
                                        )
                                    )
                                    drawRect(Color.Black.copy(alpha = 0.04f * pressProgress))
                                }
                            )
                    } else {
                        Modifier
                            .clip(bubbleShape)
                            .background(palette.elevated, bubbleShape)
                            .border(NovaTokens.hairlineWidth, hairlineColor, bubbleShape)
                    }
                )
            )

            Box(bubbleMod.clip(bubbleShape)) {
                Row(
                    modifier = Modifier
                        .wrapContentSize(AbsoluteAlignment.TopLeft, unbounded = true)
                        .absoluteOffset { IntOffset((-left - panelOffsetPx).roundToInt(), (liftPx * pressProgress).roundToInt()) }
                        .size(pillWidth, pillHeight)
                        .graphicsLayer {
                            scaleX = 1.20f
                            scaleY = 1.20f
                            transformOrigin = TransformOrigin((dampedBubbleX / widthPx).coerceIn(0f, 1f), 0.5f)
                        }
                        .padding(pad)
                ) {
                    val bubbleActiveIndex = if (holding) hoverIndex else currentIndex
                    tabs.forEachIndexed { index, tab ->
                        NovaTabCell(
                            tab = tab,
                            selected = index == bubbleActiveIndex,
                            shrunk = shrunk,
                            color = if (index == bubbleActiveIndex) look.accent else look.textPrimary,
                            label = stringResource(tab.titleRes)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RowScope.NovaTabCell(
    tab: NovaTabSpec,
    selected: Boolean,
    shrunk: Boolean,
    color: Color,
    label: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .weight(1f)
            .fillMaxHeight()
            .defaultMinSize(minHeight = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = if (selected) tab.iconSelected else tab.iconUnselected,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(if (shrunk) 20.dp else 22.dp)
        )
        AnimatedVisibility(
            visible = !shrunk,
            enter = fadeIn(tween(150)) + expandVertically(),
            exit = fadeOut(tween(120)) + shrinkVertically()
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    color = color,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun GlassNavigationRail(
    current: NovaDestination,
    onSelect: (NovaDestination) -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val wall = LocalGlassChrome.current?.wall
    val chromeSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CHROME,
        backdropAvailable = wall != null
    )
    if (!isTv) {
        NavigationRail(
            modifier = modifier.then(
                if (wall != null && chromeSpec.enableBlur) {
                    Modifier.applyGlassSpec(
                        spec = chromeSpec,
                        shape = RoundedCornerShape(topEnd = NovaTokens.radiusGroup, bottomEnd = NovaTokens.radiusGroup),
                        backdrop = wall,
                        elevated = true
                    )
                } else {
                    Modifier
                }
            ),
            containerColor = if (wall != null && chromeSpec.enableBlur) Color.Transparent else chromeSpec.tintColor
        ) {
            Spacer(modifier = Modifier.height(16.dp))
            novaTabs.forEach { tab ->
                val selected = current == tab.dest
                val label = stringResource(tab.titleRes)
                NavigationRailItem(
                    selected = selected,
                    onClick = { onSelect(tab.dest) },
                    icon = {
                        Icon(
                            imageVector = if (selected) tab.iconSelected else tab.iconUnselected,
                            contentDescription = label,
                            modifier = Modifier.size(22.dp)
                        )
                    },
                    label = { Text(label, maxLines = 1) },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = look.accent,
                        selectedTextColor = look.textPrimary,
                        indicatorColor = look.accent.copy(alpha = 0.2f),
                        unselectedIconColor = look.textSecondary,
                        unselectedTextColor = look.textSecondary
                    ),
                    modifier = Modifier.testTag(tab.tag)
                )
            }
        }
        return
    }

    val palette = NovaPalette.current
    val railShape = RoundedCornerShape(NovaTokens.radiusGroup)
    val itemShape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .fillMaxHeight()
            .padding(start = 24.dp, top = 36.dp, bottom = 36.dp, end = 8.dp)
            .width(124.dp)
            .applyGlassSpec(
                spec = chromeSpec,
                shape = railShape,
                backdrop = null,
                elevated = false,
                tintOverride = palette.card
            )
            .focusGroup()
            .padding(horizontal = 10.dp, vertical = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        novaTabs.forEach { tab ->
            val isSelected = current == tab.dest
            val label = stringResource(tab.titleRes)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 64.dp)
                    .clip(itemShape)
                    .background(
                        if (isSelected) look.accent.copy(alpha = 0.24f) else Color.Transparent,
                        itemShape
                    )
                    .border(
                        width = if (isSelected) 1.dp else 0.dp,
                        color = if (isSelected) look.accent.copy(alpha = 0.55f) else Color.Transparent,
                        shape = itemShape
                    )
                    .tvFocusable(
                        shape = itemShape,
                        scaleOnFocus = 1.05f,
                        role = Role.Tab,
                        onClick = { onSelect(tab.dest) }
                    )
                    .padding(horizontal = 8.dp, vertical = 10.dp)
                    .testTag(tab.tag)
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        selected = isSelected
                        contentDescription = label
                    },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (isSelected) tab.iconSelected else tab.iconUnselected,
                    contentDescription = null,
                    tint = if (isSelected) look.accent else look.textSecondary,
                    modifier = Modifier.size(26.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                    color = if (isSelected) look.textPrimary else look.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun ReportScrollShrink(
    listState: LazyListState,
    onShrinkChanged: (Boolean) -> Unit
) {
    val currentCallback by rememberUpdatedState(onShrinkChanged)
    val density = LocalDensity.current
    val controller = remember {
        MornyeChromeController(
            collapseThresholdDp = 28f,
            topExpandThresholdDp = 12f
        )
    }
    LaunchedEffect(listState, density) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        var lastReported: Boolean? = null
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                val visible = listState.layoutInfo.visibleItemsInfo
                val avgItemHeightPx = if (visible.isNotEmpty()) {
                    visible.sumOf { it.size }.toFloat() / visible.size.toFloat()
                } else {
                    200f * density.density
                }
                val deltaYPx = if (index == prevIndex) {
                    (offset - prevOffset).toFloat()
                } else {
                    (index - prevIndex) * avgItemHeightPx + (offset - prevOffset)
                }
                prevIndex = index
                prevOffset = offset
                val topOffsetPx = if (index == 0) offset.toFloat() else Float.MAX_VALUE
                val collapsed = controller.onVerticalScroll(
                    deltaYPx = deltaYPx,
                    topOffsetPx = topOffsetPx,
                    density = density.density,
                    isOutOfRange = false
                )
                if (lastReported != collapsed) {
                    lastReported = collapsed
                    currentCallback(collapsed)
                }
            }
    }
}
