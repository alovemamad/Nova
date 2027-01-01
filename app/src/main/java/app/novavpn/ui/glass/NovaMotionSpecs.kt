// Adapted from mornyeapp/Mornye (LGPL-3.0), motion/app_motion.dart
package app.novavpn.ui.glass

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import kotlin.math.PI
import kotlin.math.roundToInt

/**
 * Global Nova motion speed multiplier (0.5f..2.0f, default 1.0f).
 */
val LocalNovaMotionSpeed = compositionLocalOf { 1.0f }

object NovaMotion {
    val speed: Float
        @Composable get() = LocalNovaMotionSpeed.current.coerceIn(0.5f, 2.0f)

    // P9 Spring descriptors: durationMs / bounce (converted via dampingRatio = 1 - bounce, stiffness = (2π / T)^2)
    private fun springStiffness(durationMs: Int, speed: Float): Float {
        val safeSec = (durationMs.coerceAtLeast(1) / 1000.0)
        val base = (2.0 * PI / safeSec).let { it * it }
        val s = speed.coerceIn(0.5f, 2.0f)
        val invScale = 1.0 / s
        return (base / (invScale * invScale)).toFloat()
    }

    private fun springDampingRatio(bounce: Float): Float =
        (1f - bounce).coerceIn(0.05f, 1.5f)

    fun <T> scaledSpring(
        durationMs: Int,
        bounce: Float,
        speed: Float = 1.0f,
        visibilityThreshold: T? = null
    ): SpringSpec<T> = spring(
        dampingRatio = springDampingRatio(bounce),
        stiffness = springStiffness(durationMs, speed),
        visibilityThreshold = visibilityThreshold
    )

    fun <T> scaledTween(
        baseDurationMs: Int,
        speed: Float = 1.0f,
        delayMs: Int = 0,
        easing: Easing = easeInOutCubic
    ): TweenSpec<T> {
        val s = speed.coerceIn(0.5f, 2.0f)
        return tween(
            durationMillis = (baseDurationMs / s).roundToInt().coerceAtLeast(1),
            delayMillis = (delayMs / s).roundToInt().coerceAtLeast(0),
            easing = easing
        )
    }

    val easeInOutCubic: Easing = CubicBezierEasing(0.645f, 0.045f, 0.355f, 1.0f)
    val easeOutCubic: Easing = CubicBezierEasing(0.215f, 0.61f, 0.355f, 1.0f)

    // Canonical P9 springs (explicit speed overload for non-composable callers & tests)
    fun <T> fast(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(250, 0f, speed, visibilityThreshold)

    fun <T> standard(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(350, 0f, speed, visibilityThreshold)

    fun <T> slow(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(500, 0f, speed, visibilityThreshold)

    fun <T> snappy(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(350, 0.15f, speed, visibilityThreshold)

    fun <T> carry(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(480, 0.15f, speed, visibilityThreshold)

    fun <T> landing(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(500, 0.22f, speed, visibilityThreshold)

    fun <T> glassPress(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(300, 0.25f, speed, visibilityThreshold)

    fun <T> glassMorph(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(480, 0.22f, speed, visibilityThreshold)

    fun <T> effectsFast(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(150, 0f, speed, visibilityThreshold)

    fun <T> effects(speed: Float = 1f, visibilityThreshold: T? = null): SpringSpec<T> =
        scaledSpring(250, 0f, speed, visibilityThreshold)

    @Composable
    fun <T> fastSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        fast(speed, visibilityThreshold)

    @Composable
    fun <T> standardSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        standard(speed, visibilityThreshold)

    @Composable
    fun <T> slowSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        slow(speed, visibilityThreshold)

    @Composable
    fun <T> snappySpec(visibilityThreshold: T? = null): SpringSpec<T> =
        snappy(speed, visibilityThreshold)

    @Composable
    fun <T> carrySpec(visibilityThreshold: T? = null): SpringSpec<T> =
        carry(speed, visibilityThreshold)

    @Composable
    fun <T> landingSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        landing(speed, visibilityThreshold)

    @Composable
    fun <T> glassPressSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        glassPress(speed, visibilityThreshold)

    @Composable
    fun <T> glassMorphSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        glassMorph(speed, visibilityThreshold)

    @Composable
    fun <T> effectsFastSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        effectsFast(speed, visibilityThreshold)

    @Composable
    fun <T> effectsSpec(visibilityThreshold: T? = null): SpringSpec<T> =
        effects(speed, visibilityThreshold)
}
