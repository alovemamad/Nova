// Adapted from mornyeapp/Mornye (LGPL-3.0), motion/material_motion_route.dart
package app.novavpn.ui.glass

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.TransformOrigin
import androidx.navigation.NavBackStackEntry

/**
 * P8 Two-tier navigation route transitions:
 * - Reduced motion -> zero-duration snap.
 * - Low tier or `heroAnimations == false` -> standard horizontal slide + fade.
 * - High tier with `heroAnimations == true` -> spring-driven hero scale + fade + slide.
 * All durations & springs scale dynamically with [NovaMotion.speed] without breaking sheets/dialogs.
 */
@Immutable
data class MaterialMotionConfig(
    val heroAnimations: Boolean,
    val motionSpeed: Float,
    val reduceMotion: Boolean,
    val highTier: Boolean
) {
    val useHeroTransitions: Boolean
        get() = heroAnimations && !reduceMotion && highTier
}

@Composable
fun rememberMaterialMotionConfig(
    heroAnimations: Boolean,
    motionSpeed: Float,
    reduceMotion: Boolean,
    tier: GlassRenderTier = NovaGlassMaterial.currentTier()
): MaterialMotionConfig {
    val clampedSpeed = motionSpeed.coerceIn(0.5f, 2.0f)
    val highTier = tier != GlassRenderTier.FLAT_TRANSLUCENT
    return remember(heroAnimations, clampedSpeed, reduceMotion, highTier) {
        MaterialMotionConfig(
            heroAnimations = heroAnimations,
            motionSpeed = clampedSpeed,
            reduceMotion = reduceMotion,
            highTier = highTier
        )
    }
}

object MaterialMotionRoute {

    fun enterTransition(
        scope: AnimatedContentTransitionScope<NavBackStackEntry>,
        config: MaterialMotionConfig,
        forward: Boolean
    ): EnterTransition {
        if (config.reduceMotion) return EnterTransition.None
        val dir = if (forward) {
            AnimatedContentTransitionScope.SlideDirection.Start
        } else {
            AnimatedContentTransitionScope.SlideDirection.End
        }
        val speed = config.motionSpeed
        return if (config.useHeroTransitions) {
            val fadeSpec = NovaMotion.scaledTween<Float>(220, speed, easing = NovaMotion.easeOutCubic)
            scope.slideIntoContainer(
                towards = dir,
                animationSpec = NovaMotion.standard(speed),
                initialOffset = { (it * 0.14f).toInt() }
            ) + scaleIn(
                initialScale = 0.94f,
                transformOrigin = TransformOrigin.Center,
                animationSpec = NovaMotion.snappy(speed)
            ) + fadeIn(animationSpec = fadeSpec)
        } else {
            scope.slideIntoContainer(
                towards = dir,
                animationSpec = NovaMotion.scaledTween(280, speed)
            ) + fadeIn(animationSpec = NovaMotion.scaledTween(240, speed))
        }
    }

    fun exitTransition(
        scope: AnimatedContentTransitionScope<NavBackStackEntry>,
        config: MaterialMotionConfig,
        forward: Boolean
    ): ExitTransition {
        if (config.reduceMotion) return ExitTransition.None
        val dir = if (forward) {
            AnimatedContentTransitionScope.SlideDirection.Start
        } else {
            AnimatedContentTransitionScope.SlideDirection.End
        }
        val speed = config.motionSpeed
        return if (config.useHeroTransitions) {
            val fadeSpec = NovaMotion.scaledTween<Float>(170, speed)
            scope.slideOutOfContainer(
                towards = dir,
                animationSpec = NovaMotion.fast(speed),
                targetOffset = { (it * 0.10f).toInt() }
            ) + scaleOut(
                targetScale = 1.02f,
                transformOrigin = TransformOrigin.Center,
                animationSpec = NovaMotion.fast(speed)
            ) + fadeOut(animationSpec = fadeSpec)
        } else {
            scope.slideOutOfContainer(
                towards = dir,
                animationSpec = NovaMotion.scaledTween(240, speed)
            ) + fadeOut(animationSpec = NovaMotion.scaledTween(180, speed))
        }
    }

    fun popEnterTransition(
        scope: AnimatedContentTransitionScope<NavBackStackEntry>,
        config: MaterialMotionConfig
    ): EnterTransition = enterTransition(scope = scope, config = config, forward = false)

    fun popExitTransition(
        scope: AnimatedContentTransitionScope<NavBackStackEntry>,
        config: MaterialMotionConfig
    ): ExitTransition = exitTransition(scope = scope, config = config, forward = false)
}
