// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/theme_reveal.dart
package app.novavpn.ui.glass

import android.app.ActivityManager
import android.os.PowerManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

fun interface ThemeRevealTrigger {
    fun requestReveal(originOverride: Offset?)
}

val LocalThemeRevealTrigger = staticCompositionLocalOf<ThemeRevealTrigger> {
    ThemeRevealTrigger { }
}

private object ThemeRevealSpec {
    const val BASE_DURATION_MS = 900
    const val WAVE_COUNT = 9
    const val WAVE_DEPTH = 0.08f
    const val ROTATION_RADIANS = 0.8f
    const val RADIUS_OVERSHOOT = 1.02f
    const val SAMPLES = 144
}

internal fun computeFarthestCornerDistance(origin: Offset, width: Float, height: Float): Float {
    val corners = arrayOf(
        0f to 0f,
        width to 0f,
        0f to height,
        width to height
    )
    var maxDist = 0f
    for ((cx, cy) in corners) {
        val d = hypot(origin.x - cx, origin.y - cy)
        if (d > maxDist) maxDist = d
    }
    return maxDist.coerceAtLeast(1f)
}

internal fun buildThemeWaveRevealShapePath(
    origin: Offset,
    width: Float,
    height: Float,
    rawProgress: Float
): Path {
    val along = NovaMotion.easeInOutCubic.transform(rawProgress.coerceIn(0f, 1f))
    val far = computeFarthestCornerDistance(origin, width, height)
    val radius = far * along / (1f - ThemeRevealSpec.WAVE_DEPTH) * ThemeRevealSpec.RADIUS_OVERSHOOT
    val rotation = along * ThemeRevealSpec.ROTATION_RADIANS
    val twoPi = (2.0 * PI).toFloat()

    val starPath = Path()
    for (i in 0 until ThemeRevealSpec.SAMPLES) {
        val theta = (i.toFloat() / ThemeRevealSpec.SAMPLES.toFloat()) * twoPi
        val wave = 1f - ThemeRevealSpec.WAVE_DEPTH * (1f - cos(ThemeRevealSpec.WAVE_COUNT * theta)) * 0.5f
        val r = radius * wave
        val angle = theta + rotation
        val px = origin.x + r * cos(angle)
        val py = origin.y + r * sin(angle)
        if (i == 0) starPath.moveTo(px, py) else starPath.lineTo(px, py)
    }
    starPath.close()

    return Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(0f, 0f, width, height))
        addPath(starPath)
    }
}

/**
 * P7 Theme Reveal host (`theme_reveal.dart` port):
 * Captures the prior theme surface to an offscreen [GraphicsLayer] bitmap before theme swap,
 * then reveals the new theme underneath from the user's tap point using a rotating 9-wave shape
 * (`depth = 0.08`, 144 samples, `900ms / animationSpeed`).
 * Automatically snaps/cancels on reduced motion, animations disabled, low-memory, battery saver, or backgrounding.
 */
@Composable
fun ThemeRevealHost(
    themeKey: Any,
    enabled: Boolean,
    motionSpeed: Float,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val graphicsLayer: GraphicsLayer = rememberGraphicsLayer()

    var hostSize by remember { mutableStateOf(IntSize.Zero) }
    var lastTapInHost by remember { mutableStateOf<Offset?>(null) }
    var capturedSnapshot by remember { mutableStateOf<ImageBitmap?>(null) }
    var revealOrigin by remember { mutableStateOf(Offset.Zero) }
    var pendingCaptureRequestMs by remember { mutableLongStateOf(0L) }
    val revealProgress = remember { Animatable(0f) }

    val signals = remember(context, enabled) {
        GlassPerfGate.snapshotDeviceSignals(context)
    }
    val deviceCanReveal = remember(context, signals, enabled) {
        if (!enabled || signals.reduceAnimations) return@remember false
        val am = runCatching { context.getSystemService(ActivityManager::class.java) }.getOrNull()
        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        am?.isLowRamDevice != true && pm?.isPowerSaveMode != true
    }

    val currentCanReveal by rememberUpdatedState(deviceCanReveal)
    val currentSpeed by rememberUpdatedState(motionSpeed.coerceIn(0.5f, 2.0f))

    fun cancelAndClearSnapshot() {
        capturedSnapshot = null
        pendingCaptureRequestMs = 0L
        scope.launch {
            runCatching { revealProgress.snapTo(0f) }
        }
    }

    // Abort immediately if the app goes to background or animations get disabled
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                cancelAndClearSnapshot()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(deviceCanReveal) {
        if (!deviceCanReveal && capturedSnapshot != null) {
            cancelAndClearSnapshot()
        }
    }

    val trigger = remember(scope) {
        ThemeRevealTrigger { originOverride ->
            if (!currentCanReveal || hostSize.width <= 0 || hostSize.height <= 0) {
                return@ThemeRevealTrigger
            }
            val origin = originOverride ?: lastTapInHost ?: Offset(
                x = hostSize.width * 0.5f,
                y = hostSize.height * 0.5f
            )
            revealOrigin = origin
            pendingCaptureRequestMs = System.currentTimeMillis()
            scope.launch {
                val bmp = runCatching { graphicsLayer.toImageBitmap() }.getOrNull()
                if (bmp != null) {
                    capturedSnapshot = bmp
                }
            }
        }
    }

    // Drive the wave reveal once themeKey changes after a capture
    LaunchedEffect(themeKey, capturedSnapshot) {
        val snap = capturedSnapshot ?: return@LaunchedEffect
        if (!currentCanReveal) {
            capturedSnapshot = null
            return@LaunchedEffect
        }
        // Only run if capture happened recently for this theme transition
        if (System.currentTimeMillis() - pendingCaptureRequestMs > 1_200L) {
            capturedSnapshot = null
            return@LaunchedEffect
        }
        try {
            val durMs = (ThemeRevealSpec.BASE_DURATION_MS / currentSpeed).roundToInt().coerceAtLeast(16)
            revealProgress.snapTo(0f)
            revealProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = durMs, easing = LinearEasing)
            )
        } catch (_: CancellationException) {
            // Cancelled cleanly when interrupted or backgrounded
        } finally {
            if (capturedSnapshot === snap) {
                capturedSnapshot = null
            }
            revealProgress.snapTo(0f)
        }
    }

    CompositionLocalProvider(LocalThemeRevealTrigger provides trigger) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .onSizeChanged { hostSize = it }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val down = event.changes.firstOrNull { it.pressed }
                            if (down != null) {
                                lastTapInHost = down.position
                            }
                        }
                    }
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        if (currentCanReveal && size.width >= 1f && size.height >= 1f) {
                            graphicsLayer.record {
                                this@drawWithContent.drawContent()
                            }
                            drawLayer(graphicsLayer)
                        } else {
                            drawContent()
                        }
                    }
            ) {
                content()
            }

            val overlayBitmap = capturedSnapshot
            if (overlayBitmap != null) {
                val p = revealProgress.value.coerceIn(0f, 1f)
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val clip = buildThemeWaveRevealShapePath(
                        origin = revealOrigin,
                        width = size.width,
                        height = size.height,
                        rawProgress = p
                    )
                    clipPath(path = clip) {
                        drawImage(image = overlayBitmap)
                    }
                }
            }
        }
    }
}
