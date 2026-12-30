// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/section_header.dart
package app.novavpn.ui.design

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Clean Mornye-style section header placed above an inset-grouped [NovaGroup].
 */
@Composable
fun NovaSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: String? = null,
    useAccent: Boolean = false
) {
    val palette = NovaPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = NovaTokens.rowPaddingH,
                end = NovaTokens.rowPaddingH,
                top = NovaTokens.sectionHeaderTopPadding,
                bottom = NovaTokens.sectionHeaderBottomPadding
            ),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = if (useAccent) palette.accent else palette.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = palette.textMuted,
                maxLines = 1,
                modifier = Modifier.padding(start = 8.dp)
            )
        }
    }
}
