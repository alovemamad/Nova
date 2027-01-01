// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_row.dart
package app.novavpn.ui.design

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.tvFocusable

/**
 * Canonical Mornye list/settings row:
 * `20.dp` horizontal & `16.dp` (`12.dp` compact) vertical padding, `16.dp` icon-to-text gap,
 * `48.dp` minimum touch target, leading icon or circular [NovaStateBadge], value/badge/trailing,
 * `24.dp` RTL-mirrored chevron, busy spinner, and destructive styling.
 */
@Composable
fun NovaRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    useCircleBadge: Boolean = false,
    leadingContent: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    badgeText: String? = null,
    badgeColor: Color? = null,
    showChevron: Boolean = false,
    busy: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    compact: Boolean = false,
    focusRequester: FocusRequester? = null,
    role: Role = Role.Button,
    onClick: (() -> Unit)? = null
) {
    val palette = NovaPalette.current
    val shape = RoundedCornerShape(NovaTokens.radiusControl)
    val interactionSource = remember { MutableInteractionSource() }
    val verticalPad = if (compact) NovaTokens.rowPaddingVCompact else NovaTokens.rowPaddingV

    val interactiveMod = if (onClick != null && enabled && !busy) {
        modifier.tvFocusable(
            shape = shape,
            scaleOnFocus = 1.015f,
            enabled = true,
            role = role,
            interactionSource = interactionSource,
            indication = ripple(bounded = true, color = palette.accent),
            focusRequester = focusRequester,
            onClick = onClick
        )
    } else {
        modifier
    }

    val effectiveTitleColor = if (destructive) palette.red else palette.textPrimary
    val effectiveIconTint = if (destructive) palette.red else (iconTint ?: palette.accent)

    Row(
        modifier = interactiveMod
            .alpha(if (enabled) 1f else 0.55f)
            .fillMaxWidth()
            .defaultMinSize(minHeight = NovaTokens.minTouchTarget)
            .padding(horizontal = NovaTokens.rowPaddingH, vertical = verticalPad),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingContent != null) {
            leadingContent()
            Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
        } else if (icon != null) {
            if (useCircleBadge) {
                NovaStateBadge(
                    icon = icon,
                    tint = effectiveIconTint,
                    failure = destructive,
                    size = NovaTokens.badgeInlineSize
                )
            } else {
                Box(
                    modifier = Modifier.size(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = effectiveIconTint,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = effectiveTitleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        if (!value.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = palette.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (!badgeText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            GlassBadge(text = badgeText, color = badgeColor ?: palette.accent)
        }

        if (busy) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = palette.accent
            )
        } else if (trailing != null) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            trailing()
        } else if (showChevron) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            Icon(
                imageVector = GlassIcons.ChevronRight,
                contentDescription = null,
                tint = palette.textPrimary.copy(alpha = 0.72f),
                modifier = Modifier.size(NovaTokens.rowChevronSize)
            )
        }
    }
}
