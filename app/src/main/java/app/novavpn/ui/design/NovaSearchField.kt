// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/search_field.dart
package app.novavpn.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.novavpn.ui.glass.GlassIcons

/**
 * Clean flat Mornye rounded search capsule (`48.dp` clear button target, zero glass blur).
 */
@Composable
fun NovaSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    clearContentDescription: String? = null,
    inputTestTag: String? = null,
    clearTestTag: String? = null
) {
    val palette = NovaPalette.current
    val shape = CircleShape

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(palette.activeGroup(), shape)
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = { Text(placeholder, color = palette.textMuted) },
            leadingIcon = {
                Icon(
                    imageVector = GlassIcons.Search,
                    contentDescription = null,
                    tint = palette.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(
                        onClick = { onQueryChange("") },
                        modifier = Modifier
                            .size(NovaTokens.minTouchTarget)
                            .then(if (clearTestTag != null) Modifier.testTag(clearTestTag) else Modifier)
                    ) {
                        Icon(
                            imageVector = GlassIcons.Close,
                            contentDescription = clearContentDescription,
                            tint = palette.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            },
            singleLine = true,
            shape = shape,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = palette.textPrimary,
                unfocusedTextColor = palette.textPrimary,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent,
                cursorColor = palette.accent,
                focusedBorderColor = palette.accent.copy(alpha = 0.55f),
                unfocusedBorderColor = Color.Transparent
            ),
            modifier = Modifier
                .fillMaxWidth()
                .then(if (inputTestTag != null) Modifier.testTag(inputTestTag) else Modifier)
        )
    }
}
