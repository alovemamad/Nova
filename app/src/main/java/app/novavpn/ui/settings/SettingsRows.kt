// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.novavpn.ui.design.NovaDivider
import app.novavpn.ui.design.NovaGroup
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaRow
import app.novavpn.ui.design.NovaSegmentedRow
import app.novavpn.ui.design.NovaSliderRow
import app.novavpn.ui.design.NovaSwitchRow
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.MornyeMotion
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.tvReadOnlyFocusable
import com.example.R

/**
 * Brief accent wash/border applied to a settings row after jumping to it from search.
 */
@Composable
fun Modifier.settingsRowHighlight(highlighted: Boolean): Modifier {
    val palette = NovaPalette.current
    val bg by animateColorAsState(
        targetValue = if (highlighted) palette.accent.copy(alpha = 0.14f) else Color.Transparent,
        animationSpec = tween(durationMillis = if (highlighted) 180 else 450),
        label = "settings_row_highlight_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (highlighted) palette.accent.copy(alpha = 0.50f) else Color.Transparent,
        animationSpec = tween(durationMillis = if (highlighted) 180 else 450),
        label = "settings_row_highlight_border"
    )
    val shape = RoundedCornerShape(NovaTokens.radiusControl)
    return this
        .clip(shape)
        .background(bg, shape)
        .border(if (highlighted) 1.dp else 0.dp, borderColor, shape)
}

/**
 * Uniform Mornye grouped container (`28.dp` radius, flat card surface, clean section header).
 */
@Composable
fun SettingsGroupCard(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    NovaGroup(
        title = title,
        modifier = modifier,
        content = content
    )
}

/**
 * Clean flat Mornye sub-page top bar with `48.dp` circular back button and centered title.
 */
@Composable
fun SettingsSubPageTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    backFocusRequester: FocusRequester? = null
) {
    val palette = NovaPalette.current
    val circleShape = CircleShape
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(NovaTokens.minTouchTarget)
                .tvFocusable(
                    shape = circleShape,
                    scaleOnFocus = 1.06f,
                    focusRequester = backFocusRequester,
                    onClick = onBack
                )
                .testTag("settings_subpage_back")
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(circleShape)
                    .background(palette.activeGroup(), circleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.ChevronLeft,
                    contentDescription = stringResource(R.string.settings_back_cd),
                    tint = palette.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 60.dp)
        )
    }
}

/**
 * Uniform Mornye toggle row with optional short description.
 */
@Composable
fun SettingsToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
    focusRequester: FocusRequester? = null
) {
    NovaSwitchRow(
        title = title,
        checked = checked,
        onCheckedChange = onCheckedChange,
        desc = desc,
        icon = icon,
        iconTint = iconTint,
        enabled = enabled,
        focusRequester = focusRequester,
        modifier = modifier.settingsRowHighlight(highlighted)
    )
}

/**
 * Uniform segmented picker row for small option sets.
 */
@Composable
fun <T> SettingsSegmentedRow(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    highlighted: Boolean = false,
    segmentedModifier: Modifier = Modifier,
    firstOptionFocusRequester: FocusRequester? = null
) {
    NovaSegmentedRow(
        title = title,
        options = options,
        selected = selected,
        onSelect = onSelect,
        desc = desc,
        icon = icon,
        iconTint = iconTint,
        segmentedModifier = segmentedModifier,
        firstOptionFocusRequester = firstOptionFocusRequester,
        modifier = modifier.settingsRowHighlight(highlighted)
    )
}

/**
 * Uniform slider row with labels on both ends (startLabel / endLabel) and optional live badge.
 */
@Composable
fun SettingsSliderRow(
    title: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    startLabel: String,
    endLabel: String,
    modifier: Modifier = Modifier,
    valueLabel: String? = null,
    steps: Int = 0,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    highlighted: Boolean = false,
    sliderTestTag: String? = null,
    onValueChangeFinished: (() -> Unit)? = null,
    showValueBubbleOnDrag: Boolean = false,
    bubbleTextFormatter: ((Float) -> String)? = null,
    tickFractions: List<Float> = emptyList(),
    pillThumbStyle: Boolean = false
) {
    NovaSliderRow(
        title = title,
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        startLabel = startLabel,
        endLabel = endLabel,
        valueLabel = valueLabel,
        steps = steps,
        desc = desc,
        icon = icon,
        iconTint = iconTint,
        sliderTestTag = sliderTestTag,
        onValueChangeFinished = onValueChangeFinished,
        showValueBubbleOnDrag = showValueBubbleOnDrag,
        bubbleTextFormatter = bubbleTextFormatter,
        tickFractions = tickFractions,
        pillThumbStyle = pillThumbStyle,
        modifier = modifier.settingsRowHighlight(highlighted)
    )
}

