// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_row.dart
package app.novavpn.ui.design

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassIcons

/**
 * Single-select choice row showing a crisp accent checkmark when [selected] is true.
 */
@Composable
fun NovaChoiceRow(
    title: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    enabled: Boolean = true,
    badgeText: String? = null,
    focusRequester: FocusRequester? = null
) {
    val palette = NovaPalette.current
    NovaRow(
        title = title,
        subtitle = subtitle,
        icon = icon,
        iconTint = if (selected) palette.accent else (iconTint ?: palette.textSecondary),
        badgeText = badgeText,
        enabled = enabled,
        focusRequester = focusRequester,
        role = Role.RadioButton,
        modifier = modifier,
        onClick = onClick,
        trailing = {
            if (selected) {
                Icon(
                    imageVector = GlassIcons.Check,
                    contentDescription = null,
                    tint = palette.accent,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    )
}
