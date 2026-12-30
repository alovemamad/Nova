// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.DigitMode
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.ui.design.NovaDivider
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlin.math.roundToInt

/**
 * Round 22 Mornye Appearance sub-page:
 * Clean flat live preview card + grouped settings for Color (Dynamic + 7 swatches),
 * Theme (System, Light, Dark, AMOLED), Language, Digits, Tab Bar opacity & scroll shrink, and Home Layout.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAppearancePage(
    settings: AppSettings,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }

    val itemIndexByRowId = remember {
        mapOf(
            SettingsRowIds.APP_DYNAMIC_COLOR to 2,
            SettingsRowIds.APP_ACCENT_TINT to 2,
            SettingsRowIds.APP_THEME to 3,
            SettingsRowIds.APP_LANGUAGE to 4,
            SettingsRowIds.APP_DIGITS to 5,
            SettingsRowIds.APP_GLASS_MATERIAL to 6,
            SettingsRowIds.APP_SHRINK_TAB_BAR to 6,
            SettingsRowIds.APP_CONNECT_CONTROL to 7,
            SettingsRowIds.APP_HOME_SPEED to 7,
            SettingsRowIds.APP_HOME_TIMER to 7,
            SettingsRowIds.APP_HOME_CARD to 7
        )
    }

    LaunchedEffect(scrollToRowId) {
        val target = scrollToRowId ?: return@LaunchedEffect
        val idx = itemIndexByRowId[target]
        if (idx != null) {
            listState.animateScrollToItem(idx)
        }
        onScrollHandled()
    }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "topbar") {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_appearance),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier.widthIn(max = contentMaxWidth)
            )
        }

        item(key = "preview") {
            AppearanceLivePreviewCard(
                settings = settings,
                modifier = Modifier
                    .widthIn(max = contentMaxWidth)
                    .testTag("settings_appearance_preview_card")
            )
        }

        // Color
        item(key = "group_color") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_color),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_dynamic_color),
                        desc = stringResource(
                            if (settings.dynamicColor) R.string.settings_dynamic_color_active
                            else R.string.settings_dynamic_color_inactive
                        ),
                        icon = GlassIcons.Palette,
                        checked = settings.dynamicColor,
                        onCheckedChange = { checked -> onUpdateSettings { it.copy(dynamicColor = checked) } },
                        highlighted = highlightedRowId == SettingsRowIds.APP_DYNAMIC_COLOR,
                        modifier = Modifier.testTag("settings_dynamic_color_switch")
                    )
                    if (settings.dynamicColor) {
                        val scheme = MaterialTheme.colorScheme
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = NovaTokens.rowIconDividerIndent, end = NovaTokens.rowPaddingH, bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(scheme.primary, scheme.secondary, scheme.tertiary, scheme.primaryContainer).forEach { dotColor ->
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(dotColor, CircleShape)
                                        .border(NovaTokens.hairlineWidth, palette.divider, CircleShape)
                                )
                            }
                        }
                    }
                } else {
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_dynamic_color),
                        desc = stringResource(R.string.settings_dynamic_color_requires_android_12),
                        icon = GlassIcons.Palette,
                        checked = false,
                        enabled = false,
                        onCheckedChange = {},
                        highlighted = highlightedRowId == SettingsRowIds.APP_DYNAMIC_COLOR,
                        modifier = Modifier.testTag("settings_dynamic_color_disabled_row")
                    )
                }

                NovaDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingsRowHighlight(highlightedRowId == SettingsRowIds.APP_ACCENT_TINT)
                        .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_accent_tint),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        NovaPalette.sevenAccents.forEach { tint ->
                            val (primaryTint, _) = NovaPalette.accentPair(tint, palette.isDark)
                            val selected = settings.glass.tint == tint && !look.dynamicColor
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(primaryTint.copy(alpha = if (look.dynamicColor) 0.45f else 1f), CircleShape)
                                    .border(
                                        width = if (selected) 2.2.dp else NovaTokens.hairlineWidth,
                                        color = if (selected) palette.textPrimary else palette.divider,
                                        shape = CircleShape
                                    )
                                    .tvFocusable(shape = CircleShape, scaleOnFocus = 1.10f) {
                                        onUpdateSettings {
                                            it.copy(
                                                dynamicColor = false,
                                                glass = it.glass.copy(
                                                    tint = tint,
                                                    wallpaperSyncTheme = false
                                                )
                                            )
                                        }
                                    }
                                    .testTag("settings_accent_swatch_${tint.name.lowercase()}")
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = GlassIcons.Check,
                                        contentDescription = tint.name,
                                        tint = Color.White,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Theme (System, Light, Dark, AMOLED)
        item(key = "group_theme") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_theme),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_theme),
                    options = listOf(
                        AppThemeMode.SYSTEM to stringResource(R.string.settings_system),
                        AppThemeMode.LIGHT to stringResource(R.string.settings_light),
                        AppThemeMode.DARK to stringResource(R.string.settings_dark),
                        AppThemeMode.AMOLED to stringResource(R.string.settings_amoled)
                    ),
                    selected = settings.themeMode,
                    onSelect = { m -> onUpdateSettings { it.copy(themeMode = m) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_THEME,
                    segmentedModifier = Modifier.testTag("settings_theme_segmented")
                )
            }
        }

        // Language
        item(key = "group_language") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_language),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_language),
                    options = listOf(
                        AppLanguage.SYSTEM to stringResource(R.string.settings_system),
                        AppLanguage.EN to "English",
                        AppLanguage.FA to "فارسی"
                    ),
                    selected = settings.language,
                    onSelect = { l -> onUpdateSettings { it.copy(language = l) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_LANGUAGE,
                    segmentedModifier = Modifier.testTag("settings_language_segmented")
                )
            }
        }

        // Digits
        item(key = "group_digits") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_digits),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_digits),
                    options = listOf(
                        DigitMode.LOCALE to stringResource(R.string.settings_auto),
                        DigitMode.LATIN to "123",
                        DigitMode.PERSIAN to "۱۲۳"
                    ),
                    selected = settings.digitMode,
                    onSelect = { d -> onUpdateSettings { it.copy(digitMode = d) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_DIGITS
                )
            }
        }

        // Tab Bar (restrained floating glass opacity + compact on scroll)
        item(key = "group_tab_bar") {
            val matOrder = listOf(GlassMaterial.CLEAR, GlassMaterial.REGULAR, GlassMaterial.TINTED)
            val matIndex = matOrder.indexOf(settings.glass.material).coerceAtLeast(0)
            val matLabel = when (settings.glass.material) {
                GlassMaterial.CLEAR -> stringResource(R.string.settings_clear)
                GlassMaterial.REGULAR -> stringResource(R.string.settings_regular)
                GlassMaterial.TINTED -> stringResource(R.string.settings_tinted)
            }
            SettingsGroupCard(
                title = stringResource(R.string.settings_tab_bar_opacity),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSliderRow(
                    title = stringResource(R.string.settings_tab_bar_opacity),
                    desc = stringResource(R.string.settings_glass_clarity_slider),
                    icon = GlassIcons.Sparkles,
                    value = matIndex.toFloat(),
                    onValueChange = { raw ->
                        val picked = matOrder[raw.roundToInt().coerceIn(0, matOrder.lastIndex)]
                        if (picked != settings.glass.material) {
                            onUpdateSettings { it.copy(glass = it.glass.copy(material = picked)) }
                        }
                    },
                    valueRange = 0f..2f,
                    steps = 1,
                    startLabel = stringResource(R.string.settings_clear),
                    endLabel = stringResource(R.string.settings_tinted),
                    valueLabel = matLabel,
                    highlighted = highlightedRowId == SettingsRowIds.APP_GLASS_MATERIAL,
                    sliderTestTag = "settings_glass_material_slider"
                )
                NovaDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_shrink_tab_bar),
                    icon = GlassIcons.Dock,
                    checked = settings.glass.shrinkTabBar,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(shrinkTabBar = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_SHRINK_TAB_BAR
                )
            }
        }

        // Layout
        item(key = "group_layout") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_layout),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingsRowHighlight(highlightedRowId == SettingsRowIds.APP_CONNECT_CONTROL)
                        .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_connect_control),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = palette.textPrimary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GlassConnectControl.entries.forEach { ctrl ->
                            SettingsChoicePill(
                                label = ctrl.name.replace("_", " ").lowercase().replaceFirstChar(Char::uppercase),
                                selected = settings.glass.connectControl == ctrl,
                                onClick = { onUpdateSettings { it.copy(glass = it.glass.copy(connectControl = ctrl)) } }
                            )
                        }
                    }
                }
                NovaDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_speed),
                    icon = GlassIcons.Speed,
                    checked = settings.glass.homeSpeed,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeSpeed = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_SPEED
                )
                NovaDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_timer),
                    icon = GlassIcons.Timer,
                    checked = settings.glass.homeTimer,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeTimer = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_TIMER
                )
                NovaDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_card),
                    icon = GlassIcons.Routing,
                    checked = settings.glass.homeCard,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeCard = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_CARD
                )
            }
        }
    }
}

@Composable
private fun AppearanceLivePreviewCard(
    settings: AppSettings,
    modifier: Modifier = Modifier
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val frameShape = RoundedCornerShape(NovaTokens.radiusGroup)
    val cardShape = RoundedCornerShape(NovaTokens.radiusCard)
    val activeChipTint = palette.accent.copy(alpha = if (palette.isDark) 0.20f else 0.12f)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(frameShape)
            .background(palette.background, frameShape)
            .border(NovaTokens.hairlineWidth, palette.divider, frameShape)
            .padding(NovaTokens.gapMd),
        verticalArrangement = Arrangement.spacedBy(NovaTokens.gapMd)
    ) {
        // Flat inset-grouped sample card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(cardShape)
                .background(palette.card, cardShape)
                .padding(horizontal = NovaTokens.gapMd, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.home_brand_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = palette.textPrimary
                )
                GlassBadge(
                    text = fmtDigits("42 ms"),
                    color = palette.accent
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(activeChipTint, CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(palette.accent)
                    )
                    Text(
                        text = stringResource(R.string.settings_appearance_preview_pill),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accent
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (settings.glass.homeSpeed) {
                    Text(
                        text = fmtDigits("↓ 12.4"),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
                if (settings.glass.homeTimer) {
                    Text(
                        text = fmtDigits("01:24"),
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.textSecondary
                    )
                }
            }
        }

        // Restrained floating tab bar preview showing Tab Bar opacity
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(look.pillSurface, CircleShape)
                .border(NovaTokens.hairlineWidth, palette.divider, CircleShape)
                .padding(horizontal = 6.dp, vertical = if (settings.glass.shrinkTabBar) 4.dp else 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PreviewTabChip(
                icon = GlassIcons.House,
                label = stringResource(R.string.settings_appearance_preview_home),
                active = true
            )
            PreviewTabChip(
                icon = GlassIcons.Server,
                label = stringResource(R.string.settings_appearance_preview_profiles),
                active = false
            )
            PreviewTabChip(
                icon = GlassIcons.Gear,
                label = stringResource(R.string.settings_appearance_preview_settings),
                active = false
            )
        }
    }
}

@Composable
private fun PreviewTabChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (active) look.thumb else Color.Transparent, CircleShape)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (active) palette.accent else palette.textSecondary,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) palette.accent else palette.textSecondary,
            modifier = Modifier.alpha(if (active) 1f else 0.85f)
        )
    }
}
