package app.novavpn.ui.glass

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Shared compact spacing tokens for phone/tablet UI (NOVA-ROUND6 R3).
 * Keep TV layouts generous by selecting the larger spacing when [LocalIsTv] is true.
 */
object NovaSpacing {
    val xs: Dp = 4.dp
    val s: Dp = 8.dp
    val m: Dp = 12.dp
    val l: Dp = 16.dp

    val screenHorizontal: Dp = 16.dp
    val cardGap: Dp = 8.dp
    val cardGapRelaxed: Dp = 10.dp
    val cardPaddingHorizontal: Dp = 12.dp
    val cardPaddingVertical: Dp = 12.dp
    val rowVertical: Dp = 10.dp
    val sectionTop: Dp = 12.dp
}
