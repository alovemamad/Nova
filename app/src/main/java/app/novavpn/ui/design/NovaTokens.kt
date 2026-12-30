// Adapted from mornyeapp/Mornye (LGPL-3.0), theme/app_tokens.dart
package app.novavpn.ui.design

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Canonical Round 22 Mornye design tokens for Nova VPN.
 * Flat grouped hierarchy with restrained glass reserved exclusively for
 * floating navigation chrome, modal sheets, and dialogs.
 */
object NovaTokens {
    // Radii
    val radiusBadge: Dp = 6.dp
    val radiusThumb: Dp = 8.dp
    val radiusCover: Dp = 12.dp
    val radiusControl: Dp = 16.dp
    val radiusCard: Dp = 20.dp
    val radiusGroup: Dp = 28.dp
    val radiusSheet: Dp = 28.dp

    // Spacing scale
    val gapXs: Dp = 4.dp
    val gapSm: Dp = 8.dp
    val gapMd: Dp = 12.dp
    val gapLg: Dp = 16.dp
    val gapXl: Dp = 24.dp

    // Row & grouped-list geometry
    val rowPaddingH: Dp = 20.dp
    val rowPaddingV: Dp = 16.dp
    val rowPaddingVCompact: Dp = 12.dp
    val rowIconGap: Dp = 16.dp
    val rowIconDividerIndent: Dp = 56.dp
    val rowCategoryDividerIndent: Dp = 76.dp
    val rowChevronSize: Dp = 24.dp
    val minTouchTarget: Dp = 48.dp
    val hairlineWidth: Dp = 0.5.dp

    // Category row & state badges
    val categoryMinHeight: Dp = 64.dp
    val badgeInlineSize: Dp = 40.dp
    val badgePageSize: Dp = 56.dp

    // Header & chrome geometry
    val headerExpandedHeight: Dp = 120.dp
    val headerExpandedTitleSize: TextUnit = 28.sp
    val headerCollapsedTitleSize: TextUnit = 20.sp
    val sectionHeaderTopPadding: Dp = 24.dp
    val sectionHeaderBottomPadding: Dp = 8.dp

    // Floating tab bar collapse mechanics
    val tabBarCompactSize: Dp = 52.dp
    val tabBarCollapseDragDistance: Dp = 28.dp
    val tabBarTopExpandThreshold: Dp = 12.dp

    // Motion timings
    const val motionFastMs: Int = 150
    const val motionMediumMs: Int = 250
    const val motionSlowMs: Int = 400

    fun <T> fastSpring(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 620f
    )

    fun <T> standardSpring(): SpringSpec<T> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 380f
    )

    fun <T> gentleSpring(): SpringSpec<T> = spring(
        dampingRatio = 0.85f,
        stiffness = 320f
    )
}
