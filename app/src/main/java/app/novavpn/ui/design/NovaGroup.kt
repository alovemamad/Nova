// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/settings_group.dart
package app.novavpn.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Flat Mornye inset-grouped container (`28.dp` corner radius by default, zero glass blur).
 * Automatically adapts to sheet elevation via [NovaPalette.activeGroup].
 */
@Composable
fun NovaGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    trailing: String? = null,
    cornerRadius: Dp = NovaTokens.radiusGroup,
    containerColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = NovaPalette.current
    val resolvedBg = containerColor ?: palette.activeGroup()
    val shape = RoundedCornerShape(cornerRadius)

    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            NovaSectionHeader(
                title = title,
                trailing = trailing,
                modifier = Modifier.padding(top = 0.dp)
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(resolvedBg, shape)
                .padding(vertical = NovaTokens.gapXs),
            content = content
        )
    }
}
