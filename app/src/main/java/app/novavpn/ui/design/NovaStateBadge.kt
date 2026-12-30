// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/state_badge.dart
package app.novavpn.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp

/**
 * Circular Mornye StateBadge (`40.dp` inline category badge or `56.dp` page badge).
 */
@Composable
fun NovaStateBadge(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    tint: Color? = null,
    failure: Boolean = false,
    size: Dp = NovaTokens.badgeInlineSize
) {
    val palette = NovaPalette.current
    val resolvedTint = if (failure) palette.red else (tint ?: palette.accent)
    val bgAlpha = if (palette.isDark) 0.18f else 0.13f

    Box(
        modifier = modifier
            .clearAndSetSemantics {}
            .size(size)
            .clip(CircleShape)
            .background(resolvedTint.copy(alpha = bgAlpha)),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = resolvedTint,
            modifier = Modifier.size(size * 0.5f)
        )
    }
}
