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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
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
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSwitch
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.liquidGlass
import app.novavpn.ui.glass.mornyeGlassRim
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.tvReadOnlyFocusable
import com.example.R

/**
 * Brief accent wash/border applied to a settings row after jumping to it from search.
 */
@Composable
fun Modifier.settingsRowHighlight(highlighted: Boolean): Modifier {
    val look = LocalGlassLook.current
    val bg by animateColorAsState(
        targetValue = if (highlighted) look.accent.copy(alpha = 0.16f) else Color.Transparent,
        animationSpec = tween(durationMillis = if (highlighted) 180 else 450),
        label = "settings_row_highlight_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (highlighted) look.accent.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(durationMillis = if (highlighted) 180 else 450),
        label = "settings_row_highlight_border"
    )
    val shape = RoundedCornerShape(14.dp)
    return this
        .clip(shape)
        .background(bg, shape)
        .border(if (highlighted) 1.dp else 0.dp, borderColor, shape)
}

@Composable
private fun SettingsIconBadge(
    icon: ImageVector,
    tint: Color
) {
    // Authentic Mornye style: clean naked vector glyph directly on the card surface (no boxed background).
    Box(
        modifier = Modifier.size(28.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(22.dp)
        )
    }
}

/**
 * Uniform grouped card container with small section header matching Nova's glass visual identity.
 */
@Composable
fun SettingsGroupCard(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    Column(modifier = modifier.fillMaxWidth()) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = look.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp)
            )
        }
        GlassCard(
            cornerRadius = app.novavpn.ui.glass.MornyeTokens.radiusCard,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                content = content
            )
        }
    }
}

/**
 * H2: Glassmorphic top bar for dedicated category sub-pages with RTL-mirrored back chevron.
 */
@Composable
fun SettingsSubPageTopBar(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    backFocusRequester: FocusRequester? = null
) {
    val look = LocalGlassLook.current
    val circleShape = androidx.compose.foundation.shape.CircleShape
    // Exact Mornye sub-page chrome: floating circular frosted back button + centered clean title.
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .size(48.dp)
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
                    .size(42.dp)
                    .liquidGlass(
                        shape = circleShape,
                        elevated = true,
                        backdrop = LocalGlassChrome.current?.wall
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = GlassIcons.ChevronLeft,
                    contentDescription = stringResource(R.string.settings_back_cd),
                    tint = look.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = look.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 60.dp)
        )
    }
}

