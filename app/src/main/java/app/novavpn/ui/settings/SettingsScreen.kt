// Structure inspired by mornyeapp/Mornye (LGPL-3.0) settings architecture (adapted to Jetpack Compose for Nova)
package app.novavpn.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.novavpn.core.net.NetworkProfile
import app.novavpn.data.store.GeoDiagnosticsState
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.GeoBatchUpdateProgress
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.InstalledAppInfo
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.service.AutoConnectCoordinator
import app.novavpn.service.AutoConnectDecision
import app.novavpn.ui.NovaVpnViewModel
import app.novavpn.ui.design.NovaBrandTitle
import app.novavpn.ui.design.NovaCategoryRow
import app.novavpn.ui.design.NovaDivider
import app.novavpn.ui.design.NovaGroup
import app.novavpn.ui.design.NovaLargeHeader
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.design.NovaSearchField
import app.novavpn.ui.design.NovaStateBadge
import app.novavpn.ui.design.NovaTokens
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.TopBarFrostOverlay
import app.novavpn.ui.glass.layerBackdrop
import app.novavpn.ui.glass.rememberLayerBackdrop
import app.novavpn.ui.glass.rememberTopBarFrostProgress
import app.novavpn.ui.theme.fmtDigits
import com.example.BuildConfig
import com.example.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * Round 21 Settings Hub:
 * - H1: Top search bar (Persian/Arabic normalized) + 3 grouped category cards
 *   [Connection | Network & Sharing | Firefox VPN], [Appearance | Privacy], [Updates | About]
 * - H2: State-based sub-page navigation with rememberSaveable + BackHandler while keeping bottom tab bar
 * - H3..H7: Uniform rows, Appearance live preview, Connection progressive disclosure, TV D-pad focus
 *
 * Legacy DataStore key `expandedSettingsSections` remains untouched and safely readable.
 */
