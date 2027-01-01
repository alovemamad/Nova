// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.novavpn.core.AppIconManager
import app.novavpn.core.AppIconPreset
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.ui.design.NovaBrandTitle
import app.novavpn.ui.design.NovaDivider
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassSurfaceRole
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.LocalThemeRevealTrigger
import app.novavpn.ui.glass.NovaGlassMaterial
import app.novavpn.ui.glass.NovaMotion
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.TopBarFrostOverlay
import app.novavpn.ui.glass.glassHighlight
import app.novavpn.ui.glass.glassParamsFor
import app.novavpn.ui.glass.layerBackdrop
import app.novavpn.ui.glass.mornyeSquircle
import app.novavpn.ui.glass.rememberLayerBackdrop
import app.novavpn.ui.glass.rememberTopBarFrostProgress
import app.novavpn.ui.glass.resolveGlassSpec
import app.novavpn.ui.glass.shaders.BannerSilkBackground
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.effects.vibrancy
import kotlin.math.roundToInt

/**
 * Round 27 Mornye Appearance sub-page:
 * 1) Live preview card (BannerSilk gradient + live Liquid Glass bar)
 * 2) Color (Dynamic color, 7 Accent swatches, Glass clarity slider w/ bubble & ticks, Full Liquid Glass, Glass outlines)
 * 3) App icon (4-column grid of adaptive icons + Match app color)
 * 4) Theme (System/Light/Dark/AMOLED, Use system font, Hero animations, Animation speed, Performance mode, Custom font SAF import, Always use blur)
 * 5) Language (System/English/فارسی)
 * 6) Layout (Interface size, Hide status bar, Shrink tab bar, Connect control, Home speed/timer/card)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsAppearancePage(
    settings: AppSettings,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onPreviewClarity: (Float?) -> Unit = {},
    onCommitClarity: (Float) -> Unit = { c ->
        onUpdateSettings { it.copy(glass = it.glass.copy(clarity = c.coerceIn(0f, 1f))) }
    },
    onSetFullLiquidGlass: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(fullLiquidGlass = enabled)) }
    },
    onSetGlassOutlines: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(glassOutlines = enabled)) }
    },
    onSelectAppIcon: (String) -> Unit = {},
    onSetMatchAppIconColor: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(matchAppIconColor = enabled)) }
    },
    onSetUseSystemFont: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(useSystemFont = enabled)) }
    },
    onSetHeroAnimations: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(heroAnimations = enabled)) }
    },
    onSetAnimationSpeed: (Float) -> Unit = { s ->
        onUpdateSettings { it.copy(glass = it.glass.copy(animationSpeed = s.coerceIn(0.5f, 2.0f))) }
    },
    onSetPerformanceMode: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(performanceMode = enabled)) }
    },
    onImportCustomFont: (Uri) -> Unit = {},
    onRemoveCustomFont: () -> Unit = {},
    onSetAlwaysBlur: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(alwaysBlur = enabled)) }
    },
    onSetInterfaceScale: (Float) -> Unit = { scale ->
        onUpdateSettings { it.copy(glass = it.glass.copy(interfaceScale = scale.coerceIn(0.8f, 1.3f))) }
    },
    onSetHideStatusBar: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(glass = it.glass.copy(hideStatusBar = enabled)) }
    },
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val revealTrigger = LocalThemeRevealTrigger.current
    val motionSpeed = NovaMotion.speed
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }
    val pageBackdrop = rememberLayerBackdrop()
    val frostProgress = rememberTopBarFrostProgress(listState = listState)

    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onImportCustomFont(uri)
        }
    }

    // Track live clarity drag before disk commit
    var clarityDraft by remember { mutableStateOf<Float?>(null) }
    val activeClarity = (clarityDraft ?: settings.glass.clarity).coerceIn(0f, 1f)

    // Track live interface scale drag and commit on release so slider density doesn't shift under the finger
    var scaleDraft by remember { mutableStateOf<Float?>(null) }
    val displayedScale = (scaleDraft ?: settings.glass.interfaceScale).coerceIn(0.8f, 1.3f)

    var speedDraft by remember { mutableFloatStateOf(settings.glass.animationSpeed.coerceIn(0.5f, 2.0f)) }
    LaunchedEffect(settings.glass.animationSpeed) {
        speedDraft = settings.glass.animationSpeed.coerceIn(0.5f, 2.0f)
    }

    val itemIndexByRowId = remember {
        mapOf(
            SettingsRowIds.APP_DYNAMIC_COLOR to 2,
            SettingsRowIds.APP_ACCENT_TINT to 2,
            SettingsRowIds.APP_GLASS_CLARITY to 2,
            SettingsRowIds.APP_FULL_LIQUID_GLASS to 2,
            SettingsRowIds.APP_GLASS_OUTLINES to 2,
            SettingsRowIds.APP_ICON to 3,
            SettingsRowIds.APP_ICON_MATCH_COLOR to 3,
            SettingsRowIds.APP_THEME to 4,
            SettingsRowIds.APP_USE_SYSTEM_FONT to 4,
            SettingsRowIds.APP_HERO_ANIMATIONS to 4,
            SettingsRowIds.APP_ANIMATION_SPEED to 4,
            SettingsRowIds.APP_PERFORMANCE_MODE to 4,
            SettingsRowIds.APP_CUSTOM_FONT to 4,
            SettingsRowIds.APP_ALWAYS_BLUR to 4,
            SettingsRowIds.APP_LANGUAGE to 5,
            SettingsRowIds.APP_INTERFACE_SIZE to 6,
            SettingsRowIds.APP_HIDE_STATUS_BAR to 6,
            SettingsRowIds.APP_SHRINK_TAB_BAR to 6,
            SettingsRowIds.APP_CONNECT_CONTROL to 6,
            SettingsRowIds.APP_HOME_SPEED to 6,
            SettingsRowIds.APP_HOME_TIMER to 6,
            SettingsRowIds.APP_HOME_CARD to 6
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

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(pageBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 28.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 120.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "topbar_spacer") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(if (isTv) 84.dp else 72.dp)
                )
            }

            // 1) Compact Live Preview Card (BannerSilk gradient + live Liquid Glass miniature tab bar)
            item(key = "preview") {
                AppearanceLivePreviewCard(
                    settings = settings,
                    clarity = activeClarity,
                    modifier = Modifier
                        .widthIn(max = contentMaxWidth)
                        .testTag("settings_appearance_preview_card")
                )
            }

            // 2) Color + Glass clarity + Full Liquid Glass + Glass outlines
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
                            onCheckedChange = { checked ->
                                revealTrigger.requestReveal(null)
                                onUpdateSettings { it.copy(dynamicColor = checked) }
                            },
                            highlighted = highlightedRowId == SettingsRowIds.APP_DYNAMIC_COLOR,
                            modifier = Modifier.testTag("settings_dynamic_color_switch")
                        )
                        if (settings.dynamicColor) {
                            val scheme = MaterialTheme.colorScheme
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(
                                        start = NovaTokens.rowIconDividerIndent,
                                        end = NovaTokens.rowPaddingH,
                                        bottom = 10.dp
                                    ),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(
                                    scheme.primary,
                                    scheme.secondary,
                                    scheme.tertiary,
                                    scheme.primaryContainer
                                ).forEach { dotColor ->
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
                                        .background(
                                            primaryTint.copy(alpha = if (look.dynamicColor) 0.45f else 1f),
                                            CircleShape
                                        )
                                        .border(
                                            width = if (selected) 2.2.dp else NovaTokens.hairlineWidth,
                                            color = if (selected) palette.textPrimary else palette.divider,
                                            shape = CircleShape
                                        )
                                        .tvFocusable(shape = CircleShape, scaleOnFocus = 1.10f) {
                                            revealTrigger.requestReveal(null)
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

                    NovaDivider()
                    val clarityPct = (activeClarity * 100f).roundToInt()
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_glass_clarity),
                        desc = stringResource(R.string.settings_glass_clarity_desc),
                        icon = GlassIcons.Sparkles,
                        value = activeClarity,
                        onValueChange = { raw ->
                            val next = raw.coerceIn(0f, 1f)
                            clarityDraft = next
                            onPreviewClarity(next)
                        },
                        onValueChangeFinished = {
                            val commit = clarityDraft ?: activeClarity
                            clarityDraft = null
                            onCommitClarity(commit)
                        },
                        valueRange = 0f..1f,
                        steps = 0,
                        startLabel = stringResource(R.string.settings_glass_tinted_label),
                        endLabel = stringResource(R.string.settings_glass_clear_label),
                        valueLabel = fmtDigits("$clarityPct%"),
                        highlighted = highlightedRowId == SettingsRowIds.APP_GLASS_CLARITY,
                        sliderTestTag = "settings_glass_clarity_slider",
                        showValueBubbleOnDrag = true,
                        bubbleTextFormatter = { v -> fmtDigits("${(v * 100f).roundToInt()}%") },
                        tickFractions = listOf(0f, 0.25f, 0.50f, 0.75f, 1.0f),
                        pillThumbStyle = true
                    )

                    AnimatedVisibility(
                        visible = activeClarity > 0.9f,
                        enter = expandVertically(NovaMotion.scaledTween(200, motionSpeed)) +
                            fadeIn(NovaMotion.scaledTween(180, motionSpeed)),
                        exit = shrinkVertically(NovaMotion.scaledTween(180, motionSpeed)) +
                            fadeOut(NovaMotion.scaledTween(140, motionSpeed))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(
                                    start = NovaTokens.rowIconDividerIndent,
                                    end = NovaTokens.rowPaddingH,
                                    bottom = 10.dp
                                )
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.orange.copy(alpha = 0.12f), RoundedCornerShape(12.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = GlassIcons.Warning,
                                contentDescription = null,
                                tint = palette.orange,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_glass_clear_power_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.orange
                            )
                        }
                    }

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_full_liquid_glass),
                        desc = stringResource(R.string.settings_full_liquid_glass_desc),
                        icon = GlassIcons.Layers,
                        checked = settings.glass.fullLiquidGlass,
                        onCheckedChange = onSetFullLiquidGlass,
                        highlighted = highlightedRowId == SettingsRowIds.APP_FULL_LIQUID_GLASS,
                        modifier = Modifier.testTag("settings_full_liquid_glass_switch")
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_glass_outlines),
                        desc = stringResource(R.string.settings_glass_outlines_desc),
                        icon = GlassIcons.Sliders,
                        checked = settings.glass.glassOutlines,
                        onCheckedChange = onSetGlassOutlines,
                        highlighted = highlightedRowId == SettingsRowIds.APP_GLASS_OUTLINES,
                        modifier = Modifier.testTag("settings_glass_outlines_switch")
                    )
                }
            }

            // 3) App icon (4-column launcher icon grid + Match app color)
            item(key = "group_app_icon") {
                val activeIconId = AppIconManager.normalizeId(settings.glass.appIconId)
                SettingsGroupCard(
                    title = stringResource(R.string.settings_group_app_icon),
                    modifier = Modifier.widthIn(max = contentMaxWidth)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingsRowHighlight(highlightedRowId == SettingsRowIds.APP_ICON)
                            .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val rows = remember { AppIconManager.presets.chunked(4) }
                        rows.forEach { rowPresets ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                rowPresets.forEach { preset ->
                                    AppIconGridCell(
                                        preset = preset,
                                        selected = activeIconId == preset.id,
                                        onClick = { onSelectAppIcon(preset.id) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                repeat(4 - rowPresets.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                        Text(
                            text = stringResource(R.string.settings_app_icon_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary
                        )
                    }

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_app_icon_match_color),
                        desc = stringResource(R.string.settings_app_icon_match_color_desc),
                        icon = GlassIcons.Apps,
                        checked = settings.glass.matchAppIconColor,
                        onCheckedChange = onSetMatchAppIconColor,
                        highlighted = highlightedRowId == SettingsRowIds.APP_ICON_MATCH_COLOR,
                        modifier = Modifier.testTag("settings_app_icon_match_color_switch")
                    )
                }
            }

            // 4) Theme & Motion (Theme mode, Use system font, Hero animations, Animation speed, Performance mode, Custom font, Always use blur)
            item(key = "group_theme") {
                val hasCustomFont = settings.glass.customFontPath.isNotBlank()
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
                        onSelect = { m ->
                            revealTrigger.requestReveal(null)
                            onUpdateSettings { it.copy(themeMode = m) }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.APP_THEME,
                        segmentedModifier = Modifier.testTag("settings_theme_segmented")
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_use_system_font),
                        desc = stringResource(R.string.settings_use_system_font_desc),
                        icon = GlassIcons.Doc,
                        checked = settings.glass.useSystemFont,
                        onCheckedChange = onSetUseSystemFont,
                        highlighted = highlightedRowId == SettingsRowIds.APP_USE_SYSTEM_FONT,
                        modifier = Modifier.testTag("settings_use_system_font_switch")
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_hero_animations),
                        desc = stringResource(R.string.settings_hero_animations_desc),
                        icon = GlassIcons.Wand,
                        checked = settings.glass.heroAnimations,
                        onCheckedChange = onSetHeroAnimations,
                        highlighted = highlightedRowId == SettingsRowIds.APP_HERO_ANIMATIONS,
                        modifier = Modifier.testTag("settings_hero_animations_switch")
                    )

                    NovaDivider()
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_animation_speed),
                        desc = stringResource(R.string.settings_animation_speed_desc),
                        icon = GlassIcons.Speed,
                        value = speedDraft,
                        onValueChange = { next ->
                            speedDraft = next.coerceIn(0.5f, 2.0f)
                        },
                        onValueChangeFinished = {
                            onSetAnimationSpeed(speedDraft)
                        },
                        valueRange = 0.5f..2.0f,
                        steps = 0,
                        startLabel = stringResource(R.string.settings_speed_slower),
                        endLabel = stringResource(R.string.settings_speed_faster),
                        valueLabel = fmtDigits("${(speedDraft * 100f).roundToInt()}%"),
                        highlighted = highlightedRowId == SettingsRowIds.APP_ANIMATION_SPEED,
                        sliderTestTag = "settings_animation_speed_slider",
                        showValueBubbleOnDrag = true,
                        bubbleTextFormatter = { v -> fmtDigits("${(v * 100f).roundToInt()}%") },
                        tickFractions = listOf(0f, 0.333f, 0.667f, 1f)
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_performance_mode),
                        desc = stringResource(R.string.settings_performance_mode_desc),
                        icon = GlassIcons.Bolt,
                        checked = settings.glass.performanceMode,
                        onCheckedChange = onSetPerformanceMode,
                        highlighted = highlightedRowId == SettingsRowIds.APP_PERFORMANCE_MODE,
                        modifier = Modifier.testTag("settings_performance_mode_switch")
                    )

                    NovaDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .settingsRowHighlight(highlightedRowId == SettingsRowIds.APP_CUSTOM_FONT)
                            .clickable(role = Role.Button) {
                                fontPickerLauncher.launch(
                                    arrayOf(
                                        "font/ttf",
                                        "font/otf",
                                        "application/font-sfnt",
                                        "application/x-font-ttf",
                                        "application/vnd.ms-opentype",
                                        "application/octet-stream",
                                        "*/*"
                                    )
                                )
                            }
                            .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingVCompact)
                            .testTag("settings_custom_font_row"),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier.size(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = GlassIcons.Pencil,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(NovaTokens.rowIconGap))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_custom_font),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = palette.textPrimary
                            )
                            Text(
                                text = if (hasCustomFont) {
                                    settings.glass.customFontName.ifBlank {
                                        stringResource(R.string.settings_custom_font_import)
                                    }
                                } else {
                                    stringResource(R.string.settings_custom_font_import)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasCustomFont) palette.accent else palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (hasCustomFont) {
                            IconButton(
                                onClick = onRemoveCustomFont,
                                modifier = Modifier.testTag("settings_custom_font_remove_button")
                            ) {
                                Icon(
                                    imageVector = GlassIcons.Trash,
                                    contentDescription = stringResource(R.string.settings_custom_font_remove),
                                    tint = palette.red,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_always_blur),
                        desc = stringResource(R.string.settings_always_blur_desc),
                        icon = GlassIcons.Sparkles,
                        checked = settings.glass.alwaysBlur,
                        onCheckedChange = onSetAlwaysBlur,
                        highlighted = highlightedRowId == SettingsRowIds.APP_ALWAYS_BLUR,
                        modifier = Modifier.testTag("settings_always_blur_switch")
                    )
                }
            }

            // 5) Language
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

            // 6) Layout (Interface size, Hide status bar, Shrink tab bar, Connect control, Home metrics)
            item(key = "group_layout") {
                SettingsGroupCard(
                    title = stringResource(R.string.settings_group_layout),
                    modifier = Modifier.widthIn(max = contentMaxWidth)
                ) {
                    SettingsSliderRow(
                        title = stringResource(R.string.settings_interface_size),
                        desc = stringResource(R.string.settings_interface_size_desc),
                        icon = GlassIcons.Scope,
                        value = displayedScale,
                        onValueChange = { raw ->
                            scaleDraft = raw.coerceIn(0.8f, 1.3f)
                        },
                        onValueChangeFinished = {
                            val commit = (scaleDraft ?: displayedScale).coerceIn(0.8f, 1.3f)
                            scaleDraft = null
                            onSetInterfaceScale(commit)
                        },
                        valueRange = 0.8f..1.3f,
                        steps = 0,
                        startLabel = stringResource(R.string.settings_size_smaller),
                        endLabel = stringResource(R.string.settings_size_larger),
                        valueLabel = fmtDigits("${(displayedScale * 100f).roundToInt()}%"),
                        highlighted = highlightedRowId == SettingsRowIds.APP_INTERFACE_SIZE,
                        sliderTestTag = "settings_interface_size_slider",
                        showValueBubbleOnDrag = true,
                        bubbleTextFormatter = { v -> fmtDigits("${(v * 100f).roundToInt()}%") },
                        tickFractions = listOf(0f, 0.4f, 0.6f, 1f)
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_hide_status_bar),
                        desc = stringResource(R.string.settings_hide_status_bar_desc),
                        icon = GlassIcons.PhoneScreenPlaceholder,
                        checked = settings.glass.hideStatusBar,
                        onCheckedChange = onSetHideStatusBar,
                        highlighted = highlightedRowId == SettingsRowIds.APP_HIDE_STATUS_BAR,
                        modifier = Modifier.testTag("settings_hide_status_bar_switch")
                    )

                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_shrink_tab_bar),
                        desc = stringResource(R.string.settings_shrink_tab_bar_desc),
                        icon = GlassIcons.Dock,
                        checked = settings.glass.shrinkTabBar,
                        onCheckedChange = { checked ->
                            onUpdateSettings { it.copy(glass = it.glass.copy(shrinkTabBar = checked)) }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.APP_SHRINK_TAB_BAR,
                        modifier = Modifier.testTag("settings_shrink_tab_bar_switch")
                    )

                    NovaDivider()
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
                        onCheckedChange = { checked ->
                            onUpdateSettings { it.copy(glass = it.glass.copy(homeSpeed = checked)) }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.APP_HOME_SPEED
                    )
                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_home_timer),
                        icon = GlassIcons.Timer,
                        checked = settings.glass.homeTimer,
                        onCheckedChange = { checked ->
                            onUpdateSettings { it.copy(glass = it.glass.copy(homeTimer = checked)) }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.APP_HOME_TIMER
                    )
                    NovaDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_home_card),
                        icon = GlassIcons.Routing,
                        checked = settings.glass.homeCard,
                        onCheckedChange = { checked ->
                            onUpdateSettings { it.copy(glass = it.glass.copy(homeCard = checked)) }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.APP_HOME_CARD
                    )
                }
            }
        }

        TopBarFrostOverlay(
            progress = frostProgress,
            surfaceColor = palette.background,
            backdrop = pageBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_appearance),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(
                        if (isTv) {
                            Modifier.padding(top = 28.dp, start = 24.dp, end = 48.dp)
                        } else {
                            Modifier
                                .statusBarsPadding()
                                .padding(start = 16.dp, end = 16.dp, top = 8.dp)
                        }
                    )
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}

