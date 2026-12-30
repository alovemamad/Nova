// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_category_row.dart
package app.novavpn.ui.design

import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * Top-level Settings category row inspired by Mornye `SettingsCategoryRow`:
 * `40.dp` circular [NovaStateBadge], title + optional inline trailing/badge, max 2-line description,
 * `24.dp` RTL-mirrored chevron, and `64.dp` minimum height.
 */
@Composable
fun NovaCategoryRow(
    title: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    iconTint: Color? = null,
    titleTrailing: (@Composable () -> Unit)? = null,
    badgeText: String? = null,
    badgeColor: Color? = null,
    focusRequester: FocusRequester? = null
) {
    val palette = NovaPalette.current
    val shape = RoundedCornerShape(NovaTokens.radiusControl)
    val interactionSource = remember { MutableInteractionSource() }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = NovaTokens.categoryMinHeight)
            .tvFocusable(
                shape = shape,
                scaleOnFocus = 1.015f,
                role = Role.Button,
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = palette.accent),
                focusRequester = focusRequester,
                onClick = onClick
            )
            .padding(
                start = NovaTokens.gapLg,
                end = NovaTokens.gapMd,
                top = NovaTokens.gapMd,
                bottom = NovaTokens.gapMd
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        NovaStateBadge(
            icon = icon,
            tint = iconTint ?: palette.accent,
            size = NovaTokens.badgeInlineSize
        )
        Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (titleTrailing != null) {
                    Spacer(modifier = Modifier.width(NovaTokens.gapSm))
                    titleTrailing()
                }
            }
            if (!description.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!badgeText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            GlassBadge(text = badgeText, color = badgeColor ?: palette.accent)
        }
        Spacer(modifier = Modifier.width(NovaTokens.gapSm))
        Icon(
            imageVector = GlassIcons.ChevronRight,
            contentDescription = null,
            tint = palette.textSecondary,
            modifier = Modifier.size(NovaTokens.rowChevronSize)
        )
    }
}
