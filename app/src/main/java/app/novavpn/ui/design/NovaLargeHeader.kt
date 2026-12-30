// Adapted from mornyeapp/Mornye (LGPL-3.0), widgets/large_header.dart
package app.novavpn.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.util.lerp as lerpFloat
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.tvFocusable

/**
 * Collapsible Mornye editorial page header:
 * `120.dp` expanded (`28.sp` bold title + optional subtitle/actions) smoothly collapsing to
 * `56.dp` (`20.sp` SemiBold title) as scroll progresses. Supports optional back button (`48.dp` target)
 * with RTL-mirrored chevron and TV D-pad focus.
 */
@Composable
fun NovaLargeHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    listState: LazyListState? = null,
    collapsedFraction: Float? = null,
    onBack: (() -> Unit)? = null,
    backContentDescription: String? = null,
    backFocusRequester: FocusRequester? = null,
    backTestTag: String = "settings_subpage_back",
    actions: (@Composable RowScope.() -> Unit)? = null
) {
    val palette = NovaPalette.current
    val computedFraction by remember(listState, collapsedFraction) {
        derivedStateOf {
            collapsedFraction?.coerceIn(0f, 1f) ?: run {
                val ls = listState ?: return@run 0f
                if (ls.firstVisibleItemIndex > 0) 1f
                else (ls.firstVisibleItemScrollOffset / 120f).coerceIn(0f, 1f)
            }
        }
    }

    val titleSizeSp = lerpFloat(
        NovaTokens.headerExpandedTitleSize.value,
        NovaTokens.headerCollapsedTitleSize.value,
        computedFraction
    )
    val fontSize = MaterialTheme.typography.headlineLarge.copy(
        fontSize = androidx.compose.ui.unit.TextUnit(titleSizeSp, androidx.compose.ui.unit.TextUnitType.Sp),
        lineHeight = androidx.compose.ui.unit.TextUnit(titleSizeSp * 1.18f, androidx.compose.ui.unit.TextUnitType.Sp),
        fontWeight = if (computedFraction > 0.5f) FontWeight.SemiBold else FontWeight.Bold
    )
    val topBarMinHeight = lerp(88.dp, 56.dp, computedFraction)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(
                minHeight = if (subtitle != null && onBack == null) {
                    lerp(NovaTokens.headerExpandedHeight, 60.dp, computedFraction)
                } else {
                    topBarMinHeight
                }
            )
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.Bottom
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                if (onBack != null) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .size(NovaTokens.minTouchTarget)
                            .tvFocusable(
                                shape = CircleShape,
                                scaleOnFocus = 1.06f,
                                focusRequester = backFocusRequester,
                                onClick = onBack
                            )
                            .testTag(backTestTag)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(palette.activeGroup()),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = GlassIcons.ChevronLeft,
                                contentDescription = backContentDescription,
                                tint = palette.textPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = if (onBack != null) 4.dp else 0.dp)
                ) {
                    Text(
                        text = title,
                        style = fontSize,
                        color = palette.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!subtitle.isNullOrBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (actions != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    content = actions
                )
            }
        }
    }
}
