package app.novavpn.ui.glass

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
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
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import app.novavpn.ui.design.MornyeChromeController
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.shaders.LiquidLensEffectHolder
import app.novavpn.ui.glass.shaders.MotionGlassEffectHolder
import app.novavpn.ui.glass.shaders.SelectionMaskShaderHolder
import app.novavpn.ui.glass.shaders.drawSelectionMaskPill
import app.novavpn.ui.glass.shaders.liquidLensBackdropEffect
import app.novavpn.ui.glass.shaders.motionGlassEffect
import com.example.R
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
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

/**
 * Ensures [foreground] rendered over [bodyColorEstimate] meets [minRatio] contrast.
 * First boosts alpha toward 1.0; if still below [minRatio], shifts luminance toward white/near-black
 * until readable so tab icons/labels never disappear on glass chrome.
 */
internal fun contrastOn(
    bodyColorEstimate: Color,
    foreground: Color,
    minRatio: Float = 4.5f
): Color {
    val opaqueBody = bodyColorEstimate.copy(alpha = 1f)
    if (wcagContrastRatio(opaqueBody, foreground.compositeOver(opaqueBody)) >= minRatio) {
        return foreground
    }
    var alpha = foreground.alpha.coerceIn(0.1f, 1f)
    while (alpha < 1f) {
        alpha = (alpha + 0.05f).coerceAtMost(1f)
        val candidate = foreground.copy(alpha = alpha)
        if (wcagContrastRatio(opaqueBody, candidate.compositeOver(opaqueBody)) >= minRatio) {
            return candidate
        }
    }
    val opaqueFg = foreground.copy(alpha = 1f)
    val target = if (wcagContrastRatio(opaqueBody, Color.White) >= wcagContrastRatio(opaqueBody, Color(0xFF0A0A0A))) {
        Color.White
    } else {
        Color(0xFF0A0A0A)
    }
    for (step in 1..20) {
        val t = step / 20f
        val shifted = lerp(opaqueFg, target, t)
        if (wcagContrastRatio(opaqueBody, shifted) >= minRatio) {
            return shifted
        }
    }
    return target
}

/**
 * Estimates the effective opaque color of the floating tab bar glass surface for contrast math.
 */
internal fun estimateTabBarBodyColor(
    isDark: Boolean,
    pageBackground: Color,
    glassColor: Color,
    bodyShade: Float,
    canRenderLive: Boolean
): Color {
    val opaqueBg = pageBackground.copy(alpha = 1f)
    if (!canRenderLive) {
        val fallbackBase = if (isDark) lerp(opaqueBg, Color.Black, 0.28f) else lerp(opaqueBg, Color.White, 0.18f)
        return fallbackBase.copy(alpha = 0.92f).compositeOver(opaqueBg)
    }
    val shadedBase = if (isDark) {
        lerp(opaqueBg, Color.Black, (bodyShade * 0.65f).coerceIn(0f, 0.85f))
    } else {
        opaqueBg
    }
    return glassColor.compositeOver(shadedBase)
}

/**
 * Resolves high-contrast tab icon/label color for both active (accent) and inactive (onSurface 0.85/0.80) items.
 */
