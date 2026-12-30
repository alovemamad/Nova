package app.novavpn.ui.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.Locale
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.novavpn.core.BatteryOptimizationPlanner
import app.novavpn.core.DevicePlatform
import app.novavpn.core.net.GitHubUpdater
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.data.store.GeoDiagnosticsState
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AppThemeMode
import app.novavpn.domain.model.AutoHealSensitivity
import app.novavpn.domain.model.DigitMode
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.GeoBatchUpdateProgress
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.AdvancedGlassMode
import app.novavpn.domain.model.GlassConnectControl
import app.novavpn.domain.model.GlassMaterial
import app.novavpn.domain.model.GlassTint
import app.novavpn.domain.model.GlassWallpaper
import app.novavpn.ui.about.WhatsNew
import app.novavpn.domain.model.InstalledAppInfo
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.ui.NovaVpnViewModel
import app.novavpn.ui.glass.GlassBadge
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassCard
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassOptionPill
import app.novavpn.ui.glass.GlassRow
import app.novavpn.ui.glass.GlassSegmented
import app.novavpn.ui.glass.GlassSwitch
import app.novavpn.ui.glass.GlassSwitchRow
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.ReportScrollShrink
import app.novavpn.ui.glass.WallpaperCatalog
import app.novavpn.ui.glass.WallpaperImportException
import app.novavpn.ui.glass.WallpaperImportFailure
import app.novavpn.ui.glass.loadWallpaperThumbnail
import app.novavpn.ui.glass.peekCachedWallpaperThumbnail
import app.novavpn.ui.glass.resolveGlassTintColor
import app.novavpn.ui.glass.novaOutlinedTextFieldColors
import app.novavpn.ui.glass.selectOnAccentColor
import app.novavpn.ui.glass.tvFocusable
import app.novavpn.ui.glass.tvReadOnlyFocusable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import com.example.BuildConfig
import com.example.R
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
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
    onToggleSection: (String) -> Unit = { sectionId ->
        onUpdateSettings { s ->
            val next = s.expandedSettingsSections.toMutableSet()
            if (!next.add(sectionId)) next.remove(sectionId)
            s.copy(expandedSettingsSections = next)
        }
    },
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
    runtimeStatus: app.novavpn.domain.model.VpnRuntimeStatus = app.novavpn.domain.model.VpnRuntimeStatus(),
    activeMtu: Int? = null,
    networkProfile: app.novavpn.core.net.NetworkProfile? = null,
    onRunAutoNetworkProfile: () -> Unit = {},
    onOpenUnifiedDiagnostics: () -> Unit = onRunAutoNetworkProfile,
    antiFilterUiState: AntiFilterUiState = AntiFilterUiState(),
    onRunAntiFilterScanAndFix: () -> Unit = {},
    onCancelAntiFilterScan: () -> Unit = {},
    onSaveAntiFilterRemedy: () -> Unit = {},
    onRevertAntiFilterRemedy: () -> Unit = {},
    onForgetAntiFilter: () -> Unit = {},
    onResetLearnedSettings: () -> Unit = {
        onUpdateSettings {
            app.novavpn.core.net.diag.NetworkKnowledgeStore.resetAll(it)
        }
    },
    onTestAutoConnect: (suspend (app.novavpn.domain.model.AutoConnectSettings) -> app.novavpn.service.AutoConnectDecision)? = null,
    userStoppedAtMs: Long = 0L,
    onOpenExtensions: () -> Unit = {},
    onOpenFirefox: () -> Unit = {},
    onBuildDiagnosticReport: () -> String = { "" },
    onRegenerateFixedSocksCredentials: () -> Unit = {},
    onReconfigureFixedRelay: () -> Unit = {},
    onTestLanReachability: ((String) -> Unit) -> Unit = {},
    onPostMessage: (String) -> Unit = {},
    onTabBarShrinkChanged: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val look = LocalGlassLook.current
    val isTv = LocalIsTv.current
    val contentMaxWidth = if (isTv) 960.dp else 600.dp
    val lifecycleOwner = LocalLifecycleOwner.current
    val listState = rememberLazyListState()
    ReportScrollShrink(listState = listState, onShrinkChanged = onTabBarShrinkChanged)
    val firstSettingFocus = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            runCatching { firstSettingFocus.requestFocus() }
        }
    }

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
        mutableStateOf(app.novavpn.service.AutoConnectCoordinator.hasUsageAccess(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifAllowedLive = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
                vpnGrantedLive = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
                usageAccessGrantedLive = app.novavpn.service.AutoConnectCoordinator.hasUsageAccess(context)
                onRefreshBatteryOptimizationState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var showSplitPicker by remember { mutableStateOf(false) }
    var showAutoConnect by remember { mutableStateOf(false) }
    var showLogs by remember { mutableStateOf(false) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var exportedJson by remember { mutableStateOf<String?>(null) }
    var showPortsDialog by remember { mutableStateOf(false) }
    var showSniFallbackDialog by remember { mutableStateOf(false) }
    var showSystemKillSwitchDialog by remember { mutableStateOf(false) }
    var showGeoResourcesDialog by rememberSaveable { mutableStateOf(false) }

    val coroutineScope = rememberCoroutineScope()
    var wallpaperIds by remember(context) { mutableStateOf(WallpaperCatalog.listIds(context)) }
    var isImportingWallpaper by remember { mutableStateOf(false) }
    var pendingDeleteWallpaperId by remember { mutableStateOf<String?>(null) }
    var showWallpaperSheet by remember { mutableStateOf(false) }

    val hasVisualPicker = remember(context) {
        ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable(context)
    }
    val hasGetContentPicker = remember(context) {
        Intent(Intent.ACTION_GET_CONTENT).setType("image/*").resolveActivity(context.packageManager) != null
    }
    val canPickWallpaper = !isTv || hasVisualPicker || hasGetContentPicker

    val handlePickedWallpaperUri: (Uri?) -> Unit = { uri ->
        if (uri != null && !isImportingWallpaper) {
            isImportingWallpaper = true
            coroutineScope.launch {
                val result = WallpaperCatalog.importFromUri(context, uri)
                isImportingWallpaper = false
                result.onSuccess { newId ->
                    wallpaperIds = WallpaperCatalog.listIds(context)
                    onUpdateSettings {
                        it.copy(glass = it.glass.copy(wallpaperImage = newId))
                    }
                }.onFailure { err ->
                    val failure = (err as? WallpaperImportException)?.failure
                    val msgRes = when (failure) {
                        WallpaperImportFailure.TOO_LARGE -> R.string.settings_wallpaper_err_too_large
                        WallpaperImportFailure.INVALID_IMAGE -> R.string.settings_wallpaper_err_invalid
                        else -> R.string.settings_wallpaper_err_io
                    }
                    onPostMessage(context.getString(msgRes))
                }
            }
        }
    }

    val fallbackGalleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri -> handlePickedWallpaperUri(uri) }

    val visualMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri -> handlePickedWallpaperUri(uri) }

    val launchWallpaperPicker: () -> Unit = {
        if (!isImportingWallpaper) {
            try {
                if (hasVisualPicker) {
                    visualMediaLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                } else {
                    fallbackGalleryLauncher.launch("image/*")
                }
            } catch (_: ActivityNotFoundException) {
                try {
                    fallbackGalleryLauncher.launch("image/*")
                } catch (_: Throwable) {
                    onPostMessage(context.getString(R.string.settings_wallpaper_err_picker_unavailable))
                }
            } catch (_: Throwable) {
                onPostMessage(context.getString(R.string.settings_wallpaper_err_picker_unavailable))
            }
        }
    }

    val expandedSections = settings.expandedSettingsSections
    val allExpanded = NovaVpnViewModel.ALL_SETTINGS_SECTION_KEYS.all { it in expandedSections }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isTv) Modifier else Modifier.statusBarsPadding()),
        contentPadding = if (isTv) {
            PaddingValues(start = 24.dp, end = 48.dp, top = 36.dp, bottom = 48.dp)
        } else {
            PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 112.dp)
        },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(
                modifier = Modifier.widthIn(max = contentMaxWidth).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = look.textPrimary
                )
                GlassCapsuleButton(
                    text = stringResource(if (allExpanded) R.string.settings_collapse_all else R.string.settings_expand_all),
                    onClick = { onSetAllSectionsExpanded(!allExpanded) },
                    modifier = Modifier.testTag("settings_expand_collapse_all")
                )
            }
        }

        // 1. CONNECTION
        item(key = "section_connection") {
            GlassAccordionSection(
                sectionId = "connection",
                title = stringResource(R.string.settings_cat_connection),
                icon = GlassIcons.Bolt,
                expanded = "connection" in expandedSections,
                onToggle = { onToggleSection("connection") },
                headerFocusRequester = firstSettingFocus,
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        stringResource(R.string.settings_operation_mode),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    GlassSegmented(
                        options = listOf(
                            VpnMode.VPN to stringResource(R.string.settings_mode_vpn),
                            VpnMode.PROXY_ONLY to stringResource(R.string.settings_mode_proxy)
                        ),
                        selected = settings.vpnMode,
                        onSelect = { mode -> onUpdateSettings { it.copy(vpnMode = mode) } },
                        modifier = Modifier.testTag("settings_mode_segmented")
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.settings_tun_engine),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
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
                                .padding(bottom = 8.dp)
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
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
                Column(modifier = Modifier.padding(vertical = 8.dp)) {
                    Text(
                        text = stringResource(R.string.settings_pause_auto_stop),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val pauseOptions = listOf(0, 5, 10, 15, 30)
                    val selectedPause = if (settings.pauseAutoStopMinutes in pauseOptions) settings.pauseAutoStopMinutes else 10
                    GlassSegmented(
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
                        modifier = Modifier.testTag("settings_pause_auto_stop_segmented")
                    )
                }
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_auto_heal),
                    subtitle = stringResource(R.string.settings_auto_heal_desc),
                    icon = GlassIcons.Bolt,
                    checked = settings.autoHealEnabled,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(autoHealEnabled = checked) } },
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
                GlassSwitchRow(
                    title = stringResource(R.string.settings_auto_select_title),
                    subtitle = stringResource(R.string.settings_auto_select_desc),
                    icon = GlassIcons.Bolt,
                    checked = settings.autoSelect.enabled,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(autoSelect = it.autoSelect.copy(enabled = checked)) }
                    },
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
                GlassSwitchRow(
                    title = stringResource(R.string.settings_prefer_last),
                    subtitle = stringResource(R.string.settings_prefer_last_desc),
                    icon = GlassIcons.Speed,
                    checked = settings.preferLastGoodGateway,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(preferLastGoodGateway = checked) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_fresh_after_drop),
                    subtitle = stringResource(R.string.settings_fresh_after_drop_desc),
                    icon = GlassIcons.Refresh,
                    checked = settings.freshAfterDrop,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(freshAfterDrop = checked) } },
                    modifier = Modifier.testTag("settings_fresh_after_drop_switch")
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_local_ports),
                    subtitle = fmtDigits("SOCKS5 :${settings.localSocksPort} · HTTP :${settings.localHttpPort}"),
                    icon = GlassIcons.Server,
                    onClick = { showPortsDialog = true }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_fixed_socks_title),
                    subtitle = if (runtimeStatus.fixedRelayActive && runtimeStatus.fixedRelayPortFallbackUsed) {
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
                    modifier = Modifier.testTag("settings_fixed_socks_switch")
                )
                if (settings.fixedSocksRelayEnabled) {
                    GlassDivider()
                    GlassSwitchRow(
                        title = stringResource(R.string.settings_fixed_socks_no_auth_local),
                        subtitle = stringResource(R.string.settings_fixed_socks_no_auth_local_desc),
                        icon = GlassIcons.LockShield,
                        checked = settings.fixedSocksNoAuthLocal && !settings.shareProxyOnLan,
                        onCheckedChange = { checked ->
                            if (!settings.shareProxyOnLan) {
                                onUpdateSettings { it.copy(fixedSocksNoAuthLocal = checked) }
                                onReconfigureFixedRelay()
                            }
                        },
                        modifier = Modifier.testTag("settings_fixed_socks_no_auth_switch")
                    )
                    GlassDivider()
                    GlassRow(
                        title = stringResource(R.string.settings_fixed_socks_regen_btn),
                        subtitle = settings.fixedSocksUser.takeIf { it.isNotBlank() }?.let { "User: $it" } ?: "",
                        icon = GlassIcons.Refresh,
                        onClick = onRegenerateFixedSocksCredentials,
                        modifier = Modifier.testTag("settings_fixed_socks_regen_row")
                    )
                }
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_sni_fallback_list),
                    subtitle = fmtDigits(stringResource(R.string.settings_sni_fallback_list_desc, settings.sniFallbackList.size)),
                    icon = GlassIcons.Globe,
                    onClick = { showSniFallbackDialog = true },
                    modifier = Modifier.testTag("settings_sni_fallback_row")
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_reset_learned),
                    subtitle = stringResource(R.string.settings_reset_learned_desc),
                    icon = GlassIcons.Refresh,
                    onClick = onResetLearnedSettings,
                    modifier = Modifier.testTag("settings_reset_learned_row")
                )
                GlassDivider()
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
                GlassRow(
                    title = stringResource(R.string.settings_auto_connect),
                    subtitle = autoConnectSummary,
                    icon = GlassIcons.Bolt,
                    onClick = { showAutoConnect = true }
                )
                GlassDivider()
                Text(
                    text = stringResource(R.string.settings_cat_permissions),
                    style = MaterialTheme.typography.labelLarge,
                    color = look.accent,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp)
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    GlassRow(
                        title = stringResource(R.string.onb_notif_perm),
                        subtitle = stringResource(
                            if (notifAllowedLive) R.string.onb_notif_allowed
                            else R.string.first_run_notif_reason
                        ),
                        icon = GlassIcons.Bell,
                        iconTint = if (notifAllowedLive) look.success else look.warning,
                        onClick = {
                            if (!notifAllowedLive) {
                                if (settings.notificationDenialCount >= 2) onOpenNotificationSettings()
                                else onRequestNotifications()
                            }
                        },
                        modifier = Modifier.testTag("settings_perm_notifications_row")
                    ) {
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
                    GlassDivider()
                }
                GlassRow(
                    title = stringResource(R.string.onb_vpn_perm),
                    subtitle = stringResource(
                        if (vpnGrantedLive) R.string.onb_vpn_granted
                        else R.string.onb_vpn_required
                    ),
                    icon = GlassIcons.Lock,
                    iconTint = if (vpnGrantedLive) look.success else look.warning,
                    onClick = { if (!vpnGrantedLive) onRequestVpnPermission() },
                    modifier = Modifier.testTag("settings_perm_vpn_row")
                ) {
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
                GlassRow(
                    title = stringResource(R.string.settings_battery_opt),
                    subtitle = batteryStatusSubtitle,
                    icon = GlassIcons.Shield,
                    iconTint = if (batteryOk) look.success else look.warning,
                    onClick = onOpenBatterySettings,
                    modifier = Modifier.testTag("settings_battery_opt_row")
                ) {
                    Icon(
                        imageVector = if (batteryOk) GlassIcons.CheckCircle else GlassIcons.Warning,
                        contentDescription = null,
                        tint = if (batteryOk) look.success else look.warning,
                        modifier = Modifier.size(20.dp)
                    )
                }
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
                            }
                            if (!isXiaomiDevice) {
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
                    app.novavpn.core.ProcessExitTracker.getTotalOemCleanerCount(context)
                }
                if (isXiaomiDevice &&
                    !settings.miuiKillerGuideDismissed &&
                    oemCleanerTotal >= app.novavpn.core.ProcessExitTracker.MIUI_GUIDANCE_KILL_THRESHOLD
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
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("Nova Report", report))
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
                    GlassRow(
                        title = stringResource(R.string.perms_usage_access_title),
                        subtitle = stringResource(
                            if (usageAccessGrantedLive) R.string.perms_usage_access_granted
                            else R.string.perms_usage_access_missing
                        ),
                        icon = GlassIcons.Apps,
                        iconTint = if (usageAccessGrantedLive) look.success else look.warning,
                        onClick = { if (!usageAccessGrantedLive) onOpenUsageAccessSettings() },
                        modifier = Modifier.testTag("settings_perm_usage_access_row")
                    ) {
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
                }
            }
        }

        // 2. NETWORK
        item(key = "section_network") {
            GlassAccordionSection(
                sectionId = "network",
                title = stringResource(R.string.settings_cat_network),
                icon = GlassIcons.Globe,
                expanded = "network" in expandedSections,
                onToggle = { onToggleSection("network") },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                GlassRow(
                    title = stringResource(R.string.settings_net_detected_operator),
                    subtitle = runtimeStatus.activeOperatorName.ifBlank { "—" },
                    icon = GlassIcons.Antenna
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_net_operator_key),
                    subtitle = networkProfile?.operatorKey?.ifBlank { "—" } ?: "—",
                    icon = GlassIcons.Globe
                )
                GlassDivider()
                val exitInfo = buildString {
                    val ip = runtimeStatus.exitIp?.takeIf { it.isNotBlank() } ?: "—"
                    append(ip)
                    val cc = runtimeStatus.exitCountryCode?.takeIf { it.isNotBlank() }
                    if (cc != null) append(" ($cc)")
                }
                GlassRow(
                    title = stringResource(R.string.settings_net_exit_info),
                    subtitle = exitInfo,
                    icon = GlassIcons.Globe
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_net_active_mtu),
                    subtitle = activeMtu?.toString() ?: "—",
                    icon = GlassIcons.Layers
                )
                GlassDivider()
                if (networkProfile != null) {
                    val profSummary = "QUIC=${if (networkProfile.quicReachable) "OK" else "NO"}, DoH=${if (networkProfile.dohReachable) "OK" else "NO"}, UDP=${networkProfile.udpScore}, IPv6=${if (networkProfile.ipv6Working) "OK" else "NO"}"
                    GlassRow(
                        title = stringResource(R.string.settings_net_profile_summary),
                        subtitle = profSummary,
                        icon = GlassIcons.Shield
                    )
                    GlassDivider()
                }
                GlassRow(
                    title = stringResource(R.string.settings_net_run_diagnose),
                    subtitle = stringResource(R.string.stats_diag_auto_network_operator, networkProfile?.operatorKey ?: "—"),
                    icon = GlassIcons.Shield,
                    iconTint = look.accent,
                    onClick = onOpenUnifiedDiagnostics,
                    modifier = Modifier.testTag("settings_net_diagnose_row")
                )
                GlassDivider()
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
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_advanced_mode),
                    subtitle = stringResource(R.string.settings_advanced_mode_desc),
                    icon = GlassIcons.Code,
                    checked = settings.advancedMode,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(advancedMode = checked) } },
                    modifier = Modifier.testTag("settings_advanced_mode_switch")
                )
                AnimatedVisibility(visible = settings.advancedMode) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_h3_opener_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = look.textPrimary
                        )
                        Text(
                            text = stringResource(R.string.settings_h3_opener_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textSecondary
                        )
                        val openerOptions = listOf(
                            "" to stringResource(R.string.profile_opener_auto),
                            "stun" to "STUN",
                            "quic-v2" to "QUIC v2",
                            "off" to stringResource(R.string.profile_opener_off)
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            openerOptions.forEach { (value, label) ->
                                GlassOptionPill(
                                    label = label,
                                    selected = settings.h3Opener == value,
                                    modifier = Modifier.testTag("settings_h3_opener_${value.ifEmpty { "auto" }}"),
                                    onClick = { onUpdateSettings { it.copy(h3Opener = value) } }
                                )
                            }
                        }
                    }
                }
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_split_tunnel),
                    subtitle = fmtDigits(stringResource(R.string.settings_apps_count, settings.splitTunnelMode.name, settings.splitTunnelPackages.size)),
                    icon = GlassIcons.Apps,
                    onClick = { showSplitPicker = true },
                    modifier = Modifier.testTag("settings_split_tunnel_row")
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_lan_share),
                    subtitle = stringResource(R.string.settings_lan_share_desc),
                    icon = GlassIcons.Antenna,
                    checked = settings.shareProxyOnLan,
                    onCheckedChange = { checked ->
                        onUpdateSettings { it.copy(shareProxyOnLan = checked) }
                        onReconfigureFixedRelay()
                    }
                )
                if (settings.shareProxyOnLan) {
                    var lanTestStatus by remember { mutableStateOf<String?>(null) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_lan_share_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.warning,
                            modifier = Modifier.testTag("settings_lan_share_warning")
                        )
                        GlassCapsuleButton(
                            text = stringResource(R.string.settings_lan_test_btn),
                            icon = GlassIcons.Speed,
                            onClick = {
                                onTestLanReachability { resultMsg ->
                                    lanTestStatus = resultMsg
                                    onPostMessage(resultMsg)
                                }
                            },
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("settings_lan_test_btn")
                        )
                        lanTestStatus?.let { msg ->
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
                GlassDivider()
                val geoEmpty = geoResources.isEmpty()
                val hasGeoErrors = geoEmpty || geoResources.any { it.status == GeoResourceStatus.ERROR } || unresolvedGeoTags.isNotEmpty()
                GlassRow(
                    title = stringResource(R.string.settings_geo_resources),
                    subtitle = if (geoEmpty) {
                        stringResource(R.string.geo_not_imported_notice)
                    } else {
                        stringResource(R.string.settings_geo_resources_desc)
                    },
                    icon = GlassIcons.Globe,
                    iconTint = if (hasGeoErrors) look.warning else look.secondaryAccent,
                    onClick = { showGeoResourcesDialog = true },
                    modifier = Modifier.testTag("settings_geo_resources_row")
                ) {
                    GlassBadge(
                        text = if (geoEmpty) {
                            stringResource(R.string.geo_not_imported_action)
                        } else {
                            fmtDigits(stringResource(R.string.settings_geo_count, geoResources.size))
                        },
                        color = if (hasGeoErrors) look.warning else look.accent
                    )
                }
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_extensions),
                    subtitle = stringResource(R.string.settings_extensions_desc),
                    icon = GlassIcons.Layers,
                    iconTint = look.accent,
                    onClick = onOpenExtensions,
                    modifier = Modifier.testTag("settings_extensions_row")
                ) {
                    GlassBadge(
                        text = fmtDigits(stringResource(R.string.settings_extensions_badge, ExtensionCatalog.plugins.size)),
                        color = look.secondaryAccent
                    )
                }
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.fx_vpn_title),
                    subtitle = stringResource(R.string.fx_shortcut_desc),
                    icon = GlassIcons.PersonCircle,
                    iconTint = look.accent,
                    onClick = onOpenFirefox,
                    modifier = Modifier.testTag("settings_firefox_row")
                ) {
                    Icon(
                        imageVector = GlassIcons.ChevronRight,
                        contentDescription = null,
                        tint = look.textMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }

        // 3. APPEARANCE
        item(key = "section_appearance") {
            GlassAccordionSection(
                sectionId = "appearance",
                title = stringResource(R.string.settings_cat_appearance),
                icon = GlassIcons.Palette,
                expanded = "appearance" in expandedSections,
                onToggle = { onToggleSection("appearance") },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    GlassSegmented(
                        options = listOf(
                            AppThemeMode.DARK to stringResource(R.string.settings_dark),
                            AppThemeMode.LIGHT to stringResource(R.string.settings_light),
                            AppThemeMode.SYSTEM to stringResource(R.string.settings_system)
                        ),
                        selected = settings.themeMode,
                        onSelect = { m -> onUpdateSettings { it.copy(themeMode = m) } }
                    )

                    Text(stringResource(R.string.settings_language), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    GlassSegmented(
                        options = listOf(
                            AppLanguage.SYSTEM to stringResource(R.string.settings_system),
                            AppLanguage.EN to "English",
                            AppLanguage.FA to "فارسی"
                        ),
                        selected = settings.language,
                        onSelect = { l -> onUpdateSettings { it.copy(language = l) } },
                        modifier = Modifier.testTag("settings_language_segmented")
                    )

                    Text(stringResource(R.string.settings_digits), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    GlassSegmented(
                        options = listOf(
                            DigitMode.LOCALE to stringResource(R.string.settings_auto),
                            DigitMode.LATIN to "123",
                            DigitMode.PERSIAN to "۱۲۳"
                        ),
                        selected = settings.digitMode,
                        onSelect = { d -> onUpdateSettings { it.copy(digitMode = d) } }
                    )

                    Text(stringResource(R.string.settings_glass_material), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    GlassSegmented(
                        options = listOf(
                            GlassMaterial.CLEAR to stringResource(R.string.settings_clear),
                            GlassMaterial.REGULAR to stringResource(R.string.settings_regular),
                            GlassMaterial.TINTED to stringResource(R.string.settings_tinted)
                        ),
                        selected = settings.glass.material,
                        onSelect = { mat -> onUpdateSettings { it.copy(glass = it.glass.copy(material = mat)) } }
                    )

                    val hasSelectedPhoto = settings.glass.wallpaperImage.isNotBlank() &&
                        settings.glass.wallpaperImage in wallpaperIds
                    val currentWallpaperLabel = if (hasSelectedPhoto) {
                        val idx = wallpaperIds.indexOf(settings.glass.wallpaperImage).coerceAtLeast(0)
                        stringResource(R.string.settings_wallpaper_item_desc, idx + 1)
                    } else {
                        wallpaperDisplayName(settings.glass.wallpaper)
                    }
                    val wpRowShape = RoundedCornerShape(14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(wpRowShape)
                            .background(look.pillSurface)
                            .border(0.8.dp, look.separator, wpRowShape)
                            .tvFocusable(shape = wpRowShape, scaleOnFocus = 1.02f) {
                                showWallpaperSheet = true
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                            .testTag("settings_wallpaper_row"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        WallpaperSwatch(
                            wallpaper = settings.glass.wallpaper,
                            photoId = if (hasSelectedPhoto) settings.glass.wallpaperImage else "",
                            modifier = Modifier.size(34.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_wallpaper),
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.Medium,
                                color = look.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = currentWallpaperLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = GlassIcons.ChevronRight,
                            contentDescription = null,
                            tint = look.textMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Text(stringResource(R.string.settings_connect_control), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GlassConnectControl.entries.forEach { ctrl ->
                            SettingsOptionPill(
                                label = ctrl.name.replace("_", " ").lowercase().replaceFirstChar(Char::uppercase),
                                selected = settings.glass.connectControl == ctrl,
                                onClick = { onUpdateSettings { it.copy(glass = it.glass.copy(connectControl = ctrl)) } }
                            )
                        }
                    }

                }

                val hasSelectedPhoto = settings.glass.wallpaperImage.isNotBlank() &&
                    settings.glass.wallpaperImage in wallpaperIds
                val photoSyncActive = hasSelectedPhoto &&
                    settings.glass.wallpaperSyncTheme &&
                    look.wallpaperTheme?.isActive == true &&
                    look.wallpaperTheme.accent.isSpecified

                GlassDivider()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    GlassSwitchRow(
                        title = stringResource(R.string.settings_dynamic_color),
                        subtitle = stringResource(
                            if (settings.dynamicColor) R.string.settings_dynamic_color_active
                            else R.string.settings_dynamic_color_inactive
                        ),
                        icon = GlassIcons.Palette,
                        checked = settings.dynamicColor,
                        onCheckedChange = { checked -> onUpdateSettings { it.copy(dynamicColor = checked) } },
                        modifier = Modifier.testTag("settings_dynamic_color_switch")
                    )
                    if (settings.dynamicColor && photoSyncActive) {
                        Text(
                            text = stringResource(R.string.settings_dynamic_color_photo_override_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = look.textMuted,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 54.dp, end = 16.dp, bottom = 8.dp)
                        )
                    }
                    if (settings.dynamicColor) {
                        val scheme = MaterialTheme.colorScheme
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 54.dp, end = 16.dp, bottom = 10.dp),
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
                    GlassRow(
                        title = stringResource(R.string.settings_dynamic_color),
                        subtitle = stringResource(R.string.settings_dynamic_color_requires_android_12),
                        icon = GlassIcons.Palette,
                        onClick = null,
                        modifier = Modifier
                            .alpha(0.55f)
                            .testTag("settings_dynamic_color_disabled_row")
                    ) {
                        GlassSwitch(
                            checked = false,
                            onCheckedChange = null,
                            enabled = false
                        )
                    }
                }

                GlassDivider()
                Column(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(stringResource(R.string.settings_accent_tint), style = MaterialTheme.typography.labelLarge, color = look.textSecondary)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val photoOverride = look.wallpaperTheme?.isActive == true &&
                            look.wallpaperTheme.accent.isSpecified &&
                            settings.glass.wallpaperSyncTheme
                        GlassTint.entries.forEach { tint ->
                            val (primaryTint, _) = resolveGlassTintColor(tint, look.isDark)
                            val selected = settings.glass.tint == tint && !look.dynamicColor && !photoOverride
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .background(primaryTint.copy(alpha = if (look.dynamicColor || photoOverride) 0.55f else 1f))
                                    .border(
                                        width = if (selected) 3.dp else 1.dp,
                                        color = if (selected) look.textPrimary else Color.Transparent,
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
                            )
                        }
                    }
                }
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_glass_lists),
                    icon = GlassIcons.Layers,
                    checked = settings.glass.glassLists,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(glassLists = checked)) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_shrink_tab_bar),
                    icon = GlassIcons.Dock,
                    checked = settings.glass.shrinkTabBar,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(shrinkTabBar = checked)) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_motion_tilt),
                    icon = GlassIcons.Sliders,
                    checked = settings.glass.motionHighlights,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(motionHighlights = checked)) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_reduce_transparency),
                    icon = GlassIcons.Sparkles,
                    checked = settings.glass.reduceTransparency,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(reduceTransparency = checked)) } }
                )
                GlassDivider()
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(
                        text = stringResource(R.string.settings_advanced_glass_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = look.textSecondary
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    GlassSegmented(
                        options = listOf(
                            AdvancedGlassMode.AUTO to stringResource(R.string.settings_advanced_glass_auto),
                            AdvancedGlassMode.ON to stringResource(R.string.settings_advanced_glass_on),
                            AdvancedGlassMode.OFF to stringResource(R.string.settings_advanced_glass_off)
                        ),
                        selected = settings.glass.advancedGlassMode,
                        onSelect = { mode ->
                            onUpdateSettings { it.copy(glass = it.glass.copy(advancedGlassMode = mode)) }
                        },
                        modifier = Modifier.testTag("settings_advanced_glass_segmented")
                    )
                }
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_home_speed),
                    icon = GlassIcons.Speed,
                    checked = settings.glass.homeSpeed,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeSpeed = checked)) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_home_timer),
                    icon = GlassIcons.Timer,
                    checked = settings.glass.homeTimer,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeTimer = checked)) } }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_home_card),
                    icon = GlassIcons.Routing,
                    checked = settings.glass.homeCard,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(glass = it.glass.copy(homeCard = checked)) } }
                )
            }
        }

        // 4. PRIVACY (App Lock & Hide from Recents intentionally removed)
        item(key = "section_privacy") {
            GlassAccordionSection(
                sectionId = "privacy",
                title = stringResource(R.string.settings_cat_privacy),
                icon = GlassIcons.LockShield,
                expanded = "privacy" in expandedSections,
                onToggle = { onToggleSection("privacy") },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                GlassSwitchRow(
                    title = stringResource(R.string.settings_keep_tun_reconnect),
                    subtitle = stringResource(R.string.settings_keep_tun_reconnect_desc),
                    icon = GlassIcons.LockShield,
                    checked = settings.keepTunOnReconnect,
                    onCheckedChange = { checked -> onUpdateSettings { it.copy(keepTunOnReconnect = checked) } },
                    modifier = Modifier.testTag("settings_keep_tun_switch")
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_always_on),
                    subtitle = stringResource(R.string.settings_always_on_desc),
                    icon = GlassIcons.Lock,
                    onClick = { showSystemKillSwitchDialog = true },
                    modifier = Modifier.testTag("settings_system_killswitch_row")
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.settings_backup_restore),
                    subtitle = stringResource(R.string.settings_backup_desc),
                    icon = GlassIcons.Archive,
                    onClick = {
                        onExportBackup { raw ->
                            exportedJson = raw
                            showBackupDialog = true
                        }
                    }
                )
                GlassDivider()
                GlassSwitchRow(
                    title = stringResource(R.string.settings_debug_connections),
                    subtitle = stringResource(R.string.settings_debug_connections_desc),
                    icon = GlassIcons.Code,
                    checked = settings.debugConnections,
                    onCheckedChange = onSetDebugConnections,
                    modifier = Modifier.testTag("settings_debug_connections_switch")
                )
                GlassDivider()
                val logEntryCount = logsFlow?.value?.size ?: logs.size
                GlassRow(
                    title = stringResource(R.string.settings_view_logs),
                    subtitle = fmtDigits(stringResource(R.string.settings_logs_count, logEntryCount)),
                    icon = GlassIcons.Logs,
                    onClick = { showLogs = true },
                    modifier = Modifier.testTag("settings_logs_row")
                )
            }
        }

        // 5. UPDATES (GitHub alovemamad/Nova)
        item(key = "section_updates") {
            GlassAccordionSection(
                sectionId = "updates",
                title = stringResource(R.string.settings_cat_updates),
                icon = GlassIcons.Download,
                expanded = "updates" in expandedSections,
                onToggle = { onToggleSection("updates") },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (BuildConfig.IS_TV && !DevicePlatform.isTv(context) && !settings.tvBuildHintDismissed) {
                        val hintShape = RoundedCornerShape(16.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(hintShape)
                                .background(look.warning.copy(alpha = 0.14f), hintShape)
                                .border(1.dp, look.warning.copy(alpha = 0.4f), hintShape)
                                .padding(12.dp)
                                .testTag("tv_build_hint_banner"),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = GlassIcons.Info,
                                    contentDescription = null,
                                    tint = look.warning,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.tv_build_hint_title),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = look.warning
                                )
                            }
                            Text(
                                text = stringResource(R.string.tv_build_hint_body),
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textPrimary
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                GlassCapsuleButton(
                                    text = stringResource(R.string.common_dismiss),
                                    onClick = onDismissTvBuildHint,
                                    modifier = Modifier.testTag("tv_build_hint_dismiss_button")
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = GlassIcons.Cloud,
                                contentDescription = null,
                                tint = look.accent,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.updates_repo_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = look.textPrimary
                                )
                                Text(
                                    text = "${stringResource(R.string.updates_installed_version, fmtDigits(BuildConfig.VERSION_NAME))} · ${stringResource(R.string.updates_repo_sub)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = look.textSecondary
                                )
                            }
                        }
                        if (updateInfo.checking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(24.dp),
                                strokeWidth = 2.5.dp,
                                color = look.accent
                            )
                        } else {
                            GlassCapsuleButton(
                                text = stringResource(R.string.updates_check_now),
                                prominent = !updateInfo.updateAvailable,
                                onClick = { onCheckUpdates(BuildConfig.VERSION_NAME) },
                                modifier = Modifier.testTag("settings_check_updates_button")
                            )
                        }
                    }

                    AnimatedVisibility(visible = updateInfo.checking || updateInfo.latestTag != null || updateInfo.error != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassDivider()
                            when {
                                updateInfo.checking -> {
                                    Text(
                                        text = stringResource(R.string.updates_checking),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.textSecondary
                                    )
                                }
                                updateInfo.error != null -> {
                                    Text(
                                        text = updateInfo.error,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = look.danger
                                    )
                                }
                                updateInfo.updateAvailable && updateInfo.latestTag != null -> {
                                    val cleanInstalled = (updateInfo.installedVersion.ifBlank { BuildConfig.VERSION_NAME })
                                        .trim().removePrefix("v").removePrefix("V")
                                    val cleanLatest = updateInfo.latestTag.trim().removePrefix("v").removePrefix("V")
                                    Text(
                                        text = fmtDigits(stringResource(R.string.update_version_transition, cleanInstalled, cleanLatest)),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = look.accent
                                    )
                                    val notesText = updateInfo.releaseNotes?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.update_empty_notes)
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(max = 220.dp)
                                            .verticalScroll(rememberScrollState())
                                            .tvReadOnlyFocusable(RoundedCornerShape(12.dp))
                                    ) {
                                        SelectionContainer {
                                            Text(
                                                text = notesText,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = look.textSecondary
                                            )
                                        }
                                    }
                                    if (updateInfo.downloading) {
                                        val pct = (updateInfo.downloadProgress * 100f).toInt().coerceIn(0, 100)
                                        Text(
                                            text = fmtDigits(stringResource(R.string.updates_downloading, pct)),
                                            style = MaterialTheme.typography.labelLarge,
                                            color = look.accent
                                        )
                                        LinearProgressIndicator(
                                            progress = { updateInfo.downloadProgress.coerceIn(0f, 1f) },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                            color = look.accent,
                                            trackColor = look.fill2
                                        )
                                    } else {
                                        if (updateInfo.downloadError != null) {
                                            Text(
                                                text = updateInfo.downloadError,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = look.danger
                                            )
                                        }
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            when {
                                                updateInfo.needsInstallPermission && updateInfo.downloadedApkPath != null -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_grant_install_perm),
                                                        icon = GlassIcons.Shield,
                                                        prominent = true,
                                                        tint = look.warning,
                                                        onClick = onRetryInstallUpdate
                                                    )
                                                }
                                                updateInfo.downloadedApkPath != null -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_install_now),
                                                        icon = GlassIcons.Box,
                                                        prominent = true,
                                                        onClick = onRetryInstallUpdate
                                                    )
                                                }
                                                !updateInfo.apkDownloadUrl.isNullOrBlank() -> {
                                                    val sizeLabel = updateInfo.apkSizeBytes
                                                        ?.takeIf { it > 0L }
                                                        ?.let { fmtDigits(formatBytes(it)) }
                                                        ?: "APK"
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_download_install, sizeLabel),
                                                        icon = GlassIcons.Download,
                                                        prominent = true,
                                                        onClick = onDownloadUpdate,
                                                        modifier = Modifier.testTag("settings_download_update_button")
                                                    )
                                                }
                                                !updateInfo.releaseUrl.isNullOrBlank() -> {
                                                    GlassCapsuleButton(
                                                        text = stringResource(R.string.updates_open_github),
                                                        icon = GlassIcons.Link,
                                                        prominent = true,
                                                        onClick = {
                                                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(updateInfo.releaseUrl))
                                                            if (!DevicePlatform.safeStartActivity(context, intent)) {
                                                                onPostMessage(context.getString(R.string.msg_no_app_available))
                                                            }
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                        if (!updateInfo.apkAssetName.isNullOrBlank()) {
                                            val sizeLabel = updateInfo.apkSizeBytes
                                                ?.takeIf { it > 0L }
                                                ?.let { fmtDigits(formatBytes(it)) }
                                            Text(
                                                text = if (sizeLabel != null) {
                                                    fmtDigits(stringResource(R.string.update_asset_compact, updateInfo.apkAssetName, sizeLabel))
                                                } else {
                                                    updateInfo.apkAssetName
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = look.textMuted
                                            )
                                        }
                                    }
                                }
                                else -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = GlassIcons.CheckCircle,
                                            contentDescription = null,
                                            tint = look.success,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = stringResource(R.string.updates_up_to_date),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = look.success
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 6. ABOUT
        item(key = "section_about") {
            GlassAccordionSection(
                sectionId = "about",
                title = stringResource(R.string.settings_cat_about),
                icon = GlassIcons.Info,
                expanded = "about" in expandedSections,
                onToggle = { onToggleSection("about") },
                modifier = Modifier.widthIn(max = contentMaxWidth)
            ) {
                val buildVariantLabel = stringResource(
                    if (BuildConfig.IS_TV) R.string.about_variant_tv else R.string.about_variant_phone
                )
                val runningAbi = remember { Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown" }
                GlassRow(
                    title = stringResource(R.string.about_version),
                    subtitle = fmtDigits("v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) - $buildVariantLabel"),
                    icon = GlassIcons.Info,
                    modifier = Modifier.tvReadOnlyFocusable(RoundedCornerShape(14.dp))
                )
                val whatsNewIds = remember { WhatsNew.notesForVersion(BuildConfig.VERSION_NAME) }
                if (whatsNewIds.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = fmtDigits(stringResource(R.string.whats_new_title, BuildConfig.VERSION_NAME)),
                            style = MaterialTheme.typography.labelLarge,
                            color = look.accent,
                            modifier = Modifier.testTag("about_whats_new_title")
                        )
                        whatsNewIds.forEach { resId ->
                            Text(
                                text = "• ${stringResource(resId)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = look.textSecondary
                            )
                        }
                    }
                }
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.about_abi),
                    subtitle = runningAbi,
                    icon = GlassIcons.Server,
                    modifier = Modifier.tvReadOnlyFocusable(RoundedCornerShape(14.dp))
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.about_engines),
                    subtitle = stringResource(R.string.about_engines_list),
                    icon = GlassIcons.Code,
                    modifier = Modifier.tvReadOnlyFocusable(RoundedCornerShape(14.dp))
                )
                GlassDivider()
                GlassRow(
                    title = stringResource(R.string.about_github),
                    subtitle = stringResource(R.string.about_github_url),
                    icon = GlassIcons.Link,
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.REPO_HTML_URL))
                        if (!DevicePlatform.safeStartActivity(context, intent)) {
                            onPostMessage(context.getString(R.string.msg_no_app_available))
                        }
                    }
                )
                GlassDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val heartCd = stringResource(R.string.about_made_with_heart_cd)
                    var heartPressed by remember { mutableStateOf(false) }
                    val heartScale by animateFloatAsState(
                        targetValue = if (heartPressed) 1.24f else 1f,
                        animationSpec = tween(durationMillis = 160),
                        finishedListener = { if (heartPressed) heartPressed = false },
                        label = "about_heart_scale"
                    )
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(role = Role.Button) {
                                    heartPressed = true
                                    try {
                                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/alovemamad/Nova"))
                                        if (!DevicePlatform.safeStartActivity(context, intent)) {
                                            onPostMessage(context.getString(R.string.msg_no_app_available))
                                        }
                                    } catch (_: Throwable) {
                                        onPostMessage(context.getString(R.string.msg_no_app_available))
                                    }
                                }
                                .semantics { contentDescription = heartCd }
                                .padding(horizontal = 14.dp, vertical = 6.dp)
                                .testTag("about_made_with_heart")
                        ) {
                            Text(
                                text = "${stringResource(R.string.about_made_with_prefix)} ",
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    textDirection = TextDirection.Content
                                ),
                                color = look.textPrimary
                            )
                            androidx.compose.foundation.Canvas(
                                modifier = Modifier
                                    .size(34.dp)
                                    .graphicsLayer {
                                        scaleX = heartScale
                                        scaleY = heartScale
                                    }
                            ) {
                                val w = size.width
                                val h = size.height
                                fun makeHeartPath(ox: Float = 0f, oy: Float = 0f, scale: Float = 1f) =
                                    androidx.compose.ui.graphics.Path().apply {
                                        val cx = w * 0.5f + ox
                                        val cy = h * 0.5f + oy
                                        fun px(x: Float) = cx + (x - 0.5f) * w * scale
                                        fun py(y: Float) = cy + (y - 0.5f) * h * scale
                                        moveTo(px(0.50f), py(0.89f))
                                        cubicTo(px(0.06f), py(0.61f), px(0.01f), py(0.24f), px(0.26f), py(0.14f))
                                        cubicTo(px(0.39f), py(0.09f), px(0.47f), py(0.20f), px(0.50f), py(0.29f))
                                        cubicTo(px(0.53f), py(0.20f), px(0.61f), py(0.09f), px(0.74f), py(0.14f))
                                        cubicTo(px(0.99f), py(0.24f), px(0.94f), py(0.61f), px(0.50f), py(0.89f))
                                        close()
                                    }
                                // Soft outer glow & drop shadow
                                drawPath(
                                    path = makeHeartPath(oy = h * 0.05f, scale = 1.04f),
                                    color = Color(0x30000000)
                                )
                                drawPath(
                                    path = makeHeartPath(scale = 1.07f),
                                    color = Color(0x40FF2D3F)
                                )
                                val heartPath = makeHeartPath()
                                // Glossy radial body
                                drawPath(
                                    path = heartPath,
                                    brush = Brush.radialGradient(
                                        colors = listOf(
                                            Color(0xFFFF6B6B),
                                            Color(0xFFFF2D3F),
                                            Color(0xFFC4001A)
                                        ),
                                        center = Offset(w * 0.34f, h * 0.28f),
                                        radius = w * 0.78f
                                    )
                                )
                                // Inner bottom shading (30%)
                                drawPath(
                                    path = heartPath,
                                    brush = Brush.verticalGradient(
                                        0.0f to Color.Transparent,
                                        0.68f to Color.Transparent,
                                        1.0f to Color(0x554D0008)
                                    )
                                )
                                // Top-left glossy highlight oval + sparkle dot
                                drawOval(
                                    brush = Brush.radialGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.55f),
                                            Color.Transparent
                                        ),
                                        center = Offset(w * 0.31f, h * 0.28f),
                                        radius = w * 0.16f
                                    ),
                                    topLeft = Offset(w * 0.19f, h * 0.19f),
                                    size = Size(w * 0.24f, h * 0.16f)
                                )
                                drawCircle(
                                    color = Color.White.copy(alpha = 0.65f),
                                    radius = w * 0.042f,
                                    center = Offset(w * 0.27f, h * 0.25f)
                                )
                            }
                            Text(
                                text = " .",
                                style = MaterialTheme.typography.headlineSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    textDirection = TextDirection.Content
                                ),
                                color = look.textPrimary
                            )
                        }
                    }
                    val telegramUrl = stringResource(R.string.about_telegram_url)
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(role = Role.Button) {
                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(telegramUrl))
                                if (!DevicePlatform.safeStartActivity(context, intent)) {
                                    onPostMessage(context.getString(R.string.msg_no_app_available))
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("about_telegram_button"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.about_telegram_support),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = look.accent,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }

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
            Spacer(modifier = Modifier.height(16.dp))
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
            app.novavpn.service.AutoConnectCoordinator.getStatus(autoConnectContext)
        }
        val autoConnectStatus by app.novavpn.service.AutoConnectCoordinator.runtimeStatus.collectAsStateWithLifecycle()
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

    if (showWallpaperSheet) {
        WallpaperPickerSheet(
            settings = settings,
            wallpaperIds = wallpaperIds,
            canPickWallpaper = canPickWallpaper,
            isImportingWallpaper = isImportingWallpaper,
            onLaunchGalleryPicker = launchWallpaperPicker,
            onRequestDeletePhoto = { id -> pendingDeleteWallpaperId = id },
            onUpdateSettings = onUpdateSettings,
            onDismiss = { showWallpaperSheet = false }
        )
    }

    pendingDeleteWallpaperId?.let { targetId ->
        val confirmFocus = remember { FocusRequester() }
        GlassModalDialog(
            onDismissRequest = { pendingDeleteWallpaperId = null },
            title = stringResource(R.string.settings_wallpaper_delete_title),
            icon = GlassIcons.Trash,
            initialFocusRequester = confirmFocus
        ) {
            Text(
                text = stringResource(R.string.settings_wallpaper_delete_body),
                style = MaterialTheme.typography.bodyMedium,
                color = look.textSecondary
            )
            Spacer(modifier = Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                GlassCapsuleButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = { pendingDeleteWallpaperId = null }
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassCapsuleButton(
                    text = stringResource(R.string.settings_wallpaper_delete),
                    icon = GlassIcons.Trash,
                    tint = look.danger,
                    prominent = true,
                    focusRequester = confirmFocus,
                    onClick = {
                        WallpaperCatalog.deleteWallpaper(context, targetId)
                        wallpaperIds = WallpaperCatalog.listIds(context)
                        if (settings.glass.wallpaperImage == targetId) {
                            onUpdateSettings {
                                it.copy(glass = it.glass.copy(wallpaperImage = ""))
                            }
                        }
                        pendingDeleteWallpaperId = null
                    }
                )
            }
        }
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
            GlassBadge(
                text = badgeText,
                color = look.textMuted
            )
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

@Composable
private fun SettingsOptionPill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val look = LocalGlassLook.current
    val shape = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) look.accent.copy(alpha = 0.24f) else look.fill2)
            .border(
                width = 1.dp,
                color = if (selected) look.accent.copy(alpha = 0.65f) else look.separator,
                shape = shape
            )
            .tvFocusable(shape = shape, scaleOnFocus = 1.05f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = if (selected) look.textPrimary else look.textSecondary,
            maxLines = 1
        )
    }
}

internal fun accordionChevronRotation(expanded: Boolean, isRtl: Boolean): Float =
    if (!expanded) 0f else if (isRtl) -90f else 90f

@Composable
private fun GlassAccordionSection(
    sectionId: String,
    title: String,
    icon: ImageVector,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    headerFocusRequester: FocusRequester? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val look = LocalGlassLook.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val stateLabel = stringResource(
        if (expanded) R.string.settings_section_expanded else R.string.settings_section_collapsed
    )
    val chevronRot by animateFloatAsState(
        targetValue = accordionChevronRotation(expanded = expanded, isRtl = isRtl),
        animationSpec = tween(durationMillis = 220),
        label = "accordion_chevron_$sectionId"
    )
    val headerShape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 18.dp, bottomEnd = 18.dp)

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
                        focusRequester = headerFocusRequester,
                        onClick = onToggle
                    )
                    .semantics {
                        stateDescription = stateLabel
                        contentDescription = "$title, $stateLabel"
                    }
                    .testTag("settings_accordion_$sectionId")
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (expanded) look.accent else look.textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = look.textPrimary
                    )
                }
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
                enter = expandVertically(tween(240)) + fadeIn(tween(200)),
                exit = shrinkVertically(tween(200)) + fadeOut(tween(150))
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