/**
 * H3: Uniform toggle row with optional short description (<= 2 lines).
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
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val haptic = LocalHapticFeedback.current
    val shape = RoundedCornerShape(14.dp)

    val rowClickMod = if (enabled) {
        modifier
            .settingsRowHighlight(highlighted)
            .tvFocusable(
                shape = shape,
                scaleOnFocus = 1.02f,
                role = Role.Switch,
                focusRequester = focusRequester,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(!checked)
                }
            )
    } else {
        modifier
            .settingsRowHighlight(highlighted)
            .alpha(0.55f)
    }

    Row(
        modifier = rowClickMod
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            SettingsIconBadge(icon = icon, tint = iconTint ?: look.accent)
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = look.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!desc.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        GlassSwitch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = if (isTv || !enabled) {
                null
            } else {
                {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(it)
                }
            }
        )
    }
}

/**
 * H3: Uniform segmented picker row for small option sets.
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
    val look = LocalGlassLook.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowHighlight(highlighted)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                SettingsIconBadge(icon = icon, tint = iconTint ?: look.accent)
                Spacer(modifier = Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = look.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!desc.isNullOrBlank()) {
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = look.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        GlassSegmented(
            options = options,
            selected = selected,
            onSelect = onSelect,
            modifier = segmentedModifier,
            firstOptionFocusRequester = firstOptionFocusRequester
        )
    }
}

/**
 * H3: Uniform slider row with labels on both ends (startLabel / endLabel) and optional current value badge.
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
    sliderTestTag: String? = null
) {
    val look = LocalGlassLook.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowHighlight(highlighted)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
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
                if (icon != null) {
                    SettingsIconBadge(icon = icon, tint = iconTint ?: look.accent)
                    Spacer(modifier = Modifier.width(12.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!desc.isNullOrBlank()) {
                        Text(
                            text = desc,
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            if (!valueLabel.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(8.dp))
                GlassBadge(text = valueLabel, color = look.accent)
            }
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = look.accent,
                inactiveTrackColor = look.fill,
                activeTickColor = look.accent.copy(alpha = 0.5f),
                inactiveTickColor = Color.Transparent
            ),
            modifier = Modifier
                .fillMaxWidth()
                .then(if (sliderTestTag != null) Modifier.testTag(sliderTestTag) else Modifier)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = startLabel,
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted
            )
            Text(
                text = endLabel,
                style = MaterialTheme.typography.labelSmall,
                color = look.textMuted
            )
        }
    }
}

/**
 * H3: Uniform navigation/action link row with optional summary value, badge, and RTL-mirrored chevron.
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
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .settingsRowHighlight(highlighted)
            .tvFocusable(
                shape = shape,
                scaleOnFocus = 1.02f,
                role = Role.Button,
                focusRequester = focusRequester,
                onClick = onClick
            )
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (leadingContent != null) {
            leadingContent()
            Spacer(modifier = Modifier.width(12.dp))
        } else if (icon != null) {
            SettingsIconBadge(icon = icon, tint = iconTint ?: look.accent)
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = look.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            val subtitle = desc?.takeIf { it.isNotBlank() }
            if (subtitle != null) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!value.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = look.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!badgeText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            GlassBadge(text = badgeText, color = badgeColor ?: look.accent)
        }
        if (trailing != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailing()
        } else if (showChevron) {
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = GlassIcons.ChevronRight,
                contentDescription = null,
                tint = look.textMuted,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/**
 * H3: Uniform read-only info row with optional tap-to-copy.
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
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(14.dp)
    val canCopy = copyable && value.isNotBlank() && value != "—"
    val copyAction: () -> Unit = {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(title, value))
        onCopied?.invoke(context.getString(R.string.settings_copied_value, value))
    }

    val rowMod = if (canCopy) {
        modifier
            .settingsRowHighlight(highlighted)
            .tvFocusable(shape = shape, scaleOnFocus = 1.02f, role = Role.Button, onClick = copyAction)
    } else {
        modifier
            .settingsRowHighlight(highlighted)
            .tvReadOnlyFocusable(shape)
    }

    Row(
        modifier = rowMod
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            SettingsIconBadge(icon = icon, tint = iconTint ?: look.secondaryAccent)
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = look.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall,
                color = look.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!desc.isNullOrBlank()) {
                Text(
                    text = desc,
                    style = MaterialTheme.typography.labelSmall,
                    color = look.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (canCopy) {
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = GlassIcons.Copy,
                contentDescription = stringResource(R.string.settings_copy_value_cd),
                tint = look.textMuted,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * Progressive-disclosure collapsible group used for H4 "Advanced effects" and H5 "Advanced".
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
    val look = LocalGlassLook.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val stateLabel = stringResource(
        if (expanded) R.string.settings_section_expanded else R.string.settings_section_collapsed
    )
    val chevronRot by animateFloatAsState(
        targetValue = accordionChevronRotation(expanded = expanded, isRtl = isRtl),
        animationSpec = app.novavpn.ui.glass.MornyeMotion.glassMorph(),
        label = "collapsible_chevron_$groupId"
    )
    val headerShape = app.novavpn.ui.glass.mornyeSquircle(18.dp)

    GlassCard(modifier = modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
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
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SettingsIconBadge(
                    icon = icon,
                    tint = if (expanded) look.accent else look.textSecondary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!summary.isNullOrBlank() && !expanded) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = GlassIcons.ChevronRight,
                    contentDescription = null,
                    tint = look.textSecondary,
                    modifier = Modifier
                        .size(18.dp)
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
                    GlassDivider()
                    content()
                }
            }
        }
    }
}

/**
 * Shared selectable pill used for small multi-choice controls (connect control, H3 opener).
 */
@Composable
fun SettingsChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(shape)
            .background(if (selected) look.accent.copy(alpha = 0.24f) else look.pillSurface)
            .glassHighlight(shape, look.highlight.copy(alpha = if (selected) 0.72f else 0.52f), 0.7.dp)
            .mornyeGlassRim(shape = shape, isDark = look.isDark, strokeWidth = 0.75.dp)
            .border(
                width = 0.9.dp,
                color = if (selected) look.accent.copy(alpha = 0.70f) else look.cardBorder,
                shape = shape
            )
            .tvFocusable(shape = shape, scaleOnFocus = 1.04f, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) look.textPrimary else look.textSecondary,
            maxLines = 1
        )
    }
}

internal fun accordionChevronRotation(expanded: Boolean, isRtl: Boolean): Float =
    if (!expanded) 0f else if (isRtl) -90f else 90f