internal fun tabItemColor(
    selected: Boolean,
    accent: Color,
    isDark: Boolean,
    bodyColorEstimate: Color
): Color {
    val raw = if (selected) {
        accent
    } else if (isDark) {
        Color.White.copy(alpha = 0.85f)
    } else {
        Color.Black.copy(alpha = 0.80f)
    }
    return contrastOn(bodyColorEstimate = bodyColorEstimate, foreground = raw, minRatio = 4.5f)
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
    onExpandRequested: (() -> Unit)? = null,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.combined
) {
    // P3: Low-overshoot spring fold transition between full bar and compactSize=52dp.
    val rawCollapseT by animateFloatAsState(
        targetValue = if (shrunk) 1f else 0f,
        animationSpec = NovaMotion.landingSpec(),
        label = "tab_collapse_t"
    )
    val collapseT = rawCollapseT.coerceIn(0f, 1f)
    val compactSize = NovaTokens.tabBarCompactSize // 52.dp
    val barHeight = lerp(64.dp, compactSize, collapseT)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterEnd
    ) {
        val expandedWidth = maxWidth.coerceAtMost(520.dp)
        val targetWidth = lerp(expandedWidth, compactSize, collapseT)
        val isMoving = abs(collapseT - (if (shrunk) 1f else 0f)) > 0.01f

        GlassBottomTabPill(
            tabs = novaTabs,
            current = current,
            onSelect = onSelect,
            collapseT = collapseT,
            isTransitionMoving = isMoving,
            onExpandRequested = onExpandRequested,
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
    collapseT: Float,
    isTransitionMoving: Boolean,
    onExpandRequested: (() -> Unit)?,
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
    var pillSizePx by remember { mutableStateOf(IntSize.Zero) }
    var bubbleSizePx by remember { mutableStateOf(IntSize.Zero) }
    val currentIndex = tabs.indexOfFirst { it.dest == current }.coerceAtLeast(0)

    val folded = collapseT >= 0.995f
    val contentAlpha = (1f - collapseT / 0.45f).coerceIn(0f, 1f)
    val cornerDp = lerp(32.dp, NovaTokens.tabBarCompactSize / 2f, collapseT)

    val motionHolder = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { MotionGlassEffectHolder() }.getOrNull()
        } else null
    }
    val selectionHolder = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { SelectionMaskShaderHolder() }.getOrNull()
        } else null
    }
    val indicatorLensHolder = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { LiquidLensEffectHolder() }.getOrNull()
        } else null
    }

    BoxWithConstraints(modifier = modifier) {
        val pad = 4.dp
        val padPx = with(density) { pad.toPx() }
        val pillWidth = maxWidth
        val widthPx = with(density) { pillWidth.toPx() }.coerceAtLeast(1f)
        val pillHeight = maxHeight
        val tabWidth = ((maxWidth - pad * 2) / tabs.size).coerceAtLeast(1.dp)
        val tabPx = with(density) { tabWidth.toPx() }.coerceAtLeast(1f)

        val hoverIndex = if (holding && !folded) {
            tabIndexForPointerX(holdX, padPx, tabPx, tabs.size, rtl)
        } else {
            -1
        }
        val pressProgress by animateFloatAsState(
            targetValue = if (holding && !folded) 1f else 0f,
            animationSpec = NovaMotion.glassPressSpec(),
            label = "tab_press_progress"
        )
        // P3/P2b: pinch = 1 - (1 - held)^2
        val held = pressProgress.coerceIn(0f, 1f)
        val pinch = 1f - (1f - held) * (1f - held)

        val currentCenterX = snapTabCenterXForIndex(currentIndex, padPx, tabPx, tabs.size, rtl)
        val dragFraction = if (holding) {
            ((holdX - currentCenterX) / widthPx).coerceIn(-1f, 1f)
        } else 0f
        val panelOffsetPx = with(density) { 4.dp.toPx() } * dragFraction.sign * EaseOut.transform(abs(dragFraction)) * pressProgress
        val barScaleX = 1f + 0.025f * pressProgress
        val barScaleY = 1f + 0.06f * pressProgress

        val targetBubbleX = if (holding) holdX else currentCenterX
        val dampedBubbleX by animateFloatAsState(
            targetValue = targetBubbleX,
            animationSpec = NovaMotion.glassPressSpec(),
            label = "tab_damped_bubble_x"
        )
        val velocity = ((targetBubbleX - dampedBubbleX) / tabPx).coerceIn(-2f, 2f)

        val activeVisualSlot = visualSlotForTabIndex(currentIndex, tabs.size, rtl)
        val platterSlot by animateFloatAsState(
            targetValue = activeVisualSlot.toFloat(),
            animationSpec = NovaMotion.glassMorphSpec(),
            label = "glass_bar_platter_slot"
        )
        val platterAlpha by animateFloatAsState(
            targetValue = if (holding) 0f else 1f,
            animationSpec = NovaMotion.effectsFastSpec(),
            label = "glass_bar_platter_alpha"
        )

        val palette = NovaPalette.current
        val shape = RoundedCornerShape(cornerDp)
        val tier = NovaGlassMaterial.currentTier(alwaysBlur = look.prefs.alwaysBlur)
        val barParams = NovaGlassMaterial.resolveChrome(
            clarity = look.effectiveClarity,
            tier = tier,
            isDark = look.isDark,
            outlines = look.prefs.glassOutlines,
            fullLiquidGlass = look.prefs.fullLiquidGlass,
            reducedMotion = look.reduced,
            surfaceTint = look.chromeSolid,
            refractionDepth = NovaGlassMaterial.BASE_REFRACTION_DEPTH,
            isMovingOrAdaptive = isTransitionMoving
        )
        val chromeSpec = resolveGlassSpec(
            role = GlassSurfaceRole.CHROME,
            backdropAvailable = backdrop != null
        )
        val canRenderLive = chromeSpec.enableBlur && backdrop != null
        val hasBarLensSlot = rememberLensSlot(requested = chromeSpec.enableLens && canRenderLive && barParams.usesLiquidGlass)
        // V1: Dark bar uses P1 ios27Dark (0x1FFFFFFF + bodyShade 0.55) with NO white wash;
        // fallback (<API 31 or shader null) keeps the exact same dark/high-contrast look (alpha >= 0.88).
        val darkBodyShadeColor = if (look.isDark) {
            Color.Black.copy(alpha = (barParams.bodyShade * 0.65f).coerceIn(0.28f, 0.50f))
        } else {
            Color.Transparent
        }
        val surface = when {
            canRenderLive && look.isDark -> NovaGlassMaterial.Ios27Dark.baseGlassColor.copy(alpha = 0.08f)
            canRenderLive && !look.isDark -> NovaGlassMaterial.Ios27Light.baseGlassColor.copy(alpha = chromeSpec.surfaceAlpha.coerceIn(0.45f, 0.72f))
            look.isDark -> lerp(palette.background, Color.Black, 0.28f).copy(alpha = 0.92f)
            else -> lerp(palette.background, Color.White, 0.18f).copy(alpha = 0.92f)
        }
        val bodyColorEstimate = remember(look.isDark, palette.background, surface, barParams.bodyShade, canRenderLive) {
            estimateTabBarBodyColor(
                isDark = look.isDark,
                pageBackground = palette.background,
                glassColor = surface,
                bodyShade = barParams.bodyShade,
                canRenderLive = canRenderLive
            )
        }
        val activeTabColor = remember(look.accent, look.isDark, bodyColorEstimate) {
            tabItemColor(selected = true, accent = look.accent, isDark = look.isDark, bodyColorEstimate = bodyColorEstimate)
        }
        val inactiveTabColor = remember(look.accent, look.isDark, bodyColorEstimate) {
            tabItemColor(selected = false, accent = look.accent, isDark = look.isDark, bodyColorEstimate = bodyColorEstimate)
        }
        val hairlineColor = if (look.prefs.glassOutlines) {
            if (palette.isDark) Color.White.copy(alpha = 0.16f) else Color.Black.copy(alpha = 0.10f)
        } else {
            Color.Transparent
        }
        val tiltEnabled = look.prefs.motionHighlights && !look.reduced
        val cornerPx = with(density) { cornerDp.toPx() }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { pillSizePx = it }
                .graphicsLayer {
                    translationX = panelOffsetPx
                    scaleX = barScaleX
                    scaleY = barScaleY
                }
                .then(
                    if (isTransitionMoving && backdrop == null && barParams.movingBlurSigma > 0.1f) {
                        Modifier.motionGlassEffect(
                            sigma = barParams.movingBlurSigma,
                            density = barParams.density,
                            tint = surface,
                            saturation = barParams.saturation,
                            bodyShade = barParams.bodyShade,
                            sizeState = pillSizePx,
                            holder = motionHolder
                        )
                    } else {
                        Modifier
                    }
                )
                .then(
                    if (canRenderLive && backdrop != null) {
                        Modifier
                            .clip(shape)
                            .drawBackdrop(
                                backdrop = backdrop,
                                shape = { shape },
                                effects = {
                                    if (chromeSpec.enableVibrancy) vibrancy()
                                    val sigmaDp = if (isTransitionMoving) barParams.movingBlurSigma.dp else chromeSpec.blurRadius
                                    if (sigmaDp > 0.dp) blur(sigmaDp.toPx())
                                    if (hasBarLensSlot && !isTransitionMoving) {
                                        val minSide = size.minDimension.coerceAtLeast(1f)
                                        lens(
                                            refractionHeight = chromeSpec.resolveLensHeightPx(minSide, 0f),
                                            refractionAmount = chromeSpec.resolveLensAmountPx(minSide, 0f),
                                            chromaticAberration = false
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
                                shadow = { Shadow(radius = chromeSpec.shadowRadius, color = look.shadow) },
                                exportedBackdrop = exported,
                                onDrawSurface = {
                                    if (look.isDark) {
                                        drawRect(darkBodyShadeColor)
                                    }
                                    drawRect(surface)
                                }
                            )
                            .border(if (look.prefs.glassOutlines) NovaTokens.hairlineWidth else 0.dp, hairlineColor, shape)
                    } else {
                        Modifier
                            .clip(shape)
                            .background(surface, shape)
                            .border(if (look.prefs.glassOutlines) NovaTokens.hairlineWidth else 0.dp, hairlineColor, shape)
                    }
                )
                .then(
                    if (folded) {
                        Modifier.clickable(role = Role.Button) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (onExpandRequested != null) {
                                onExpandRequested()
                            } else {
                                navigate(activeCurrent)
                            }
                        }
                    } else if (!isTv) {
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
            if (folded) {
                val currentTab = tabs[currentIndex]
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag(currentTab.tag),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = currentTab.iconSelected,
                        contentDescription = stringResource(currentTab.titleRes),
                        tint = look.accent,
                        modifier = Modifier.size(24.dp)
                    )
                }
            } else {
                // SelectionMask SDF pill behind active tab
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad)
                        .graphicsLayer { alpha = contentAlpha }
                ) {
                    val slotLeft = platterSlot * tabPx
                    val slotRect = Rect(
                        left = slotLeft,
                        top = 0f,
                        right = slotLeft + size.width / tabs.size.toFloat(),
                        bottom = size.height
                    )
                    val platterColor = if (look.isDark) {
                        Color.White.copy(alpha = 0.10f * platterAlpha)
                    } else {
                        Color.Black.copy(alpha = 0.08f * platterAlpha)
                    }
                    drawSelectionMaskPill(
                        rect = slotRect,
                        radiusPx = cornerPx,
                        scale = 1f,
                        color = platterColor,
                        holder = selectionHolder
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad)
                        .graphicsLayer { alpha = contentAlpha }
                        .then(if (isTv) Modifier.focusGroup() else Modifier)
                ) {
                    tabs.forEachIndexed { index, tab ->
                        val isSelected = tab.dest == current
                        val label = stringResource(tab.titleRes)
                        val color = when {
                            holding -> if (index == hoverIndex) activeTabColor else inactiveTabColor
                            isSelected -> activeTabColor
                            else -> inactiveTabColor
                        }
                        NovaTabCell(
                            tab = tab,
                            selected = isSelected,
                            shrunk = false,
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
        }

        // Finger interactive glass lens: refractionDepth = 0.45 + 0.15 * progress, pinch = 1 - (1 - held)^2, bar CA
        if (!folded && (holding || pressProgress > 0.01f)) {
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
            val indicatorRefractionDepth = 0.45f + 0.15f * pressProgress
            val indicatorParams = NovaGlassMaterial.resolveChrome(
                clarity = look.effectiveClarity,
                tier = tier,
                isDark = look.isDark,
                outlines = look.prefs.glassOutlines,
                fullLiquidGlass = look.prefs.fullLiquidGlass,
                reducedMotion = look.reduced,
                surfaceTint = look.chromeSolid,
                refractionDepth = indicatorRefractionDepth
            )
            val bubbleCornerPx = with(density) { ((pillHeight + 12.dp) / 2f).toPx() }
            val barCA = (pinch * 0.9f).coerceIn(0f, 0.36f)
            val bubbleMod = Modifier
                .align(AbsoluteAlignment.TopLeft)
                .onSizeChanged { bubbleSizePx = it }
                .absoluteOffset { IntOffset((left + panelOffsetPx).roundToInt(), (-liftPx * pressProgress).roundToInt()) }
                .size(bubbleWidth, pillHeight + 12.dp)
                .graphicsLayer {
                    alpha = pressProgress
                }

            Box(
                bubbleMod.then(
                    if (lensBackdrop != null && isGlassLensSupported() && indicatorParams.usesLiquidGlass) {
                        Modifier
                            .clip(bubbleShape)
                            .drawBackdrop(
                                backdrop = lensBackdrop,
                                shape = { bubbleShape },
                                effects = {
                                    val minSide = size.minDimension.coerceAtLeast(1f)
                                    val depthBoost = indicatorRefractionDepth / NovaGlassMaterial.BASE_REFRACTION_DEPTH
                                    lens(
                                        refractionHeight = chromeSpec.resolveLensHeightPx(minSide, pressProgress) * depthBoost * 0.72f,
                                        refractionAmount = chromeSpec.resolveLensAmountPx(minSide, pressProgress) * depthBoost * 0.72f,
                                        chromaticAberration = barCA > 0.01f
                                    )
                                },
                                highlight = {
                                    if (!look.prefs.glassOutlines) return@drawBackdrop null
                                    Highlight.Default.copy(alpha = pressProgress)
                                },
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
                                onDrawBackdrop = { drawIt ->
                                    val mag = 1f + 0.20f * pressProgress
                                    scale(mag, mag, center) { drawIt() }
                                },
                                onDrawSurface = {
                                    if (look.isDark) {
                                        drawRect(Color.Black.copy(alpha = 0.18f * pressProgress))
                                    } else {
                                        drawRect(Color.White.copy(alpha = 0.10f * (1f - pressProgress * 0.4f)))
                                    }
                                }
                            )
                            .liquidLensBackdropEffect(
                                params = indicatorParams,
                                cornerRadiusPx = bubbleCornerPx,
                                sizeState = bubbleSizePx,
                                holder = indicatorLensHolder,
                                pinch = pinch,
                                isBarIndicator = 1f,
                                chromaticAberration = barCA
                            )
                    } else {
                        Modifier
                            .clip(bubbleShape)
                            .background(palette.elevated, bubbleShape)
                            .border(if (look.prefs.glassOutlines) NovaTokens.hairlineWidth else 0.dp, hairlineColor, bubbleShape)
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
                            val mag = 1f + 0.20f * pressProgress
                            scaleX = mag
                            scaleY = mag
                            transformOrigin = TransformOrigin((dampedBubbleX / widthPx).coerceIn(0f, 1f), 0.5f)
                        }
                        .padding(pad)
                ) {
                    val bubbleActiveIndex = if (holding) hoverIndex else currentIndex
                    tabs.forEachIndexed { index, tab ->
                        NovaTabCell(
                            tab = tab,
                            selected = index == bubbleActiveIndex,
                            shrunk = false,
                            color = if (index == bubbleActiveIndex) activeTabColor else inactiveTabColor,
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
            .defaultMinSize(minHeight = 48.dp)
            .padding(horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Icon(
            imageVector = if (selected) tab.iconSelected else tab.iconUnselected,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(if (shrunk) 20.dp else 24.dp)
        )
        AnimatedVisibility(
            visible = !shrunk,
            enter = fadeIn(NovaMotion.effectsFastSpec()) + expandVertically(NovaMotion.effectsFastSpec()),
            exit = fadeOut(NovaMotion.effectsFastSpec()) + shrinkVertically(NovaMotion.effectsFastSpec())
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 14.sp
                    ),
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    color = color,
                    softWrap = false,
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
                        selectedTextColor = look.accent,
                        indicatorColor = (if (look.isDark) Color.White else Color.Black).copy(alpha = if (look.isDark) 0.10f else 0.08f),
                        unselectedIconColor = if (look.isDark) Color.White.copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.80f),
                        unselectedTextColor = if (look.isDark) Color.White.copy(alpha = 0.85f) else Color.Black.copy(alpha = 0.80f)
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
                    tint = if (isSelected) look.accent else Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) look.accent else Color.White.copy(alpha = 0.85f),
                    softWrap = false,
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
        snapshotFlow {
            Triple(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                listState.isScrollInProgress
            )
        }.collect { (index, offset, userDragging) ->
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
                isOutOfRange = !userDragging
            )
            if (lastReported != collapsed) {
                lastReported = collapsed
                currentCallback(collapsed)
            }
        }
    }
}
