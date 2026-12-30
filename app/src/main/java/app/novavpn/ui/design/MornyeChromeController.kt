// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/mornye_bottom_bar.dart
package app.novavpn.ui.design

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Controls bottom navigation chrome collapse on deliberate vertical drags.
 * Minimizes the floating tab bar after >= 28dp of downward scroll, and expands
 * smoothly when returning near the top (<= 12dp) or on deliberate upward scroll.
 */
@Stable
class MornyeChromeController(
    private val collapseThresholdDp: Float = 28f,
    private val topExpandThresholdDp: Float = 12f
) {
    private val _collapsedFlow = MutableStateFlow(false)
    val collapsedFlow: StateFlow<Boolean> = _collapsedFlow.asStateFlow()

    var isCollapsed: Boolean by mutableStateOf(false)
        private set

    private var downwardDistancePx: Float = 0f
    private var upwardDistancePx: Float = 0f

    fun expand() {
        downwardDistancePx = 0f
        upwardDistancePx = 0f
        if (isCollapsed) {
            isCollapsed = false
            _collapsedFlow.value = false
        }
    }

    fun collapse() {
        downwardDistancePx = 0f
        upwardDistancePx = 0f
        if (!isCollapsed) {
            isCollapsed = true
            _collapsedFlow.value = true
        }
    }

    fun resetDragAccumulator() {
        downwardDistancePx = 0f
        upwardDistancePx = 0f
    }

    /**
     * Feed vertical scroll progression in pixels.
     *
     * @param deltaYPx Positive when scrolling down (content moving up), negative when scrolling up.
     * @param topOffsetPx Current distance from top of scrollable content in pixels (>= 0).
     * @param density Screen density (`LocalDensity.current.density`).
     * @param isOutOfRange True during overscroll/bounce; ignored when true.
     * @return Updated [isCollapsed] state.
     */
    fun onVerticalScroll(
        deltaYPx: Float,
        topOffsetPx: Float,
        density: Float = 1f,
        isOutOfRange: Boolean = false
    ): Boolean {
        val safeDensity = density.coerceAtLeast(0.5f)
        val topPx = topExpandThresholdDp * safeDensity
        if (topOffsetPx <= topPx) {
            expand()
            return isCollapsed
        }
        if (isOutOfRange || deltaYPx == 0f) {
            return isCollapsed
        }
        val collapsePx = collapseThresholdDp * safeDensity
        val expandPx = (collapseThresholdDp * 0.5f) * safeDensity
        if (deltaYPx > 0f) {
            upwardDistancePx = 0f
            downwardDistancePx += deltaYPx
            if (downwardDistancePx >= collapsePx) {
                collapse()
            }
        } else {
            downwardDistancePx = 0f
            upwardDistancePx += -deltaYPx
            if (upwardDistancePx >= expandPx) {
                expand()
            }
        }
        return isCollapsed
    }
}
