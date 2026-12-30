// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.novavpn.core.BatteryOptimizationPlanner
import app.novavpn.core.ProcessExitTracker
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AutoHealSensitivity
import app.novavpn.domain.model.InstalledAppInfo
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.theme.fmtDigits
import com.example.R
import java.util.Locale

/**
 * H5: Dedicated Connection sub-page with progressive disclosure:
 * - Core items at top (Operation mode, TUN engine, Auto-stop when paused)
 * - Auto-connect & Permissions right below (including Xiaomi/MIUI killer guide)
 * - Everything else (Auto-heal, Auto-select, Ports, Fixed SOCKS5, SNI list, Anti-filter, Reset)
 *   collapsed under "Advanced". Zero settings removed.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsConnectionPage(
    settings: AppSettings,
    installedApps: List<InstalledAppInfo>,
    runtimeStatus: VpnRuntimeStatus,
    batteryOptimizationIgnored: Boolean,
    notifAllowedLive: Boolean,
    vpnGrantedLive: Boolean,
    usageAccessGrantedLive: Boolean,
    antiFilterUiState: AntiFilterUiState,
    highlightedRowId: String?,
    scrollToRowId: String?,
    onScrollHandled: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onLoadApps: () -> Unit,
    onOpenAutoConnect: () -> Unit,
    onOpenPortsDialog: () -> Unit,
    onOpenSniFallbackDialog: () -> Unit,
    onRequestNotifications: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onRequestVpnPermission: () -> Unit,
    onOpenUsageAccessSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onVerifyBatteryOptimization: () -> Unit,
    onConfirmXiaomiBattery: () -> Unit,
    onOpenXiaomiAutoStart: () -> Unit,
    onOpenOemBackgroundSettings: () -> Unit,
    onOpenUnifiedDiagnostics: () -> Unit,
    onCancelAntiFilterScan: () -> Unit,
    onSaveAntiFilterRemedy: () -> Unit,
    onRevertAntiFilterRemedy: () -> Unit,
    onForgetAntiFilter: () -> Unit,
    onResetLearnedSettings: () -> Unit,
    onBuildDiagnosticReport: () -> String,
    onRegenerateFixedSocksCredentials: () -> Unit,
    onReconfigureFixedRelay: () -> Unit,
    onPostMessage: (String) -> Unit,
    onBack: () -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val backFocus = remember { FocusRequester() }
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }

    val advancedRowIds = remember {
        setOf(
            SettingsRowIds.CONN_AUTO_HEAL,
            SettingsRowIds.CONN_AUTO_SELECT,
            SettingsRowIds.CONN_PREFER_LAST_GOOD,
            SettingsRowIds.CONN_FRESH_AFTER_DROP,
            SettingsRowIds.CONN_LOCAL_PORTS,
            SettingsRowIds.CONN_FIXED_SOCKS,
            SettingsRowIds.CONN_FIXED_SOCKS_NO_AUTH,
            SettingsRowIds.CONN_FIXED_SOCKS_REGEN,
            SettingsRowIds.CONN_SNI_FALLBACK,
            SettingsRowIds.CONN_ANTI_FILTER,
            SettingsRowIds.CONN_RESET_LEARNED
        )
    }

    LaunchedEffect(scrollToRowId) {
        val target = scrollToRowId ?: return@LaunchedEffect
        if (target in advancedRowIds) {
            advancedExpanded = true
            listState.animateScrollToItem(3)
        } else {
            val idx = when (target) {
                SettingsRowIds.CONN_OPERATION_MODE,
                SettingsRowIds.CONN_TUN_ENGINE,
                SettingsRowIds.CONN_PAUSE_AUTO_STOP -> 1
                else -> 2
            }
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
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(key = "topbar") {
            NovaLargeHeader(
                title = stringResource(R.string.settings_cat_connection),
                listState = listState,
                onBack = onBack,
                backContentDescription = stringResource(R.string.settings_back_cd),
                backFocusRequester = backFocus,
                modifier = Modifier.widthIn(max = contentMaxWidth)
            )
        }

        // Core everyday settings
        item(key = "group_core") {
            SettingsGroupCard(
                title = stringResource(R.string.settings_group_essentials),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_operation_mode),
                    options = listOf(
                        VpnMode.VPN to stringResource(R.string.settings_mode_vpn),
                        VpnMode.PROXY_ONLY to stringResource(R.string.settings_mode_proxy)
                    ),
                    selected = settings.vpnMode,
                    onSelect = { mode -> onUpdateSettings { it.copy(vpnMode = mode) } },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_OPERATION_MODE,
                    segmentedModifier = Modifier.testTag("settings_mode_segmented")
                )
                GlassDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .settingsRowHighlight(highlightedRowId == SettingsRowIds.CONN_TUN_ENGINE)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.settings_tun_engine),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = look.textPrimary
                    )
                    val singBoxAvailable = remember { SingBoxTunEngine.isAvailable() }
                    val singBoxErr = remember(singBoxAvailable) { SingBoxTunEngine.lastAvailabilityError }
                    val effectiveTunSelected = if (!singBoxAvailable && settings.tunEnginePreference == TunEnginePreference.SINGBOX_ONLY) {
                        TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV
                    } else {
                        settings.tunEnginePreference
                    }
                    if (settings.showSingBoxAutoNotice && singBoxAvailable) {
                        GlassCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_singbox_auto_notice"),
                            tintOverride = look.accent.copy(alpha = 0.14f)
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = stringResource(R.string.settings_singbox_auto_notice_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = look.textPrimary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = stringResource(R.string.settings_singbox_auto_notice_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.settings_singbox_switch_hev),
                                        icon = GlassIcons.Routing,
                                        prominent = false,
                                        onClick = {
                                            onUpdateSettings {
                                                it.copy(
                                                    tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY,
                                                    showSingBoxAutoNotice = false
                                                )
                                            }
                                        },
                                        modifier = Modifier.testTag("settings_singbox_notice_switch_hev")
                                    )
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.home_dismiss),
                                        icon = GlassIcons.Check,
                                        prominent = false,
                                        onClick = {
                                            onUpdateSettings { it.copy(showSingBoxAutoNotice = false) }
                                        },
                                        modifier = Modifier.testTag("settings_singbox_notice_dismiss")
                                    )
                                }
                            }
                        }
                    }
                    Column(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_tun_engine_segmented")
                    ) {
                        TunEngineOptionCard(
                            title = stringResource(
                                if (singBoxAvailable) R.string.tun_engine_auto_singbox
                                else R.string.tun_engine_auto
                            ),
                            subtitle = null,
                            selected = effectiveTunSelected == TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
                            enabled = true,
                            badgeText = null,
                            onClick = {
                                onUpdateSettings { it.copy(tunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV) }
                            },
                            modifier = Modifier.testTag("settings_tun_auto_row")
                        )
                        TunEngineOptionCard(
                            title = stringResource(R.string.tun_engine_singbox_name),
                            subtitle = if (singBoxAvailable) {
                                stringResource(R.string.tun_engine_singbox_desc)
                            } else if (!singBoxErr.isNullOrBlank()) {
                                stringResource(R.string.settings_tun_singbox_unavailable_reason, singBoxErr)
                            } else {
                                stringResource(R.string.settings_tun_singbox_unavailable)
                            },
                            selected = singBoxAvailable && effectiveTunSelected == TunEnginePreference.SINGBOX_ONLY,
                            enabled = singBoxAvailable,
                            badgeText = if (singBoxAvailable) null else stringResource(R.string.settings_tun_unavailable_badge),
                            onClick = {
                                if (singBoxAvailable) {
                                    onUpdateSettings { it.copy(tunEnginePreference = TunEnginePreference.SINGBOX_ONLY) }
                                }
                            },
                            modifier = Modifier.testTag(
                                if (singBoxAvailable) "settings_tun_singbox_row" else "settings_tun_singbox_unavailable_row"
                            )
                        )
                        TunEngineOptionCard(
                            title = stringResource(R.string.tun_engine_hev),
                            subtitle = null,
                            selected = effectiveTunSelected == TunEnginePreference.HEV_SOCKS5_ONLY,
                            enabled = true,
                            badgeText = null,
                            onClick = {
                                onUpdateSettings { it.copy(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY) }
                            },
                            modifier = Modifier.testTag("settings_tun_hev_row")
                        )
                        TunEngineOptionCard(
                            title = stringResource(R.string.tun_engine_hev_tcp),
                            subtitle = null,
                            selected = effectiveTunSelected == TunEnginePreference.HEV_SOCKS5_TCP_ONLY,
                            enabled = true,
                            badgeText = null,
                            onClick = {
                                onUpdateSettings { it.copy(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_TCP_ONLY) }
                            },
                            modifier = Modifier.testTag("settings_tun_hev_tcp_row")
                        )
                    }
                }
                GlassDivider()
                val pauseOptions = listOf(0, 5, 10, 15, 30)
                val selectedPause = if (settings.pauseAutoStopMinutes in pauseOptions) settings.pauseAutoStopMinutes else 10
                SettingsSegmentedRow(
                    title = stringResource(R.string.settings_pause_auto_stop),
                    options = pauseOptions.map { mins ->
                        val label = if (mins == 0) {
                            stringResource(R.string.settings_pause_auto_stop_off)
                        } else {
                            fmtDigits(stringResource(R.string.settings_pause_auto_stop_min, mins))
                        }
                        mins to label
                    },
                    selected = selectedPause,
                    onSelect = { mins -> onUpdateSettings { it.copy(pauseAutoStopMinutes = mins) } },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_PAUSE_AUTO_STOP,
                    segmentedModifier = Modifier.testTag("settings_pause_auto_stop_segmented")
                )
            }
        }

        // Auto-connect & Permissions
        item(key = "group_permissions") {
            val disabledLabel = stringResource(R.string.settings_disabled)
            val isFaUi = LocalLayoutDirection.current == LayoutDirection.Rtl ||
                Locale.getDefault().language.lowercase(Locale.US).startsWith("fa")
            LaunchedEffect(settings.autoConnect.triggerPackages, installedApps.size) {
                if (settings.autoConnect.triggerPackages.isNotEmpty() && installedApps.isEmpty()) {
                    onLoadApps()
                }
            }
            val autoConnectSummary = remember(settings.autoConnect, installedApps, disabledLabel, isFaUi) {
                val ac = settings.autoConnect
                val parts = mutableListOf<String>()
                if (ac.startOnBoot) parts += if (isFaUi) "شروع با بوت" else "Boot"
                if (ac.onCellular) parts += if (isFaUi) "داده همراه" else "Cellular"
                if (ac.onWifi || ac.onUntrustedWifi) parts += "Wi‑Fi"
                if (ac.onAnyNetwork) parts += if (isFaUi) "هر شبکه" else "Any Network"
                if (ac.onAppLaunchEnabled && ac.triggerPackages.isNotEmpty()) {
                    parts += AutoConnectAppPicker.formatTriggerAppsSummary(
                        triggerPackages = ac.triggerPackages,
                        installedApps = installedApps,
                        isFa = isFaUi
                    )
                }
                if (parts.isEmpty()) disabledLabel else parts.joinToString(" · ")
            }

            SettingsGroupCard(
                title = stringResource(R.string.settings_cat_permissions),
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsLinkRow(
                    title = stringResource(R.string.settings_auto_connect),
                    desc = autoConnectSummary,
                    icon = GlassIcons.Bolt,
                    onClick = onOpenAutoConnect,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_AUTO_CONNECT
                )
                GlassDivider()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    SettingsLinkRow(
                        title = stringResource(R.string.onb_notif_perm),
                        desc = stringResource(
                            if (notifAllowedLive) R.string.onb_notif_allowed
                            else R.string.first_run_notif_reason
                        ),
                        icon = GlassIcons.Bell,
                        iconTint = if (notifAllowedLive) look.success else look.warning,
                        showChevron = !notifAllowedLive,
                        highlighted = highlightedRowId == SettingsRowIds.CONN_PERM_NOTIFICATIONS,
                        onClick = {
                            if (!notifAllowedLive) {
                                if (settings.notificationDenialCount >= 2) onOpenNotificationSettings()
                                else onRequestNotifications()
                            }
                        },
                        modifier = Modifier.testTag("settings_perm_notifications_row"),
                        trailing = {
                            if (notifAllowedLive) {
                                Icon(GlassIcons.CheckCircle, contentDescription = null, tint = look.success)
                            } else {
                                Text(
                                    text = stringResource(
                                        if (settings.notificationDenialCount >= 2) R.string.home_notif_open_settings
                                        else R.string.onb_allow
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = look.accent,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    )
                    GlassDivider()
                }
                SettingsLinkRow(
                    title = stringResource(R.string.onb_vpn_perm),
                    desc = stringResource(
                        if (vpnGrantedLive) R.string.onb_vpn_granted
                        else R.string.onb_vpn_required
                    ),
                    icon = GlassIcons.Lock,
                    iconTint = if (vpnGrantedLive) look.success else look.warning,
                    showChevron = !vpnGrantedLive,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_PERM_VPN,
                    onClick = { if (!vpnGrantedLive) onRequestVpnPermission() },
                    modifier = Modifier.testTag("settings_perm_vpn_row"),
                    trailing = {
                        if (vpnGrantedLive) {
                            Icon(GlassIcons.CheckCircle, contentDescription = null, tint = look.success)
                        } else {
                            Text(
                                text = stringResource(R.string.onb_grant),
                                style = MaterialTheme.typography.labelMedium,
                                color = look.accent,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                )
                GlassDivider()
                val isXiaomiDevice = remember { BatteryOptimizationPlanner.isXiaomiOrHyperOs() }
                val isOemGuidanceDevice = remember { BatteryOptimizationPlanner.needsOemAutostartGuidance() }
                val batteryOk = BatteryOptimizationPlanner.isEffectivelyOk(
                    isIgnoringBatteryOptimizations = batteryOptimizationIgnored,
                    userConfirmedXiaomi = settings.xiaomiBatteryConfirmed
                )
                val batteryStatusSubtitle = when {
                    batteryOptimizationIgnored -> stringResource(R.string.perms_battery_system_ok)
                    isXiaomiDevice && settings.xiaomiBatteryConfirmed -> stringResource(R.string.perms_battery_user_confirmed)
                    isXiaomiDevice -> stringResource(R.string.onb_battery_xiaomi_unknown)
                    else -> stringResource(R.string.settings_battery_not_exempted)
                }
                SettingsLinkRow(
                    title = stringResource(R.string.settings_battery_opt),
                    desc = batteryStatusSubtitle,
                    icon = GlassIcons.Shield,
                    iconTint = if (batteryOk) look.success else look.warning,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_PERM_BATTERY,
                    onClick = onOpenBatterySettings,
                    modifier = Modifier.testTag("settings_battery_opt_row"),
                    trailing = {
                        Icon(
                            imageVector = if (batteryOk) GlassIcons.CheckCircle else GlassIcons.Warning,
                            contentDescription = null,
                            tint = if (batteryOk) look.success else look.warning,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                )
                if (!batteryOptimizationIgnored && isOemGuidanceDevice) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("settings_battery_oem_guide"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(
                                if (isXiaomiDevice) R.string.battery_xiaomi_manual_steps
                                else R.string.battery_oem_generic_steps
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (isXiaomiDevice) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.battery_xiaomi_autostart_btn),
                                    icon = GlassIcons.Shield,
                                    onClick = onOpenXiaomiAutoStart,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("settings_battery_xiaomi_autostart_btn")
                                )
                                if (!settings.xiaomiBatteryConfirmed) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.perms_xiaomi_confirm_btn),
                                        icon = GlassIcons.Check,
                                        onClick = onConfirmXiaomiBattery,
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 48.dp)
                                            .testTag("settings_battery_xiaomi_confirm_btn")
                                    )
                                }
                            } else {
                                GlassCapsuleButton(
                                    text = stringResource(
                                        R.string.settings_oem_bg_btn,
                                        remember { BatteryOptimizationPlanner.detectedOemName() }
                                    ),
                                    icon = GlassIcons.Shield,
                                    onClick = onOpenOemBackgroundSettings,
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 48.dp)
                                        .testTag("settings_battery_oem_btn")
                                )
                            }
                            GlassCapsuleButton(
                                text = stringResource(R.string.settings_battery_verify_btn),
                                icon = GlassIcons.CheckCircle,
                                prominent = true,
                                onClick = onVerifyBatteryOptimization,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("settings_battery_verify_btn")
                            )
                        }
                    }
                }
                val oemCleanerTotal = remember(context) {
                    ProcessExitTracker.getTotalOemCleanerCount(context)
                }
                if (isXiaomiDevice &&
                    !settings.miuiKillerGuideDismissed &&
                    oemCleanerTotal >= ProcessExitTracker.MIUI_GUIDANCE_KILL_THRESHOLD
                ) {
                    GlassDivider()
                    val guideShape = RoundedCornerShape(14.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .clip(guideShape)
                            .background(look.warning.copy(alpha = 0.12f), guideShape)
                            .border(1.dp, look.warning.copy(alpha = 0.35f), guideShape)
                            .padding(12.dp)
                            .testTag("settings_miui_killer_guide_card"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = fmtDigits(stringResource(R.string.miui_killer_guide_title, oemCleanerTotal)),
                            style = MaterialTheme.typography.titleSmall,
                            color = look.warning
                        )
                        Text(
                            text = stringResource(R.string.miui_killer_guide_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textPrimary
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            GlassCapsuleButton(
                                text = stringResource(R.string.miui_killer_guide_copy_report),
                                icon = GlassIcons.Copy,
                                onClick = {
                                    val report = onBuildDiagnosticReport()
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Nova Report", report))
                                    onPostMessage(context.getString(R.string.stats_diag_report_copied))
                                },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("settings_miui_copy_report_btn")
                            )
                            GlassCapsuleButton(
                                text = stringResource(R.string.miui_killer_guide_dismiss),
                                onClick = { onUpdateSettings { it.copy(miuiKillerGuideDismissed = true) } },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("settings_miui_guide_dismiss_btn")
                            )
                        }
                    }
                }
                if (settings.autoConnect.onAppLaunchEnabled) {
                    GlassDivider()
                    SettingsLinkRow(
                        title = stringResource(R.string.perms_usage_access_title),
                        desc = stringResource(
                            if (usageAccessGrantedLive) R.string.perms_usage_access_granted
                            else R.string.perms_usage_access_missing
                        ),
                        icon = GlassIcons.Apps,
                        iconTint = if (usageAccessGrantedLive) look.success else look.warning,
                        showChevron = !usageAccessGrantedLive,
                        highlighted = highlightedRowId == SettingsRowIds.CONN_PERM_USAGE_ACCESS,
                        onClick = { if (!usageAccessGrantedLive) onOpenUsageAccessSettings() },
                        modifier = Modifier.testTag("settings_perm_usage_access_row"),
                        trailing = {
                            if (usageAccessGrantedLive) {
                                Icon(GlassIcons.CheckCircle, contentDescription = null, tint = look.success)
                            } else {
                                Text(
                                    text = stringResource(R.string.onb_allow),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = look.accent,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    )
                }
            }
        }

        // H5: Collapsed progressive-disclosure group — Advanced (nothing removed!)
        item(key = "group_advanced") {
            SettingsCollapsibleGroup(
                groupId = SettingsRowIds.GROUP_CONN_ADVANCED,
                title = stringResource(R.string.settings_group_advanced),
                summary = stringResource(R.string.settings_conn_advanced_summary),
                icon = GlassIcons.Code,
                expanded = advancedExpanded,
                onToggle = { advancedExpanded = !advancedExpanded },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                SettingsToggleRow(
                    title = stringResource(R.string.settings_auto_heal),
                    desc = stringResource(R.string.settings_auto_heal_desc),
                    icon = GlassIcons.Bolt,
                    checked = settings.autoHealEnabled,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(autoHealEnabled = checked) } },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_AUTO_HEAL,
                    modifier = Modifier.testTag("settings_auto_heal_switch")
                )
                AnimatedVisibility(visible = settings.autoHealEnabled) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_auto_heal_sensitivity),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                        GlassSegmented(
                            options = listOf(
                                AutoHealSensitivity.NORMAL to stringResource(R.string.auto_heal_normal),
                                AutoHealSensitivity.AGGRESSIVE to stringResource(R.string.auto_heal_aggressive),
                                AutoHealSensitivity.BATTERY_SAVER to stringResource(R.string.auto_heal_battery_saver)
                            ),
                            selected = settings.autoHealSensitivity,
                            onSelect = { mode -> onUpdateSettings { it.copy(autoHealSensitivity = mode) } },
                            modifier = Modifier.testTag("settings_auto_heal_sensitivity")
                        )
                    }
                }
                GlassDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_auto_select_title),
                    desc = stringResource(R.string.settings_auto_select_desc),
                    icon = GlassIcons.Bolt,
                    checked = settings.autoSelect.enabled,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(enabled = checked)) }
                    },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_AUTO_SELECT,
                    modifier = Modifier.testTag("settings_auto_select_switch")
                )
                AnimatedVisibility(visible = settings.autoSelect.enabled) {
                    var excludedText by remember(settings.autoSelect.excludedCountries) {
                        mutableStateOf(settings.autoSelect.excludedCountries.joinToString(","))
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_auto_select_group),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                        GlassSegmented(
                            options = listOf(
                                "ALL" to stringResource(R.string.settings_auto_select_group_all),
                                "SELECTED" to stringResource(R.string.settings_auto_select_group_selected)
                            ),
                            selected = settings.autoSelect.groupMode.uppercase(),
                            onSelect = { mode ->
                                onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(groupMode = mode)) }
                            },
                            modifier = Modifier.testTag("settings_auto_select_group_segmented")
                        )
                        Text(
                            text = stringResource(R.string.settings_auto_select_sweep),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                        val sweepOptions = listOf(5, 10, 30)
                        GlassSegmented(
                            options = sweepOptions.map { mins ->
                                mins to fmtDigits(stringResource(R.string.settings_auto_select_sweep_min, mins))
                            },
                            selected = if (settings.autoSelect.sweepIntervalMinutes in sweepOptions) settings.autoSelect.sweepIntervalMinutes else 10,
                            onSelect = { mins ->
                                onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(sweepIntervalMinutes = mins)) }
                            },
                            modifier = Modifier.testTag("settings_auto_select_sweep_segmented")
                        )
                        Text(
                            text = fmtDigits(stringResource(R.string.settings_auto_select_margin, settings.autoSelect.switchMarginPercent)),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.textSecondary
                        )
                        val marginOptions = listOf(10, 20, 30, 40, 50)
                        GlassSegmented(
                            options = marginOptions.map { pct -> pct to fmtDigits("$pct%") },
                            selected = if (settings.autoSelect.switchMarginPercent in marginOptions) settings.autoSelect.switchMarginPercent else 30,
                            onSelect = { pct ->
                                onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(switchMarginPercent = pct)) }
                            },
                            modifier = Modifier.testTag("settings_auto_select_margin_segmented")
                        )
                        OutlinedTextField(
                            value = excludedText,
                            onValueChange = { raw ->
                                excludedText = raw
                                val parsed = raw.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
                                onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(excludedCountries = parsed)) }
                            },
                            label = { Text(stringResource(R.string.settings_auto_select_exclude)) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            colors = novaOutlinedTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_auto_select_exclude_input")
                        )
                    }
                }
                GlassDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_prefer_last),
                    desc = stringResource(R.string.settings_prefer_last_desc),
                    icon = GlassIcons.Speed,
                    checked = settings.preferLastGoodGateway,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(preferLastGoodGateway = checked) } },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_PREFER_LAST_GOOD
                )
                GlassDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_fresh_after_drop),
                    desc = stringResource(R.string.settings_fresh_after_drop_desc),
                    icon = GlassIcons.Refresh,
                    checked = settings.freshAfterDrop,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(freshAfterDrop = checked) } },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_FRESH_AFTER_DROP,
                    modifier = Modifier.testTag("settings_fresh_after_drop_switch")
                )
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_local_ports),
                    desc = fmtDigits("SOCKS5 :${settings.localSocksPort} · HTTP :${settings.localHttpPort}"),
                    icon = GlassIcons.Server,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_LOCAL_PORTS,
                    onClick = onOpenPortsDialog
                )
                GlassDivider()
                SettingsToggleRow(
                    title = stringResource(R.string.settings_fixed_socks_title),
                    desc = if (runtimeStatus.fixedRelayActive && runtimeStatus.fixedRelayPortFallbackUsed) {
                        fmtDigits(
                            stringResource(
                                R.string.settings_fixed_socks_port_fallback,
                                runtimeStatus.fixedRelayRequestedPort,
                                runtimeStatus.fixedRelayPort
                            )
                        )
                    } else {
                        stringResource(R.string.settings_fixed_socks_desc)
                    },
                    icon = GlassIcons.Lock,
                    checked = settings.fixedSocksRelayEnabled,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(fixedSocksRelayEnabled = checked) }
                        onReconfigureFixedRelay()
                    },
                    highlighted = highlightedRowId == SettingsRowIds.CONN_FIXED_SOCKS,
                    modifier = Modifier.testTag("settings_fixed_socks_switch")
                )
                if (settings.fixedSocksRelayEnabled) {
                    GlassDivider()
                    SettingsToggleRow(
                        title = stringResource(R.string.settings_fixed_socks_no_auth_local),
                        desc = stringResource(R.string.settings_fixed_socks_no_auth_local_desc),
                        icon = GlassIcons.LockShield,
                        checked = settings.fixedSocksNoAuthLocal && !settings.shareProxyOnLan,
                        enabled = !settings.shareProxyOnLan,
                        onCheckedChange = { checked ->
                            if (!settings.shareProxyOnLan) {
                                onUpdateSettings { it.copy(fixedSocksNoAuthLocal = checked) }
                                onReconfigureFixedRelay()
                            }
                        },
                        highlighted = highlightedRowId == SettingsRowIds.CONN_FIXED_SOCKS_NO_AUTH,
                        modifier = Modifier.testTag("settings_fixed_socks_no_auth_switch")
                    )
                    GlassDivider()
                    SettingsLinkRow(
                        title = stringResource(R.string.settings_fixed_socks_regen_btn),
                        desc = settings.fixedSocksUser.takeIf { it.isNotBlank() }?.let { "User: $it" } ?: "",
                        icon = GlassIcons.Refresh,
                        showChevron = false,
                        highlighted = highlightedRowId == SettingsRowIds.CONN_FIXED_SOCKS_REGEN,
                        onClick = onRegenerateFixedSocksCredentials,
                        modifier = Modifier.testTag("settings_fixed_socks_regen_row")
                    )
                }
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_sni_fallback_list),
                    desc = fmtDigits(stringResource(R.string.settings_sni_fallback_list_desc, settings.sniFallbackList.size)),
                    icon = GlassIcons.Globe,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_SNI_FALLBACK,
                    onClick = onOpenSniFallbackDialog,
                    modifier = Modifier.testTag("settings_sni_fallback_row")
                )
                GlassDivider()
                // H5/H6: Anti-filter scan lives once under Connection > Advanced
                BoxSpacerWrap(highlighted = highlightedRowId == SettingsRowIds.CONN_ANTI_FILTER) {
                    AntiFilterSettingsCard(
                        state = antiFilterUiState,
                        autoRunEnabled = settings.antiFilterAutoRun,
                        onToggleAutoRun = { enabled -> onUpdateSettings { it.copy(antiFilterAutoRun = enabled) } },
                        onRunScanAndFix = onOpenUnifiedDiagnostics,
                        onCancelScan = onCancelAntiFilterScan,
                        onSaveRemedy = onSaveAntiFilterRemedy,
                        onRevertRemedy = onRevertAntiFilterRemedy,
                        onForget = onForgetAntiFilter
                    )
                }
                GlassDivider()
                SettingsLinkRow(
                    title = stringResource(R.string.settings_reset_learned),
                    desc = stringResource(R.string.settings_reset_learned_desc),
                    icon = GlassIcons.Refresh,
                    showChevron = false,
                    highlighted = highlightedRowId == SettingsRowIds.CONN_RESET_LEARNED,
                    onClick = onResetLearnedSettings,
                    modifier = Modifier.testTag("settings_reset_learned_row")
                )
            }
        }
    }
}

@Composable
private fun BoxSpacerWrap(
    highlighted: Boolean,
    content: @Composable () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().settingsRowHighlight(highlighted)) {
        content()
    }
}

@Composable
private fun TunEngineOptionCard(
    title: String,
    subtitle: String?,
    selected: Boolean,
    enabled: Boolean,
    badgeText: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(14.dp)
    val baseModifier = modifier
        .fillMaxWidth()
        .defaultMinSize(minHeight = 48.dp)
        .alpha(if (enabled) 1f else 0.55f)
        .clip(shape)
        .background(
            color = if (selected) look.accent.copy(alpha = 0.22f) else look.fill2,
            shape = shape
        )
        .border(
            width = if (selected) 1.2.dp else 0.8.dp,
            color = if (selected) look.accent.copy(alpha = 0.72f) else look.separator,
            shape = shape
        )
    val interactiveModifier = if (enabled) {
        baseModifier.tvFocusable(
            shape = shape,
            scaleOnFocus = 1.02f,
            role = Role.RadioButton,
            onClick = onClick
        )
    } else {
        baseModifier
    }
    Row(
        modifier = interactiveModifier
            .semantics { this.selected = selected }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = look.textPrimary
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = look.textSecondary
                )
            }
        }
        if (badgeText != null) {
            Spacer(modifier = Modifier.width(8.dp))
            GlassBadge(text = badgeText, color = look.textMuted)
        } else if (selected) {
            Spacer(modifier = Modifier.width(8.dp))
            Icon(
                imageVector = GlassIcons.Check,
                contentDescription = null,
                tint = look.accent,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
