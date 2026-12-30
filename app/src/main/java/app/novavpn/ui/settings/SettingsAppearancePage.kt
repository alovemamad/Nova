// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.os.Build
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.novavpn.domain.model.AdvancedGlassMode
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.DigitMode
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassTint
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.liquidGlass
import app.novavpn.ui.glass.mornyeGlassRim
import app.novavpn.ui.glass.resolveGlassTintColor
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.wallpaperGlowPair
import app.novavpn.ui.glass.wallpaperStops
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import kotlin.math.roundToInt

/**
 * H4: Dedicated Appearance sub-page with live preview card at top,
 * structured headers (Color, Theme, Language, Digits, Glass, Background, Layout),
 * and collapsed "Advanced effects" progressive-disclosure group.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAppearancePage(
    settings: AppSettings,
    wallpaperIds: List<String>,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onOpenWallpaperSheet: () -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }
    var advancedEffectsExpanded by rememberSaveable { mutableStateOf(false) }

    val itemIndexByRowId = remember {
        mapOf(
            SettingsRowIds.APP_DYNAMIC_COLOR to 2,
            SettingsRowIds.APP_ACCENT_TINT to 2,
            SettingsRowIds.APP_THEME to 3,
            SettingsRowIds.APP_LANGUAGE to 4,
            SettingsRowIds.APP_DIGITS to 5,
            SettingsRowIds.APP_GLASS_MATERIAL to 6,
            SettingsRowIds.APP_REDUCE_TRANSPARENCY to 6,
            SettingsRowIds.APP_GLASS_LISTS to 6,
            SettingsRowIds.APP_ADVANCED_GLASS to 6,
            SettingsRowIds.APP_WALLPAPER to 7,
            SettingsRowIds.APP_CONNECT_CONTROL to 8,
            SettingsRowIds.APP_HOME_SPEED to 8,
            SettingsRowIds.APP_HOME_TIMER to 8,
            SettingsRowIds.APP_HOME_CARD to 8,
            SettingsRowIds.APP_MOTION_TILT to 9,
            SettingsRowIds.APP_SHRINK_TAB_BAR to 9
        )
    }

    LaunchedEffect(scrollToRowId) {
        val target = scrollToRowId ?: return@LaunchedEffect
        if (target == SettingsRowIds.APP_MOTION_TILT || target == SettingsRowIds.APP_SHRINK_TAB_BAR) {
            advancedEffectsExpanded = true
        }
        val idx = itemIndexByRowId[target]
        if (idx != null) {
            listState.animateScrollToItem(idx)
        }
        onScrollHandled()
    }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { backFocus.requestFocus() }
    }

    val hasSelectedPhoto = settings.glass.wallpaperImage.isNotBlank() &&
        settings.glass.wallpaperImage in wallpaperIds
    val photoSyncActive = hasSelectedPhoto &&
        settings.glass.wallpaperSyncTheme &&
        look.wallpaperTheme?.isActive == true &&
        look.wallpaperTheme.accent.isSpecified

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "topbar") {
            SettingsSubPageTopBar(
                title = stringResource(R.string.settings_cat_appearance),
                onBack = onBack,
                backFocusRequester = backFocus,
                modifier = Modifier.widthIn(max = contentMaxWidth)
            )
        }

        // H4: Live preview card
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
                    if (settings.dynamicColor && photoSyncActive) {
                        Text(
                            text = stringResource(R.string.settings_dynamic_color_photo_override_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textMuted,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 62.dp, end = 16.dp, bottom = 6.dp)
                        )
                    }
                    if (settings.dynamicColor) {
                        val scheme = MaterialTheme.colorScheme
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 62.dp, end = 16.dp, bottom = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(scheme.primary, scheme.secondary, scheme.tertiary, scheme.primaryContainer).forEach { dotColor ->
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(dotColor)
                                        .border(1.dp, look.rimHi, CircleShape)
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

                GlassDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingsRowHighlight(highlightedRowId == SettingsRowIds.APP_ACCENT_TINT)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_accent_tint),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val photoOverride = look.wallpaperTheme?.isActive == true &&
                            look.wallpaperTheme.accent.isSpecified &&
                            settings.glass.wallpaperSyncTheme
                        GlassTint.entries.forEach { tint ->
                            val (primaryTint, _) = resolveGlassTintColor(tint, look.isDark)
                            val selected = settings.glass.tint == tint && !look.dynamicColor && !photoOverride
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(primaryTint.copy(alpha = if (look.dynamicColor || photoOverride) 0.55f else 1f))
                                    .glassHighlight(CircleShape, Color.White.copy(alpha = 0.65f), 0.75.dp)
                                    .border(
                                        width = if (selected) 2.2.dp else 0.75.dp,
                                        color = if (selected) look.textPrimary.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.35f),
                                        shape = CircleShape
                                    )
                                    .tvFocusable(shape = CircleShape, scaleOnFocus = 1.12f) {
                                        onUpdateSettings {
                                            it.copy(
                                                dynamicColor = false,
                                                glass = it.glass.copy(
                                                    tint = tint,
                                                    wallpaperSyncTheme = if (photoOverride) false else it.glass.wallpaperSyncTheme
                                                )
                                            )
                                        }
                                    }
                            ) {
                                if (selected) {
                                    Icon(
                                        imageVector = GlassIcons.Check,
                                        contentDescription = null,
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

        // Theme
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
                        AppThemeMode.DARK to stringResource(R.string.settings_dark)
                    ),
                    selected = settings.themeMode,
                    onSelect = { m -> onUpdateSettings { it.copy(themeMode = m) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_THEME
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

        // Glass (material opacity slider mapped directly to existing GlassMaterial enum — zero DataStore changes)
        item(key = "group_glass") {
            val matOrder = listOf(GlassMaterial.CLEAR, GlassMaterial.REGULAR, GlassMaterial.TINTED)
            val matIndex = matOrder.indexOf(settings.glass.material).coerceAtLeast(0)
            val matLabel = when (settings.glass.material) {
                GlassMaterial.CLEAR -> stringResource(R.string.settings_clear)
                GlassMaterial.REGULAR -> stringResource(R.string.settings_regular)
                GlassMaterial.TINTED -> stringResource(R.string.settings_tinted)
            }
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_glass),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSliderRow(
                    title = stringResource(R.string.settings_glass_clarity_slider),
                    desc = stringResource(R.string.settings_glass_material),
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
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_reduce_transparency),
                    icon = GlassIcons.Sparkles,
                    checked = settings.glass.reduceTransparency,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(reduceTransparency = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_REDUCE_TRANSPARENCY
                )
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_glass_lists),
                    icon = GlassIcons.Layers,
                    checked = settings.glass.glassLists,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(glassLists = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_GLASS_LISTS
                )
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_advanced_glass_title),
                    options = listOf(
                        AdvancedGlassMode.AUTO to stringResource(R.string.settings_advanced_glass_auto),
                        AdvancedGlassMode.ON to stringResource(R.string.settings_advanced_glass_on),
                        AdvancedGlassMode.OFF to stringResource(R.string.settings_advanced_glass_off)
                    ),
                    selected = settings.glass.advancedGlassMode,
                    onSelect = { mode ->
                        onUpdateSettings { it.copy(glass = it.glass.copy(advancedGlassMode = mode)) }
                    },
                    highlighted = highlightedRowId == SettingsRowIds.APP_ADVANCED_GLASS,
                    segmentedModifier = Modifier.testTag("settings_advanced_glass_segmented")
                )
            }
        }

        // Background
        item(key = "group_background") {
            val currentWallpaperLabel = if (hasSelectedPhoto) {
                val idx = wallpaperIds.indexOf(settings.glass.wallpaperImage).coerceAtLeast(0)
                stringResource(R.string.settings_wallpaper_item_desc, idx + 1)
            } else {
                wallpaperDisplayName(settings.glass.wallpaper)
            }
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_background),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsLinkRow(
                    title = stringResource(R.string.settings_wallpaper),
                    desc = currentWallpaperLabel,
                    leadingContent = {
                        WallpaperSwatch(
                            wallpaper = settings.glass.wallpaper,
                            photoId = if (hasSelectedPhoto) settings.glass.wallpaperImage else "",
                            modifier = Modifier.size(34.dp)
                        )
                    },
                    onClick = onOpenWallpaperSheet,
                    highlighted = highlightedRowId == SettingsRowIds.APP_WALLPAPER,
                    modifier = Modifier.testTag("settings_wallpaper_row")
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
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_connect_control),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary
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
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_speed),
                    icon = GlassIcons.Speed,
                    checked = settings.glass.homeSpeed,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeSpeed = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_SPEED
                )
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_timer),
                    icon = GlassIcons.Timer,
                    checked = settings.glass.homeTimer,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeTimer = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_TIMER
                )
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_home_card),
                    icon = GlassIcons.Routing,
                    checked = settings.glass.homeCard,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeCard = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_HOME_CARD
                )
            }
        }

        // H4: Progressive disclosure — Advanced effects (collapsed by default)
        item(key = "group_advanced_effects") {
            SettingsCollapsibleGroup(
                groupId = SettingsRowIds.GROUP_APP_ADVANCED_EFFECTS,
                title = stringResource(R.string.settings_group_advanced_effects),
                summary = stringResource(R.string.settings_fx_advanced_summary),
                icon = GlassIcons.Sliders,
                expanded = advancedEffectsExpanded,
                onToggle = { advancedEffectsExpanded = !advancedEffectsExpanded },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_motion_tilt),
                    icon = GlassIcons.Sliders,
                    checked = settings.glass.motionHighlights,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(motionHighlights = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_MOTION_TILT
                )
                GlassDivider(insetStart = app.novavpn.ui.glass.MornyeTokens.rowIconDividerIndent)
                SettingsToggleRow(
                    title = stringResource(R.string.settings_shrink_tab_bar),
                    icon = GlassIcons.Dock,
                    checked = settings.glass.shrinkTabBar,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(shrinkTabBar = checked)) } },
                    highlighted = highlightedRowId == SettingsRowIds.APP_SHRINK_TAB_BAR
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
    val look = LocalGlassLook.current
    val scheme = MaterialTheme.colorScheme
    val cardShape = app.novavpn.ui.glass.mornyeSquircle(app.novavpn.ui.glass.MornyeTokens.radiusCard)
    val innerGlassShape = app.novavpn.ui.glass.mornyeSquircle(18.dp)
    val stops = wallpaperStops(
        wallpaper = settings.glass.wallpaper,
        isDark = look.isDark,
        dynamicColor = settings.dynamicColor,
        colorScheme = scheme
    )
    val (glowA, glowB) = wallpaperGlowPair(
        wallpaper = settings.glass.wallpaper,
        isDark = look.isDark,
        dynamicColor = settings.dynamicColor,
        accent = look.accent,
        secondaryAccent = look.secondaryAccent
    )
    val barShape = CircleShape
    val barBgColor = look.pillSurface
    val activeChipTint = look.accent.copy(alpha = if (look.isDark) 0.22f else 0.14f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(Brush.verticalGradient(stops))
            .mornyeGlassRim(shape = cardShape, isDark = look.isDark, strokeWidth = 0.85.dp)
    ) {
        // Live mini ambient glow orbs so glass clarity (Clear / Regular / Tinted) is immediately visible
        Canvas(modifier = Modifier.matchParentSize()) {
            if (glowA != Color.Transparent) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowA, Color.Transparent),
                        center = Offset(size.width * 0.18f, size.height * 0.25f),
                        radius = size.maxDimension * 0.65f
                    ),
                    radius = size.maxDimension * 0.65f,
                    center = Offset(size.width * 0.18f, size.height * 0.25f)
                )
            }
            if (glowB != Color.Transparent) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(glowB, Color.Transparent),
                        center = Offset(size.width * 0.85f, size.height * 0.78f),
                        radius = size.maxDimension * 0.6f
                    ),
                    radius = size.maxDimension * 0.6f,
                    center = Offset(size.width * 0.85f, size.height * 0.78f)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Translucent glass hero card preview over the wallpaper stage
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(innerGlassShape)
                    .background(look.cardSurface)
                    .glassHighlight(innerGlassShape, look.highlight, 0.85.dp)
                    .mornyeGlassRim(shape = innerGlassShape, isDark = look.isDark, strokeWidth = 0.85.dp)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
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
                        color = look.textPrimary
                    )
                    GlassBadge(
                        text = fmtDigits("42 ms"),
                        color = look.accent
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
                            .background(activeChipTint)
                            .glassHighlight(CircleShape, look.highlight.copy(alpha = 0.6f), 0.6.dp)
                            .border(0.7.dp, look.accent.copy(alpha = 0.40f), CircleShape)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(look.accent)
                        )
                        Text(
                            text = stringResource(R.string.settings_appearance_preview_pill),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = look.accent
                        )
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    if (settings.glass.homeSpeed) {
                        Text(
                            text = fmtDigits("↓ 12.4"),
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textSecondary
                        )
                    }
                    if (settings.glass.homeTimer) {
                        Text(
                            text = fmtDigits("01:24"),
                            style = MaterialTheme.typography.labelSmall,
                            color = look.textSecondary
                        )
                    }
                }
            }

            // Mini floating Liquid Glass capsule tab bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(barShape)
                    .background(barBgColor)
                    .glassHighlight(barShape, look.highlight, 0.85.dp)
                    .mornyeGlassRim(shape = barShape, isDark = look.isDark, strokeWidth = 0.8.dp)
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
}

@Composable
private fun PreviewTabChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean
) {
    val look = LocalGlassLook.current
    val activePillColor = look.thumb
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (active) activePillColor else Color.Transparent)
            .then(
                if (active) {
                    Modifier.glassHighlight(CircleShape, look.highlight.copy(alpha = 0.6f), 0.6.dp)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (active) look.accent else look.textSecondary,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) look.accent else look.textSecondary,
            modifier = Modifier.alpha(if (active) 1f else 0.85f)
        )
    }
}