private val GlassIcons.PhoneScreenPlaceholder: androidx.compose.ui.graphics.vector.ImageVector
    get() = Pin

@Composable
private fun AppIconGridCell(
    preset: AppIconPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = NovaPalette.current
    val badgeShape = mornyeSquircle(14.dp)

    Column(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(mornyeSquircle(16.dp))
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp)
            .testTag("settings_app_icon_${preset.id}"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(56.dp)
                .border(
                    width = if (selected) 2.dp else NovaTokens.hairlineWidth,
                    color = if (selected) palette.accent else palette.divider,
                    shape = badgeShape
                )
                .padding(if (selected) 3.dp else 1.dp)
                .clip(badgeShape)
        ) {
            Image(
                painter = painterResource(preset.backgroundRes),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Image(
                painter = painterResource(preset.foregroundRes),
                contentDescription = stringResource(preset.labelRes),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (selected) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(4.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(palette.accent, CircleShape)
                        .border(1.dp, Color.White, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = GlassIcons.CheckBold,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(10.dp)
                    )
                }
            }
        }
        Text(
            text = stringResource(preset.labelRes),
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) palette.textPrimary else palette.textSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AppearanceLivePreviewCard(
    settings: AppSettings,
    clarity: Float,
    modifier: Modifier = Modifier
) {
    val palette = NovaPalette.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val frameShape = mornyeSquircle(NovaTokens.radiusGroup)
    val previewBackdrop = rememberLayerBackdrop()

    val tier = NovaGlassMaterial.currentTier(alwaysBlur = settings.glass.alwaysBlur)
    val previewParams = remember(
        clarity,
        tier,
        palette.isDark,
        settings.glass.glassOutlines,
        settings.glass.fullLiquidGlass,
        look.reduced
    ) {
        glassParamsFor(
            clarity = clarity,
            tier = tier,
            isDark = palette.isDark,
            outlines = settings.glass.glassOutlines,
            fullLiquidGlass = settings.glass.fullLiquidGlass,
            reducedMotion = look.reduced
        )
    }
    val chromeSpec = resolveGlassSpec(
        role = GlassSurfaceRole.CHROME,
        isActive = true,
        accentColor = palette.accent,
        backdropAvailable = !look.reduced && !isTv && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    )

    val bannerStart = remember(palette.isDark, palette.accent) {
        lerp(
            if (palette.isDark) Color(0xFF0A1322) else Color(0xFFE7F0FF),
            palette.accent,
            if (palette.isDark) 0.24f else 0.18f
        )
    }
    val bannerEnd = remember(palette.isDark, palette.secondaryAccent) {
        lerp(
            if (palette.isDark) Color(0xFF131B2E) else Color(0xFFF3ECFF),
            palette.secondaryAccent,
            if (palette.isDark) 0.30f else 0.24f
        )
    }
    val bannerGlow = palette.accent.copy(alpha = if (palette.isDark) 0.72f else 0.56f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(frameShape)
            .border(NovaTokens.hairlineWidth, palette.divider, frameShape)
    ) {
        // Backdrop layer rendered with P2 BannerSilk so the live glass tab bar blurs & refracts real color
        Box(
            modifier = Modifier
                .matchParentSize()
                .layerBackdrop(previewBackdrop)
        ) {
            BannerSilkBackground(
                startColor = bannerStart,
                endColor = bannerEnd,
                glowColor = bannerGlow,
                phase = 0.45f,
                depth = 0.78f,
                modifier = Modifier.fillMaxSize()
            )
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(NovaTokens.gapMd),
            verticalArrangement = Arrangement.spacedBy(NovaTokens.gapMd)
        ) {
            // Compact sample status header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                NovaBrandTitle(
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
                        .background(
                            palette.accent.copy(alpha = if (palette.isDark) 0.22f else 0.14f),
                            CircleShape
                        )
                        .padding(horizontal = 12.dp, vertical = 5.dp),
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

            // Miniature floating Liquid Glass tab bar driven live by clarity, Full Liquid Glass, & Glass outlines
            val barShape = CircleShape
            val canLiveGlass = !isTv &&
                !look.reduced &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                previewParams.surfaceBlurSigma > 0.1f
            val borderAlpha = previewParams.outlineAlpha
            val rimColor = (if (palette.isDark) Color.White else Color.Black).copy(alpha = borderAlpha)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(barShape)
                    .then(
                        if (canLiveGlass) {
                            Modifier
                                .drawBackdrop(
                                    backdrop = previewBackdrop,
                                    shape = { barShape },
                                    effects = {
                                        if (chromeSpec.enableVibrancy) vibrancy()
                                        if (previewParams.surfaceBlurSigma > 0.1f) {
                                            blur(previewParams.surfaceBlurSigma.dp.toPx())
                                        }
                                        if (previewParams.usesLiquidGlass && settings.glass.fullLiquidGlass) {
                                            val minSide = size.minDimension.coerceAtLeast(1f)
                                            lens(
                                                refractionHeight = chromeSpec.resolveLensHeightPx(minSide, 0f),
                                                refractionAmount = chromeSpec.resolveLensAmountPx(minSide, 0f),
                                                chromaticAberration = false
                                            )
                                        }
                                    },
                                    onDrawSurface = {
                                        drawRect(previewParams.glassColor)
                                        if (settings.glass.glassOutlines) {
                                            drawRect(
                                                Brush.verticalGradient(
                                                    0f to Color.White.copy(alpha = chromeSpec.specularAlpha),
                                                    0.5f to Color.Transparent
                                                )
                                            )
                                        }
                                    }
                                )
                                .then(
                                    if (settings.glass.glassOutlines) {
                                        Modifier
                                            .border(1.dp, rimColor, barShape)
                                            .glassHighlight(barShape, Color.White.copy(alpha = 0.72f), 0.75.dp)
                                    } else {
                                        Modifier
                                    }
                                )
                        } else {
                            Modifier
                                .background(previewParams.glassColor, barShape)
                                .then(
                                    if (settings.glass.glassOutlines) {
                                        Modifier.border(NovaTokens.hairlineWidth, rimColor, barShape)
                                    } else {
                                        Modifier
                                    }
                                )
                        }
                    )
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
            tint = if (active) palette.accent else palette.textPrimary.copy(alpha = 0.78f),
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) palette.accent else palette.textPrimary.copy(alpha = 0.85f),
            modifier = Modifier.alpha(if (active) 1f else 0.88f)
        )
    }
}
