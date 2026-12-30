// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_group.dart
package app.novavpn.ui.design

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

/**
 * Hairline `0.5.dp` divider matching Mornye inset-grouped row alignment (`56.dp` icon indent).
 */
@Composable
fun NovaDivider(
    modifier: Modifier = Modifier,
    insetStart: Dp = NovaTokens.rowIconDividerIndent,
    insetEnd: Dp = NovaTokens.rowPaddingH
) {
    val palette = NovaPalette.current
    HorizontalDivider(
        modifier = modifier.padding(start = insetStart, end = insetEnd),
        thickness = NovaTokens.hairlineWidth,
        color = palette.divider
    )
}
