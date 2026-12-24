package app.novavpn.ui.glass

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.novavpn.domain.model.AdvancedGlassMode
import app.novavpn.domain.model.GlassMaterial
import com.example.BuildConfig
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.delay
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Lens tuning parameters aligned with NOVA-GLASS-SPEC §2 (demo HUD baseline:
 * size=125dp blur=20 bevel=0.02 refr=0.45 disp=0.14 spec=2.49 shadow=1.47 sat=130 tint=#FFFFFF@58).
 * Values expressed in "em" are fractions of the control's shortest side.
 */
@Immutable
data class GlassLensParams(
    val blurRadius: Dp,
    val bevelEm: Float,
    val refractionEm: Float,
    val dispersion: Float,
    val specular: Float,
    val shadowStrength: Float,
    val saturation: Float,
    val tintAlpha: Float
) {
    fun lensHeightPx(minSidePx: Float, pressProgress: Float = 0f): Float {
        val base = (minSidePx * refractionEm * 0.24f).coerceIn(4f, 44f)
        return base * (1f + 0.6f * pressProgress.coerceIn(0f, 1f))
    }

    fun lensAmountPx(minSidePx: Float, pressProgress: Float = 0f): Float {
        val base = (minSidePx * refractionEm * 0.48f).coerceIn(8f, 84f)
        return base * (1f + 0.6f * pressProgress.coerceIn(0f, 1f))
    }
}

object GlassLensPresets {
    val CLEAR = GlassLensParams(
        blurRadius = 14.dp,
        bevelEm = 0.02f,
        refractionEm = 0.45f,
        dispersion = 0.10f,
        specular = 1.80f,
        shadowStrength = 1.00f,
        saturation = 1.20f,
        tintAlpha = 0.18f
    )

    val REGULAR = GlassLensParams(
        blurRadius = 20.dp,
        bevelEm = 0.02f,
        refractionEm = 0.45f,
        dispersion = 0.14f,
        specular = 2.49f,
        shadowStrength = 1.47f,
        saturation = 1.30f,
        tintAlpha = 0.58f
    )

    val THICK = GlassLensParams(
        blurRadius = 28.dp,
        bevelEm = 0.025f,
        refractionEm = 0.60f,
        dispersion = 0.18f,
        specular = 2.20f,
        shadowStrength = 1.60f,
        saturation = 1.35f,
        tintAlpha = 0.70f
    )

    fun forMaterial(material: GlassMaterial): GlassLensParams = when (material) {
        GlassMaterial.CLEAR -> CLEAR
        GlassMaterial.REGULAR -> REGULAR
        GlassMaterial.TINTED -> THICK
    }
}

/**
 * Thin wrapper & performance gate around io.github.kyant0:backdrop (Apache-2.0).
 * Keeps lens/refraction/dispersion effects off on TV builds, Battery Saver,
 * system reduce-animations, low-RAM devices, API < 33, or when the app is
 * backgrounded / screen off, and caps simultaneous active lens layers at 6.
 */
object GlassPerfGate {
    const val MAX_ACTIVE_LENS_LAYERS = 6

    private val lensAllowedFlag = AtomicBoolean(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
    private val batterySaverFlag = AtomicBoolean(false)
    private val activeLensCount = AtomicInteger(0)
    private val lastLensBuildMicros = AtomicLong(0L)

    fun isLensAllowed(): Boolean = lensAllowedFlag.get()

    fun isBatterySaverActive(): Boolean = batterySaverFlag.get()

    fun activeLensLayerCount(): Int = activeLensCount.get()

    fun lastLensBuildMicros(): Long = lastLensBuildMicros.get()

    internal fun recordLensBuildMicros(micros: Long) {
        lastLensBuildMicros.set(micros.coerceAtLeast(0L))
    }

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

    internal fun resetSlotsForTest() {
        activeLensCount.set(0)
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

/**
 * Reserves one of [GlassPerfGate.MAX_ACTIVE_LENS_LAYERS] active lens slots while
 * [requested] is true and releases it cleanly when disposed or gated off.
 */
@Composable
fun rememberLensSlot(requested: Boolean): Boolean {
    val allowed = LocalAdvancedGlassEnabled.current && isGlassLensSupported()
    val shouldAcquire = requested && allowed
    var acquired by remember { mutableStateOf(false) }

    DisposableEffect(shouldAcquire) {
        if (shouldAcquire) {
            acquired = GlassPerfGate.tryAcquireLensSlot()
        } else {
            acquired = false
        }
        onDispose {
            if (acquired) {
                GlassPerfGate.releaseLensSlot()
                acquired = false
            }
        }
    }
    return shouldAcquire && acquired
}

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
 * Unified Kyant Backdrop glass modifier (Spec §6 — single path, no duplicate AGSL shader).
 * Uses [GlassLensParams] presets from Spec §2 and falls back cleanly when gated by §5.
 */
@Composable
fun Modifier.novaGlass(
    shape: CornerBasedShape,
    backdrop: GlassBackdrop? = LocalGlassChrome.current?.wall,
    params: GlassLensParams = GlassLensPresets.forMaterial(LocalGlassLook.current.prefs.material),
    elevated: Boolean = false,
    tintOverride: Color? = null,
    pressProgress: Float = 0f
): Modifier {
    val look = LocalGlassLook.current
    val baseSurface = tintOverride ?: look.cardSurface
    val hasLensSlot = rememberLensSlot(
        requested = backdrop != null && !look.reduced && isGlassRenderEffectSupported()
    )

    if (backdrop != null && !look.reduced && isGlassRenderEffectSupported()) {
        val trackDebug = look.prefs.glassDebugHud
        val tiltState = LocalGlassTiltState.current
        val tiltOffset = LocalGlassTiltOffset.current
        val sheenTopAlpha = ((if (look.isDark) 0.10f else 0.22f) * (params.specular / 2.49f)).coerceIn(0.04f, 0.34f)
        val shadowRadius = (12.dp * params.shadowStrength).coerceIn(6.dp, 28.dp)
        return this
            .clip(shape)
            .drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    val startNs = if (trackDebug) System.nanoTime() else 0L
                    vibrancy()
                    blur(params.blurRadius.toPx())
                    if (hasLensSlot) {
                        val minSide = size.minDimension.coerceAtLeast(1f)
                        lens(
                            refractionHeight = params.lensHeightPx(minSide, pressProgress),
                            refractionAmount = params.lensAmountPx(minSide, pressProgress),
                            chromaticAberration = params.dispersion > 0.01f
                        )
                    }
                    if (trackDebug) {
                        GlassPerfGate.recordLensBuildMicros((System.nanoTime() - startNs) / 1000L)
                    }
                },
                highlight = {
                    val angle = glassTiltAngleDegrees(tiltState?.value ?: tiltOffset)
                    glassHighlightOf(if (look.prefs.motionHighlights) angle else null)
                },
                shadow = if (elevated) {
                    { Shadow(radius = shadowRadius, color = look.shadow) }
                } else {
                    null
                },
                onDrawSurface = {
                    drawRect(baseSurface)
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.White.copy(alpha = sheenTopAlpha),
                            0.48f to look.accent.copy(alpha = if (look.isDark) 0.04f else 0.02f),
                            1f to Color.Transparent
                        )
                    )
                }
            )
    }
    return this.liquidGlass(shape = shape, elevated = elevated, tintOverride = tintOverride)
}

