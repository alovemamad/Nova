package app.novavpn.ui.glass

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import app.novavpn.domain.model.AdvancedGlassMode
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.shadow.Shadow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thin wrapper & performance gate around io.github.kyant0:backdrop (Apache-2.0).
 * Keeps lens/refraction/dispersion effects off on TV builds, Battery Saver,
 * system reduce-animations, low-RAM devices, API < 33, or when the app is
 * backgrounded / screen off, and caps simultaneous active lens layers.
 */
object GlassPerfGate {
    const val MAX_ACTIVE_LENS_LAYERS = 4

    private val lensAllowedFlag = AtomicBoolean(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    private val batterySaverFlag = AtomicBoolean(false)
    private val activeLensCount = AtomicInteger(0)

    fun isLensAllowed(): Boolean = lensAllowedFlag.get()

    fun isBatterySaverActive(): Boolean = batterySaverFlag.get()

    fun update(allowed: Boolean, batterySaver: Boolean) {
        lensAllowedFlag.set(allowed)
        batterySaverFlag.set(batterySaver)
    }

    fun tryAcquireLensSlot(): Boolean {
        while (true) {
            val cur = activeLensCount.get()
            if (cur >= MAX_ACTIVE_LENS_LAYERS) return false
            if (activeLensCount.compareAndSet(cur, cur + 1)) return true
        }
    }

    fun releaseLensSlot() {
        while (true) {
            val cur = activeLensCount.get()
            if (cur <= 0) return
            if (activeLensCount.compareAndSet(cur, cur - 1)) return
        }
    }

    fun evaluate(
        sdkInt: Int,
        isTv: Boolean,
        powerSaveMode: Boolean,
        lowRamDevice: Boolean,
        reduceAnimations: Boolean,
        appInForeground: Boolean,
        screenInteractive: Boolean,
        reduceTransparency: Boolean,
        mode: AdvancedGlassMode
    ): Boolean {
        if (sdkInt < Build.VERSION_CODES.TIRAMISU) return false
        if (reduceTransparency) return false
        if (!appInForeground || !screenInteractive) return false
        return when (mode) {
            AdvancedGlassMode.OFF -> false
            AdvancedGlassMode.ON -> !isTv
            AdvancedGlassMode.AUTO ->
                !isTv && !powerSaveMode && !lowRamDevice && !reduceAnimations
        }
    }

    fun snapshotDeviceSignals(context: Context): DeviceGlassSignals {
        val pm = runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()
        val am = runCatching { context.getSystemService(ActivityManager::class.java) }.getOrNull()
        val animScale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            )
        }.getOrDefault(1f)
        return DeviceGlassSignals(
            powerSaveMode = pm?.isPowerSaveMode == true,
            screenInteractive = pm?.isInteractive ?: true,
            lowRamDevice = am?.isLowRamDevice == true,
            reduceAnimations = animScale <= 0f
        )
    }
}

@Immutable
data class DeviceGlassSignals(
    val powerSaveMode: Boolean,
    val screenInteractive: Boolean,
    val lowRamDevice: Boolean,
    val reduceAnimations: Boolean
)

val LocalAdvancedGlassEnabled = compositionLocalOf { false }

@Composable
fun rememberAdvancedGlassState(
    mode: AdvancedGlassMode,
    reduceTransparency: Boolean,
    isTv: Boolean = BuildConfig.IS_TV
): Pair<Boolean, Boolean> {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var inForeground by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    var signals by remember(context) { mutableStateOf(GlassPerfGate.snapshotDeviceSignals(context)) }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> {
                    inForeground = true
                    signals = GlassPerfGate.snapshotDeviceSignals(context)
                }
                Lifecycle.Event.ON_STOP -> {
                    inForeground = false
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val lensEnabled = remember(mode, reduceTransparency, isTv, inForeground, signals) {
        GlassPerfGate.evaluate(
            sdkInt = Build.VERSION.SDK_INT,
            isTv = isTv,
            powerSaveMode = signals.powerSaveMode,
            lowRamDevice = signals.lowRamDevice,
            reduceAnimations = signals.reduceAnimations,
            appInForeground = inForeground,
            screenInteractive = signals.screenInteractive,
            reduceTransparency = reduceTransparency,
            mode = mode
        )
    }

    DisposableEffect(lensEnabled, signals.powerSaveMode) {
        GlassPerfGate.update(allowed = lensEnabled, batterySaver = signals.powerSaveMode)
        onDispose { }
    }

    return lensEnabled to signals.powerSaveMode
}

/**
 * Unified Kyant Backdrop glass modifier (K0). Falls back cleanly to standard
 * frosted/translucent surfaces when backdrop is unavailable or gated by K3.
 */
@Composable
fun Modifier.novaGlass(
    shape: CornerBasedShape,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.wall,
    blurRadius: Dp = 14.dp,
    refractionHeight: Dp = 8.dp,
    refractionAmount: Dp = 16.dp,
    elevated: Boolean = false,
    tintOverride: Color? = null
): Modifier {
    val look = LocalGlassLook.current
    val advancedEnabled = LocalAdvancedGlassEnabled.current
    val baseSurface = tintOverride ?: look.cardSurface

    if (backdrop != null && !look.reduced && isGlassRenderEffectSupported()) {
        return this
            .clip(shape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    vibrancy()
                    blur(blurRadius.toPx())
                    if (advancedEnabled && isGlassLensSupported()) {
                        lens(refractionHeight.toPx(), refractionAmount.toPx())
                    }
                },
                highlight = { glassHighlightOf(null) },
                shadow = if (elevated) {
                    { Shadow(radius = 18.dp, color = look.shadow) }
                } else {
                    null
                },
                onDrawSurface = {
                    drawRect(baseSurface)
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.White.copy(alpha = if (look.isDark) 0.10f else 0.20f),
                            0.5f to look.accent.copy(alpha = if (look.isDark) 0.03f else 0.02f),
                            1f to Color.Transparent
                        )
                    )
                }
            )
    }
    return this.liquidGlass(shape = shape, elevated = elevated, tintOverride = tintOverride)
}