@Composable
fun SettingsScreen(
    settings: AppSettings,
    installedApps: List<InstalledAppInfo>,
    logs: List<LogEntry> = emptyList(),
    logsFlow: StateFlow<List<LogEntry>>? = null,
    updateInfo: UpdateInfo,
    batteryOptimizationIgnored: Boolean,
    geoResources: List<GeoResourceItem> = emptyList(),
    isUpdatingGeoResources: Boolean = false,
    geoBatchProgress: GeoBatchUpdateProgress? = null,
    updatingGeoIds: Set<String> = emptySet(),
    unresolvedGeoTags: List<String> = emptyList(),
    geoDiagnostics: GeoDiagnosticsState = GeoDiagnosticsState(),
    geoActionError: String? = null,
    compiledGeo: GeoDatParser.CompiledProfileGeoRules = GeoDatParser.CompiledProfileGeoRules(),
    onRefreshBatteryOptimizationState: () -> Unit = {},
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    @Suppress("UNUSED_PARAMETER")
    onToggleSection: (String) -> Unit = { sectionId ->
        onUpdateSettings { s ->
            val next = s.expandedSettingsSections.toMutableSet()
            if (!next.add(sectionId)) next.remove(sectionId)
            s.copy(expandedSettingsSections = next)
        }
    },
    @Suppress("UNUSED_PARAMETER")
    onSetAllSectionsExpanded: (Boolean) -> Unit = { expandAll ->
        onUpdateSettings { s ->
            s.copy(
                expandedSettingsSections = if (expandAll) NovaVpnViewModel.ALL_SETTINGS_SECTION_KEYS.toSet() else emptySet()
            )
        }
    },
    onLoadApps: () -> Unit,
    onExportBackup: ((String) -> Unit) -> Unit,
    onImportBackup: (String) -> Unit,
    onClearLogs: () -> Unit,
    onCheckUpdates: (String) -> Unit,
    onDownloadUpdate: () -> Unit,
    onRetryInstallUpdate: () -> Unit,
    onOpenVpnSettings: () -> Unit,
    onRequestVpnPermission: () -> Unit = {},
    onRequestNotifications: () -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {},
    onOpenUsageAccessSettings: () -> Unit = {},
    onOpenBatterySettings: () -> Unit,
    onVerifyBatteryOptimization: () -> Unit = {},
    onConfirmXiaomiBattery: () -> Unit = {},
    onOpenXiaomiAutoStart: () -> Unit = {},
    onOpenOemBackgroundSettings: () -> Unit = {},
    onDismissTvBuildHint: () -> Unit = {},
    onClearGeoError: () -> Unit = {},
    onAddGeoFromUri: (Uri) -> Unit = {},
    onAddGeoFromUrl: (String, String?) -> Unit = { _, _ -> },
    onImportGeoFromQr: (Uri) -> Unit = {},
    onUpdateAllGeoResources: () -> Unit = {},
    onRefreshSingleGeoResource: (String) -> Unit = {},
    onDeleteGeoResource: (String) -> Unit = {},
    onApplySuggestedIranGeoRules: () -> Unit = {},
    onToggleGeoRuleExclusion: (String) -> Unit = {},
    onSetDisableAllGeoDirect: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(disableAllGeoDirectRules = enabled) }
    },
    onSetUseFullIranDat: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(useFullIranDatDirectList = enabled) }
    },
    onSetApplyOnChainedRoutes: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(applyGeoDirectOnChainedRoutes = enabled) }
    },
    onSetDebugConnections: (Boolean) -> Unit = { enabled ->
        onUpdateSettings { it.copy(debugConnections = enabled) }
    },
    onUpdateSniFallbackList: (List<String>) -> Unit = { list ->
        onUpdateSettings { it.copy(sniFallbackList = list) }
    },
    runtimeStatus: VpnRuntimeStatus = VpnRuntimeStatus(),
    activeMtu: Int? = null,
    networkProfile: NetworkProfile? = null,
    onRunAutoNetworkProfile: () -> Unit = {},
    onOpenUnifiedDiagnostics: () -> Unit = onRunAutoNetworkProfile,
    onResetLearnedSettings: () -> Unit = {
        onUpdateSettings { app.novavpn.core.net.diag.NetworkKnowledgeStore.resetAll(it) }
    },
    onTestAutoConnect: (suspend (AutoConnectSettings) -> AutoConnectDecision)? = null,
    userStoppedAtMs: Long = 0L,
    onOpenExtensions: () -> Unit = {},
    onOpenFirefox: () -> Unit = {},
    onBuildDiagnosticReport: () -> String = { "" },
    onReconfigureFixedRelay: () -> Unit = {},
    onTestLanReachability: ((String) -> Unit) -> Unit = {},
    onPostMessage: (String) -> Unit = {},
    onTabBarShrinkChanged: (Boolean) -> Unit = {},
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
    onSetAnimationSpeed: (Float) -> Unit = { speed ->
        onUpdateSettings { it.copy(glass = it.glass.copy(animationSpeed = speed.coerceIn(0.5f, 2.0f))) }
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
    }
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // H2: Saveable sub-page & search state survives rotation/process death
    var activeCategoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var highlightedRowId by rememberSaveable { mutableStateOf<String?>(null) }
    var scrollToRowId by rememberSaveable { mutableStateOf<String?>(null) }

    val activeCategory = SettingsCategory.fromId(activeCategoryId)

    LaunchedEffect(highlightedRowId) {
        if (highlightedRowId != null) {
            delay(1_800L)
            highlightedRowId = null
        }
    }

    // H2: System back returns from sub-page to Settings hub
    BackHandler(enabled = activeCategory != null) {
        activeCategoryId = null
        highlightedRowId = null
        scrollToRowId = null
    }

    // Live permission checks on resume
    var notifAllowedLive by remember(context) {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        )
    }
    var vpnGrantedLive by remember(context) {
        mutableStateOf(runCatching { VpnService.prepare(context) == null }.getOrDefault(false))
    }
    var usageAccessGrantedLive by remember(context) {
        mutableStateOf(AutoConnectCoordinator.hasUsageAccess(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifAllowedLive = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                vpnGrantedLive = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
                usageAccessGrantedLive = AutoConnectCoordinator.hasUsageAccess(context)
                onRefreshBatteryOptimizationState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Dialog / sheet visibility states
    var showSplitPicker by remember { mutableStateOf(false) }
    var showAutoConnect by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var exportedJson by remember { mutableStateOf<String?>(null) }
    var showPortsDialog by remember { mutableStateOf(false) }
    var showSniFallbackDialog by remember { mutableStateOf(false) }
    var showSystemKillSwitchDialog by remember { mutableStateOf(false) }
    var showGeoResourcesDialog by rememberSaveable { mutableStateOf(false) }

    val logEntryCount = logsFlow?.value?.size ?: logs.size
    val goBackToHub = {
        activeCategoryId = null
        highlightedRowId = null
        scrollToRowId = null
    }

    val motionSpeed = app.novavpn.ui.glass.NovaMotion.speed
    AnimatedContent(
        targetState = activeCategory,
        transitionSpec = {
            fadeIn(app.novavpn.ui.glass.NovaMotion.scaledTween(180, motionSpeed)) togetherWith
                fadeOut(app.novavpn.ui.glass.NovaMotion.scaledTween(140, motionSpeed))
        },
        label = "settings_category_nav"
    ) { category ->
        when (category) {
            null -> SettingsHubContent(
                settings = settings,
                runtimeStatus = runtimeStatus,
                networkProfile = networkProfile,
                updateInfo = updateInfo,
                searchQuery = searchQuery,
                onSearchQueryChange = { searchQuery = it },
                onOpenCategory = { cat ->
                    if (cat.isExternalScreen) {
                        onOpenFirefox()
                    } else {
                        activeCategoryId = cat.id
                    }
                },
                onJumpToEntry = { entry ->
                    if (entry.category.isExternalScreen) {
                        onOpenFirefox()
                    } else {
                        searchQuery = ""
                        activeCategoryId = entry.category.id
                        scrollToRowId = entry.id
                        highlightedRowId = entry.id
                    }
                },
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.CONNECTION -> SettingsConnectionPage(
                settings = settings,
                installedApps = installedApps,
                runtimeStatus = runtimeStatus,
                batteryOptimizationIgnored = batteryOptimizationIgnored,
                notifAllowedLive = notifAllowedLive,
                vpnGrantedLive = vpnGrantedLive,
                usageAccessGrantedLive = usageAccessGrantedLive,
                highlightedRowId = highlightedRowId,
                scrollToRowId = scrollToRowId,
                onScrollHandled = { scrollToRowId = null },
                onUpdateSettings = onUpdateSettings,
                onLoadApps = onLoadApps,
                onOpenAutoConnect = { showAutoConnect = true },
                onOpenPortsDialog = { showPortsDialog = true },
                onOpenSniFallbackDialog = { showSniFallbackDialog = true },
                onRequestNotifications = onRequestNotifications,
                onOpenNotificationSettings = onOpenNotificationSettings,
                onRequestVpnPermission = onRequestVpnPermission,
                onOpenUsageAccessSettings = onOpenUsageAccessSettings,
                onOpenBatterySettings = onOpenBatterySettings,
                onVerifyBatteryOptimization = onVerifyBatteryOptimization,
                onConfirmXiaomiBattery = onConfirmXiaomiBattery,
                onOpenXiaomiAutoStart = onOpenXiaomiAutoStart,
                onOpenOemBackgroundSettings = onOpenOemBackgroundSettings,
                onOpenUnifiedDiagnostics = onOpenUnifiedDiagnostics,
                onResetLearnedSettings = onResetLearnedSettings,
                onBuildDiagnosticReport = onBuildDiagnosticReport,
                onPostMessage = onPostMessage,
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.NETWORK -> SettingsNetworkPage(
                settings = settings,
                runtimeStatus = runtimeStatus,
                activeMtu = activeMtu,
                networkProfile = networkProfile,
                geoResources = geoResources,
                unresolvedGeoTags = unresolvedGeoTags,
                highlightedRowId = highlightedRowId,
                scrollToRowId = scrollToRowId,
                onScrollHandled = { scrollToRowId = null },
                onUpdateSettings = onUpdateSettings,
                onOpenUnifiedDiagnostics = onOpenUnifiedDiagnostics,
                onOpenSplitPicker = { showSplitPicker = true },
                onOpenGeoResources = { showGeoResourcesDialog = true },
                onOpenExtensions = onOpenExtensions,
                onReconfigureFixedRelay = onReconfigureFixedRelay,
                onTestLanReachability = onTestLanReachability,
                onPostMessage = onPostMessage,
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.APPEARANCE -> SettingsAppearancePage(
                settings = settings,
                highlightedRowId = highlightedRowId,
                scrollToRowId = scrollToRowId,
                onScrollHandled = { scrollToRowId = null },
                onUpdateSettings = onUpdateSettings,
                onPreviewClarity = onPreviewClarity,
                onCommitClarity = onCommitClarity,
                onSetFullLiquidGlass = onSetFullLiquidGlass,
                onSetGlassOutlines = onSetGlassOutlines,
                onSelectAppIcon = onSelectAppIcon,
                onSetMatchAppIconColor = onSetMatchAppIconColor,
                onSetUseSystemFont = onSetUseSystemFont,
                onSetHeroAnimations = onSetHeroAnimations,
                onSetAnimationSpeed = onSetAnimationSpeed,
                onSetPerformanceMode = onSetPerformanceMode,
                onImportCustomFont = onImportCustomFont,
                onRemoveCustomFont = onRemoveCustomFont,
                onSetAlwaysBlur = onSetAlwaysBlur,
                onSetInterfaceScale = onSetInterfaceScale,
                onSetHideStatusBar = onSetHideStatusBar,
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.PRIVACY -> SettingsPrivacyPage(
                settings = settings,
                logEntryCount = logEntryCount,
                highlightedRowId = highlightedRowId,
                scrollToRowId = scrollToRowId,
                onScrollHandled = { scrollToRowId = null },
                onUpdateSettings = onUpdateSettings,
                onOpenSystemKillSwitch = { showSystemKillSwitchDialog = true },
                onOpenBackupRestore = {
                    onExportBackup { raw ->
                        exportedJson = raw
                        showBackupDialog = true
                    }
                },
                onSetDebugConnections = onSetDebugConnections,
                onOpenLogs = { showLogs = true },
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.UPDATES -> SettingsUpdatesPage(
                settings = settings,
                updateInfo = updateInfo,
                onDismissTvBuildHint = onDismissTvBuildHint,
                onCheckUpdates = onCheckUpdates,
                onDownloadUpdate = onDownloadUpdate,
                onRetryInstallUpdate = onRetryInstallUpdate,
                onPostMessage = onPostMessage,
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.ABOUT -> SettingsAboutPage(
                highlightedRowId = highlightedRowId,
                onPostMessage = onPostMessage,
                onBack = goBackToHub,
                onTabBarShrinkChanged = onTabBarShrinkChanged
            )

            SettingsCategory.FIREFOX -> Unit // handled externally via onOpenFirefox()
        }
    }

    // Existing dialogs / sheets
    if (showSystemKillSwitchDialog) {
        GlassModalDialog(
            onDismissRequest = { showSystemKillSwitchDialog = false },
            title = stringResource(R.string.settings_always_on_dialog_title),
            icon = GlassIcons.Lock
        ) {
            Text(
                text = stringResource(R.string.settings_always_on_dialog_body),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textSecondary
            )
            Spacer(modifier = Modifier.size(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_close),
                    onClick = { showSystemKillSwitchDialog = false }
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.settings_open_vpn_settings),
                    prominent = true,
                    onClick = {
                        showSystemKillSwitchDialog = false
                        onOpenVpnSettings()
                    }
                )
            }
        }
    }

    if (showSplitPicker) {
        SplitTunnelPickerDialog(
            mode = settings.splitTunnelMode,
            selectedPackages = settings.splitTunnelPackages,
            installedApps = installedApps,
            onLoadApps = onLoadApps,
            onSave = { mode, pkgs ->
                onUpdateSettings { it.copy(splitTunnelMode = mode, splitTunnelPackages = pkgs) }
                showSplitPicker = false
            },
            onDismiss = { showSplitPicker = false }
        )
    }

    if (showAutoConnect) {
        val autoConnectContext = LocalContext.current
        LaunchedEffect(showAutoConnect) {
            AutoConnectCoordinator.getStatus(autoConnectContext)
        }
        val autoConnectStatus by AutoConnectCoordinator.runtimeStatus.collectAsStateWithLifecycle()
        AutoConnectDialog(
            current = settings.autoConnect,
            runtimeStatus = autoConnectStatus,
            installedApps = installedApps,
            userStoppedAtMs = userStoppedAtMs,
            onLoadApps = onLoadApps,
            onTestRule = onTestAutoConnect,
            onSave = { updated ->
                onUpdateSettings { it.copy(autoConnect = updated) }
                showAutoConnect = false
            },
            onDismiss = { showAutoConnect = false }
        )
    }

    if (showLogs) {
        val dialogLogs = if (logsFlow != null) {
            logsFlow.collectAsStateWithLifecycle().value
        } else {
            logs
        }
        LogsViewerDialog(
            logs = dialogLogs,
            onClear = onClearLogs,
            onPostMessage = onPostMessage,
            onDismiss = { showLogs = false }
        )
    }

    if (showBackupDialog) {
        BackupRestoreDialog(
            exportedJson = exportedJson,
            onImportJson = { raw ->
                onImportBackup(raw)
                showBackupDialog = false
            },
            onDismiss = { showBackupDialog = false }
        )
    }

    if (showPortsDialog) {
        PortsEditorDialog(
            settings = settings,
            onSave = { socks, http ->
                onUpdateSettings {
                    it.copy(
                        localSocksPort = socks,
                        localHttpPort = http,
                        portsInitialized = true,
                        customPortsFixed = true
                    )
                }
                showPortsDialog = false
            },
            onDismiss = { showPortsDialog = false }
        )
    }

    if (showSniFallbackDialog) {
        SniFallbackListDialog(
            currentList = settings.sniFallbackList,
            onSave = { list ->
                onUpdateSniFallbackList(list)
                showSniFallbackDialog = false
            },
            onDismiss = { showSniFallbackDialog = false }
        )
    }

    if (showGeoResourcesDialog) {
        GeoResourcesDialog(
            resources = geoResources,
            isUpdatingAll = isUpdatingGeoResources,
            batchProgress = geoBatchProgress,
            updatingIds = updatingGeoIds,
            unresolvedTags = unresolvedGeoTags,
            availableTags = geoDiagnostics.availableTags,
            suggestIranDatPreset = geoDiagnostics.suggestIranDatPreset,
            errorMessage = geoActionError,
            settings = settings,
            compiledGeo = compiledGeo,
            onClearError = onClearGeoError,
            onAddFromFile = onAddGeoFromUri,
            onAddFromUrl = onAddGeoFromUrl,
            onImportFromQr = onImportGeoFromQr,
            onUpdateAll = onUpdateAllGeoResources,
            onRefreshSingle = onRefreshSingleGeoResource,
            onDeleteResource = onDeleteGeoResource,
            onApplyIranDatSuggestion = onApplySuggestedIranGeoRules,
            onToggleRuleExclusion = onToggleGeoRuleExclusion,
            onSetDisableAllGeoDirect = onSetDisableAllGeoDirect,
            onSetUseFullIranDat = onSetUseFullIranDat,
            onSetApplyOnChainedRoutes = onSetApplyOnChainedRoutes,
            onOpenExtensions = {
                onClearGeoError()
                showGeoResourcesDialog = false
                onOpenExtensions()
            },
            onPostMessage = onPostMessage,
            onDismiss = {
                onClearGeoError()
                showGeoResourcesDialog = false
            }
        )
    }
}

@Composable
private fun SettingsHubContent(
    settings: AppSettings,
    runtimeStatus: VpnRuntimeStatus,
    networkProfile: NetworkProfile?,
    updateInfo: UpdateInfo,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onOpenCategory: (SettingsCategory) -> Unit,
    onJumpToEntry: (SettingsIndexEntry) -> Unit,
    onTabBarShrinkChanged: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val firstCategoryFocus = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) runCatching { firstCategoryFocus.requestFocus() }
    }

    val searchResults = remember(searchQuery, context) {
        if (searchQuery.isBlank()) {
            emptyList()
        } else {
            SettingsSearchIndex.filter(
                query = searchQuery,
                titleProvider = { res -> context.getString(res) },
                descProvider = { res -> context.getString(res) },
                categoryTitleProvider = { res -> context.getString(res) }
            )
        }
    }

    val modeLabel = stringResource(
        if (settings.vpnMode == VpnMode.VPN) R.string.settings_mode_vpn
        else R.string.settings_mode_proxy
    )
    val tunLabel = when (settings.tunEnginePreference) {
        TunEnginePreference.SINGBOX_ONLY -> "sing-box"
        TunEnginePreference.HEV_SOCKS5_ONLY -> "hev-socks5"
        TunEnginePreference.HEV_SOCKS5_TCP_ONLY -> "hev-tcp"
        TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV -> stringResource(R.string.tun_engine_auto)
    }
    val connectionSummary = "$modeLabel · $tunLabel"
    val networkSummary = buildList {
        runtimeStatus.activeOperatorName.takeIf { it.isNotBlank() }?.let { add(it) }
            ?: networkProfile?.operatorKey?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (settings.shareProxyOnLan) add("LAN")
    }.joinToString(" · ")
    val themeLabel = when (settings.themeMode) {
        AppThemeMode.DARK -> stringResource(R.string.settings_dark)
        AppThemeMode.AMOLED -> stringResource(R.string.settings_amoled)
        AppThemeMode.LIGHT -> stringResource(R.string.settings_light)
        AppThemeMode.SYSTEM -> stringResource(R.string.settings_system)
    }
    val appearanceSummary = "$themeLabel · ${settings.glass.tint.name.lowercase().replaceFirstChar(Char::uppercase)}"
    val updatesSummary = if (updateInfo.updateAvailable) {
        stringResource(R.string.settings_cat_updates_available)
    } else {
        fmtDigits("v${BuildConfig.VERSION_NAME}")
    }
    val aboutSummary = fmtDigits("v${BuildConfig.VERSION_NAME} · ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")

    val palette = NovaPalette.current
    val hubBackdrop = rememberLayerBackdrop()
    val hubFrost = rememberTopBarFrostProgress(listState = listState)

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .layerBackdrop(hubBackdrop),
            contentPadding = if (isTv) {
                PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
            } else {
                PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 112.dp)
            },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "header") {
                Spacer(
                    modifier = Modifier
                        .then(if (isTv) Modifier else Modifier.statusBarsPadding())
                        .height(92.dp)
                )
            }

        // H1: Flat rounded Mornye search bar
        item(key = "search_bar") {
            NovaSearchField(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                placeholder = stringResource(R.string.settings_search_placeholder),
                clearContentDescription = stringResource(R.string.settings_search_clear),
                inputTestTag = "settings_search_input",
                clearTestTag = "settings_search_clear",
                modifier = Modifier.widthIn(max = contentMaxWidth)
            )
        }

        if (searchQuery.isNotBlank()) {
            item(key = "search_results") {
                NovaGroup(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    if (searchResults.isEmpty()) {
                        Text(
                            text = stringResource(R.string.settings_search_no_results),
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(NovaTokens.rowPaddingH)
                        )
                    } else {
                        searchResults.forEachIndexed { idx, entry ->
                            if (idx > 0) NovaDivider()
                            val catTitle = stringResource(entry.category.titleRes)
                            val rowTitle = stringResource(entry.titleRes)
                            val descText = entry.descRes?.let { stringResource(it) }
                            SettingsLinkRow(
                                title = "$catTitle › $rowTitle",
                                desc = descText,
                                icon = categoryIcon(entry.category),
                                iconTint = categoryAccentColor(entry.category, palette.accent),
                                onClick = { onJumpToEntry(entry) },
                                modifier = Modifier.testTag("settings_search_result_${entry.id}")
                            )
                        }
                    }
                }
            }
        } else {
            // Clean flat Mornye status & appearance overview card
            item(key = "mornye_settings_hero") {
                val isConnected = runtimeStatus.state == VpnState.CONNECTED
                val statusColor = when (runtimeStatus.state) {
                    VpnState.CONNECTED -> palette.green
                    VpnState.CONNECTING, VpnState.VALIDATING, VpnState.RECONNECTING, VpnState.RECOVERING, VpnState.DISCONNECTING -> palette.blue
                    VpnState.DEGRADED, VpnState.PAUSED -> palette.orange
                    VpnState.ERROR -> palette.red
                    VpnState.DISCONNECTED -> palette.textSecondary
                }
                val statusText = when (runtimeStatus.state) {
                    VpnState.CONNECTED -> stringResource(R.string.status_connected)
                    VpnState.CONNECTING -> stringResource(R.string.status_connecting)
                    VpnState.VALIDATING -> stringResource(R.string.status_validating)
                    VpnState.DEGRADED -> stringResource(R.string.status_degraded)
                    VpnState.PAUSED -> stringResource(R.string.status_paused_tap_to_resume)
                    VpnState.ERROR -> stringResource(R.string.status_error)
                    else -> stringResource(R.string.status_disconnected)
                }
                NovaGroup(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onOpenCategory(SettingsCategory.APPEARANCE) }
                            .padding(horizontal = NovaTokens.rowPaddingH, vertical = NovaTokens.rowPaddingV),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NovaTokens.rowIconGap)
                    ) {
                        NovaStateBadge(
                            icon = if (isConnected) GlassIcons.Shield else GlassIcons.Palette,
                            tint = palette.accent,
                            size = NovaTokens.badgeInlineSize
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            NovaBrandTitle(
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.textPrimary
                            )
                            Text(
                                text = appearanceSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        GlassBadge(
                            text = statusText,
                            color = statusColor,
                            showDot = true
                        )
                    }
                }
            }

            // H1: 3 grouped category cards — [Connection | Network & Sharing | Firefox VPN], [Appearance | Privacy], [Updates | About]
            SettingsCategory.grouped.forEachIndexed { groupIdx, categories ->
                item(key = "cat_group_$groupIdx") {
                    NovaGroup(modifier = Modifier.widthIn(max = contentMaxWidth)) {
                        categories.forEachIndexed { itemIdx, category ->
                            if (itemIdx > 0) NovaDivider(insetStart = NovaTokens.rowCategoryDividerIndent)
                            val summary = when (category) {
                                SettingsCategory.CONNECTION -> connectionSummary
                                SettingsCategory.NETWORK -> networkSummary
                                SettingsCategory.FIREFOX -> stringResource(R.string.settings_cat_firefox_summary)
                                SettingsCategory.APPEARANCE -> appearanceSummary
                                SettingsCategory.PRIVACY -> stringResource(R.string.settings_cat_privacy_summary)
                                SettingsCategory.UPDATES -> updatesSummary
                                SettingsCategory.ABOUT -> aboutSummary
                            }
                            NovaCategoryRow(
                                title = stringResource(category.titleRes),
                                description = summary,
                                icon = categoryIcon(category),
                                iconTint = if (category == SettingsCategory.UPDATES && updateInfo.updateAvailable) {
                                    palette.orange
                                } else {
                                    categoryAccentColor(category, palette.accent)
                                },
                                badgeText = if (category == SettingsCategory.UPDATES && updateInfo.updateAvailable) "!" else null,
                                badgeColor = palette.orange,
                                focusRequester = if (groupIdx == 0 && itemIdx == 0) firstCategoryFocus else null,
                                onClick = { onOpenCategory(category) },
                                modifier = Modifier.testTag("settings_category_${category.id}")
                            )
                        }
                    }
                }
            }
        }
        }

        TopBarFrostOverlay(
            progress = hubFrost,
            surfaceColor = palette.background,
            backdrop = hubBackdrop,
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            NovaLargeHeader(
                title = stringResource(R.string.settings_title),
                listState = listState,
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .then(if (isTv) Modifier.padding(top = 36.dp, start = 24.dp, end = 48.dp) else Modifier.statusBarsPadding().padding(start = 16.dp, end = 16.dp, top = 8.dp))
                    .widthIn(max = contentMaxWidth)
            )
        }
    }
}

private fun categoryIcon(category: SettingsCategory): ImageVector = when (category) {
    SettingsCategory.CONNECTION -> GlassIcons.Bolt
    SettingsCategory.NETWORK -> GlassIcons.Globe
    SettingsCategory.FIREFOX -> GlassIcons.PersonCircle
    SettingsCategory.APPEARANCE -> GlassIcons.Palette
    SettingsCategory.PRIVACY -> GlassIcons.LockShield
    SettingsCategory.UPDATES -> GlassIcons.Download
    SettingsCategory.ABOUT -> GlassIcons.Info
}

private fun categoryAccentColor(category: SettingsCategory, defaultAccent: Color): Color = when (category) {
    SettingsCategory.CONNECTION -> defaultAccent
    SettingsCategory.NETWORK -> Color(0xFF0A84FF)
    SettingsCategory.FIREFOX -> Color(0xFFFF8A3D)
    SettingsCategory.APPEARANCE -> Color(0xFF9E7BFF)
    SettingsCategory.PRIVACY -> Color(0xFF30D158)
    SettingsCategory.UPDATES -> Color(0xFF5E5CE6)
    SettingsCategory.ABOUT -> Color(0xFF648285)
}