/**
 * Optional diagnostic HUD shown only when Settings -> Glass debug HUD is enabled.
 */
@Composable
fun GlassDebugHud(modifier: Modifier = Modifier) {
    val look = LocalGlassLook.current
    var activeCount by remember { mutableIntStateOf(GlassPerfGate.activeLensLayerCount()) }
    var buildMicros by remember { mutableLongStateOf(GlassPerfGate.lastLensBuildMicros()) }

    LaunchedEffect(Unit) {
        while (true) {
            activeCount = GlassPerfGate.activeLensLayerCount()
            buildMicros = GlassPerfGate.lastLensBuildMicros()
            delay(400L)
        }
    }

    val msText = String.format(Locale.US, "%.2f", buildMicros / 1000.0)
    val lensStatus = if (LocalAdvancedGlassEnabled.current) "ON" else "OFF"
    val hudShape = RoundedCornerShape(10.dp)
    Text(
        text = "GPU Lens ${msText}ms\nSlots $activeCount/${GlassPerfGate.MAX_ACTIVE_LENS_LAYERS} · $lensStatus · ${look.prefs.material.name}\nAPI ${Build.VERSION.SDK_INT}",
        style = MaterialTheme.typography.labelSmall.copy(
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Medium
        ),
        color = Color(0xFF8CFF98),
        modifier = modifier
            .clip(hudShape)
            .background(Color(0xC80A0C10))
            .border(0.75.dp, Color(0x558CFF98), hudShape)
            .padding(horizontal = 8.dp, vertical = 5.dp)
            .testTag("glass_debug_hud")
    )
}