/**
 * Uniform navigation/action link row with optional summary value, badge, and RTL-mirrored chevron.
 */
@Composable
fun SettingsLinkRow(
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    desc: String? = null,
    value: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    badgeText: String? = null,
    badgeColor: Color? = null,
    showChevron: Boolean = true,
    highlighted: Boolean = false,
    focusRequester: FocusRequester? = null,
    trailing: (@Composable () -> Unit)? = null
) {
    NovaRow(
        title = title,
        subtitle = desc,
        value = value,
        icon = icon,
        iconTint = iconTint,
        leadingContent = leadingContent,
        badgeText = badgeText,
        badgeColor = badgeColor,
        showChevron = showChevron,
        focusRequester = focusRequester,
        trailing = trailing,
        onClick = onClick,
        modifier = modifier.settingsRowHighlight(highlighted)
    )
}

/**
 * Uniform read-only info row with optional tap-to-copy.
 */
@Composable
fun SettingsInfoRow(
    title: String,
    value: String,
    modifier: Modifier = Modifier,
    desc: String? = null,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    copyable: Boolean = true,
    onCopied: ((String) -> Unit)? = null,
    highlighted: Boolean = false
) {
    val context = LocalContext.current
    val palette = NovaPalette.current
    val shape = RoundedCornerShape(NovaTokens.radiusControl)
    val canCopy = copyable && value.isNotBlank() && value != "—"
    val copyAction: () -> Unit = {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(title, value))
        onCopied?.invoke(context.getString(R.string.settings_copied_value, value))
    }

    val rowMod = if (canCopy) {
        modifier
            .settingsRowHighlight(highlighted)
            .tvFocusable(shape = shape, scaleOnFocus = 1.015f, role = Role.Button, onClick = copyAction)
    } else {
        modifier
            .settingsRowHighlight(highlighted)
            .tvReadOnlyFocusable(shape)
    }

    Row(
        modifier = rowMod
            .fillMaxWidth()
            .defaultMinSize(minHeight = NovaTokens.minTouchTarget)
            .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint ?: palette.secondaryAccent,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = palette.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!desc.isNullOrBlank()) {
                Text(
                    text = desc,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.textMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (canCopy) {
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            Icon(
                imageVector = GlassIcons.Copy,
                contentDescription = stringResource(R.string.settings_copy_value_cd),
                tint = palette.textPrimary.copy(alpha = 0.72f),
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * Progressive-disclosure collapsible group for Connection > Advanced and Appearance > Tab Bar.
 */
@Composable
fun SettingsCollapsibleGroup(
    groupId: String,
    title: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = NovaPalette.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val stateLabel = stringResource(
        if (expanded) R.string.settings_section_expanded else R.string.settings_section_collapsed
    )
    val chevronRot by animateFloatAsState(
        targetValue = accordionChevronRotation(expanded = expanded, isRtl = isRtl),
        animationSpec = MornyeMotion.glassMorph(),
        label = "collapsible_chevron_$groupId"
    )
    val headerShape = RoundedCornerShape(NovaTokens.radiusCard)

    NovaGroup(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = NovaTokens.minTouchTarget)
                .tvFocusable(
                    shape = headerShape,
                    scaleOnFocus = 1.015f,
                    role = Role.Button,
                    onClick = onToggle
                )
                .semantics {
                    stateDescription = stateLabel
                    contentDescription = "$title, $stateLabel"
                }
                .testTag("settings_group_$groupId")
                .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (expanded) palette.accent else palette.textSecondary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!summary.isNullOrBlank() && !expanded) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(NovaTokens.gapSm))
            Icon(
                imageVector = GlassIcons.ChevronRight,
                contentDescription = null,
                tint = palette.textSecondary,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = chevronRot }
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(220)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180)) + fadeOut(tween(140))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp)
            ) {
                NovaDivider()
                content()
            }
        }
    }
}

/**
 * Flat Mornye selectable pill used for small multi-choice controls (connect control, H3 opener).
 */
@Composable
fun SettingsChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = NovaPalette.current
    val shape = CircleShape
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = NovaTokens.minTouchTarget)
            .clip(shape)
            .background(if (selected) palette.accent.copy(alpha = 0.16f) else palette.elevated, shape)
            .border(
                width = if (selected) 1.dp else NovaTokens.hairlineWidth,
                color = if (selected) palette.accent else palette.divider,
                shape = shape
            )
            .tvFocusable(shape = shape, scaleOnFocus = 1.03f, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) palette.accent else palette.textSecondary,
            maxLines = 1
        )
    }
}

internal fun accordionChevronRotation(expanded: Boolean, isRtl: Boolean): Float =
    if (!expanded) 0f else if (isRtl) -90f else 90f
