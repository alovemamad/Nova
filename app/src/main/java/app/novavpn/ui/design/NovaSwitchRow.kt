// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_row.dart
package app.novavpn.ui.design

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import app.novavpn.ui.glass.GlassSwitch
import app.novavpn.ui.glass.LocalIsTv

/**
 * Mornye switch toggle row using compact vertical padding (`12.dp`) and `48.dp` touch target.
 */
@Composable
fun NovaSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null
) {
    val isTv = LocalIsTv.current
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }

    NovaRow(
        title = title,
        subtitle = desc,
        icon = icon,
        iconTint = iconTint,
        enabled = enabled,
        compact = true,
        focusRequester = focusRequester,
        role = Role.Switch,
        modifier = modifier,
        onClick = if (enabled) {
            {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(!checked)
            }
        } else {
            null
        },
        trailing = {
            GlassSwitch(
                checked = checked,
                enabled = enabled,
                interactionSource = interactionSource,
                onCheckedChange = if (isTv || !enabled) {
                    null
                } else {
                    { next ->
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCheckedChange(next)
                    }
                }
            )
        }
    )
}
