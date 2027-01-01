package app.novavpn.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import app.novavpn.core.BatteryExemptResolution
import app.novavpn.core.BatteryOptimizationPlanner
import app.novavpn.core.DevicePlatform
import app.novavpn.data.log.LogRepository
import app.novavpn.core.FirstRunPermissionsPlanner
import app.novavpn.core.FirstRunStep
import app.novavpn.core.firefox.Fx
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.design.NovaPalette
import app.novavpn.ui.glass.GlassCapsuleButton
import app.novavpn.ui.glass.GlassDivider
import app.novavpn.ui.glass.GlassIcons
import app.novavpn.ui.glass.GlassModalDialog
import app.novavpn.ui.glass.GlassSheet
import app.novavpn.ui.glass.GlassNavigationRail
import app.novavpn.ui.glass.GlassTabBar
import app.novavpn.ui.glass.GlassToastBanner
import app.novavpn.ui.glass.GlassPerfGate
import app.novavpn.ui.glass.LocalGlassChrome
import app.novavpn.ui.glass.LocalGlassLook
import app.novavpn.ui.glass.LocalGlassTiltState
import app.novavpn.ui.glass.LocalIsTv
import app.novavpn.ui.glass.LocalLastTvFocusRequester
import app.novavpn.ui.glass.LocalNovaMotionSpeed
import app.novavpn.ui.glass.MaterialMotionRoute
import app.novavpn.ui.glass.NovaDestination
import app.novavpn.ui.glass.NovaGlassMaterial
import app.novavpn.ui.glass.NovaMotion
import app.novavpn.ui.glass.ThemeRevealHost
import app.novavpn.ui.glass.layerBackdrop
import app.novavpn.ui.glass.rememberGlassChromeBackdrops
import app.novavpn.ui.glass.rememberGlassTilt
import app.novavpn.ui.glass.rememberMaterialMotionConfig
import app.novavpn.ui.glass.tvReadOnlyFocusable
import app.novavpn.ui.about.WhatsNew
import app.novavpn.ui.extensions.ExtensionsScreen
import app.novavpn.ui.firefox.FirefoxAccountScreen
import app.novavpn.ui.firefox.FirefoxScreen
import app.novavpn.ui.home.HomeScreen
import app.novavpn.ui.onboarding.OnboardingPermissionRow
import app.novavpn.ui.profiles.ProfilesScreen
import app.novavpn.ui.settings.LogsViewerDialog
import app.novavpn.ui.settings.SettingsScreen
import app.novavpn.ui.stats.StatsScreen
import app.novavpn.ui.theme.NovaVpnTheme
import app.novavpn.ui.theme.fmtDigits
import app.novavpn.ui.theme.formatBytes
import com.example.BuildConfig
import com.example.R

private fun destinationIndex(route: String?): Int = when {
    route == null -> 0
    route.contains("Profiles") -> 1
    route.contains("FirefoxAccount") -> 3
    route.contains("Firefox") -> 2
    route.contains("Stats") -> 4
    route.contains("Diagnostics") -> 7
    route.contains("Settings") -> 5
    route.contains("Extensions") -> 6
    else -> 0
}

@Composable
fun NovaVpnStartupGate(
    loadedSettings: AppSettings?,
    content: @Composable (AppSettings) -> Unit
) {
    when (resolveStartupDestination(loadedSettings)) {
        StartupDestination.LOADING -> {
            val gateBg = if (isSystemInDarkTheme()) NovaPalette.Dark.background else NovaPalette.Light.background
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(gateBg)
                    .testTag("startup_loading_gate")
            )
        }
        StartupDestination.ONBOARDING,
        StartupDestination.MAIN -> {
            val resolved = loadedSettings ?: return
            content(resolved)
        }
    }
}

@Composable
fun NovaVpnRoot(viewModel: NovaVpnViewModel = viewModel()) {
    val loadedSettings by viewModel.loadedSettings.collectAsStateWithLifecycle()

    NovaVpnStartupGate(loadedSettings = loadedSettings) { settings ->
        val profiles by viewModel.profiles.collectAsStateWithLifecycle()
        val activeProfile by viewModel.activeProfile.collectAsStateWithLifecycle()
        val status by viewModel.runtimeStatus.collectAsStateWithLifecycle()
        val firefoxSettings by viewModel.firefoxSettings.collectAsStateWithLifecycle()
        val speedHistory by viewModel.speedHistory.collectAsStateWithLifecycle()
        val testingTelemetry by viewModel.testingTelemetry.collectAsStateWithLifecycle()
        val telemetryUpdatedAtMs by viewModel.telemetryUpdatedAtMs.collectAsStateWithLifecycle()
        val dailyUsage by viewModel.dailyUsage.collectAsStateWithLifecycle()
        val sessions by viewModel.sessionHistory.collectAsStateWithLifecycle()
        val diagReport by viewModel.diagnosticReport.collectAsStateWithLifecycle()
        val networkProfile by viewModel.networkProfile.collectAsStateWithLifecycle()
        val networkProfileRunning by viewModel.networkProfileRunning.collectAsStateWithLifecycle()
        val unifiedDiagState by viewModel.unifiedDiagState.collectAsStateWithLifecycle()
        val profileBuilderState by viewModel.profileBuilderState.collectAsStateWithLifecycle()
        val profileBatchTestState by viewModel.profileBatchTestState.collectAsStateWithLifecycle()
        val dnsScanState by viewModel.dnsScanState.collectAsStateWithLifecycle()
        val mtuFinderState by viewModel.mtuFinderState.collectAsStateWithLifecycle()
        val networkFindings by viewModel.networkFindings.collectAsStateWithLifecycle()
        val updateInfo by viewModel.updateInfo.collectAsStateWithLifecycle()
        val installedApps by viewModel.installedApps.collectAsStateWithLifecycle()
        val lanAddresses by viewModel.lanAddresses.collectAsStateWithLifecycle()
        val batteryIgnored by viewModel.batteryOptimizationIgnored.collectAsStateWithLifecycle()
        val notifHintDismissedThisStart by viewModel.notificationHintDismissedThisStart.collectAsStateWithLifecycle()
        val geoResources by viewModel.geoResources.collectAsStateWithLifecycle()
        val isUpdatingGeoResources by viewModel.isUpdatingGeoResources.collectAsStateWithLifecycle()
        val geoBatchProgress by viewModel.geoBatchProgress.collectAsStateWithLifecycle()
        val updatingGeoIds by viewModel.updatingGeoIds.collectAsStateWithLifecycle()
        val geoDiagnostics by viewModel.geoDiagnostics.collectAsStateWithLifecycle()
        val unresolvedGeoTags by viewModel.unresolvedGeoTags.collectAsStateWithLifecycle()
        val geoActionError by viewModel.geoActionError.collectAsStateWithLifecycle()
        val installingExtensionIds by viewModel.installingExtensionIds.collectAsStateWithLifecycle()
        val isInstallingRecommendedPack by viewModel.isInstallingRecommendedPack.collectAsStateWithLifecycle()
        val isInstallingCustomExtension by viewModel.isInstallingCustomExtension.collectAsStateWithLifecycle()
        val discoveredExtensions by viewModel.discoveredExtensions.collectAsStateWithLifecycle()
        val isRefreshingExtensionsCatalog by viewModel.isRefreshingExtensionsCatalog.collectAsStateWithLifecycle()
        val compiledGeoPreview by viewModel.compiledGeoPreview.collectAsStateWithLifecycle()
        val domainTestResult by viewModel.domainTestResult.collectAsStateWithLifecycle()
        val domainTestRunning by viewModel.domainTestRunning.collectAsStateWithLifecycle()
        val uiMessage by viewModel.uiMessage.collectAsStateWithLifecycle()
        val previewClarity by viewModel.previewClarity.collectAsStateWithLifecycle()
        val pendingDeepLinkProfile by viewModel.pendingDeepLinkProfile.collectAsStateWithLifecycle()
        val undoDiagnosticProfile by viewModel.undoDiagnosticProfile.collectAsStateWithLifecycle()

        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        var notifGranted by remember { mutableStateOf(areNotificationsAllowed(context)) }
        var vpnGranted by remember { mutableStateOf(viewModel.prepareVpnIntent() == null) }
        var stopJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        val scope = rememberCoroutineScope()
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME, Lifecycle.Event.ON_START -> {
                        notifGranted = areNotificationsAllowed(context)
                        vpnGranted = viewModel.prepareVpnIntent() == null
                        viewModel.refreshBatteryOptimizationCheckIfPresent()
                        viewModel.refreshNotificationsCheckIfPresent()
                        stopJob?.cancel()
                        stopJob = null
                    }
                    Lifecycle.Event.ON_STOP -> {
                        stopJob?.cancel()
                        stopJob = scope.launch {
                            delay(600_000L)
                            if (!Fx.signInActive) {
                                viewModel.releaseFirefoxManagementIfIdle()
                            }
                        }
                    }
                    else -> Unit
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                stopJob?.cancel()
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        val snackbarHostState = remember { SnackbarHostState() }
        LaunchedEffect(uiMessage) {
            val msg = uiMessage
            if (!msg.isNullOrBlank()) {
                snackbarHostState.showSnackbar(msg)
                viewModel.consumeMessage()
            }
        }

        var previousVpnState by remember { mutableStateOf(status.state) }
        LaunchedEffect(status.state) {
            val prev = previousVpnState
            val curr = status.state
            if (prev != curr) {
                previousVpnState = curr
                val wasActive = prev == VpnState.CONNECTED ||
                    prev == VpnState.DEGRADED ||
                    prev == VpnState.CONNECTING ||
                    prev == VpnState.VALIDATING ||
                    prev == VpnState.RECONNECTING ||
                    prev == VpnState.RECOVERING ||
                    prev == VpnState.PAUSED
                if (wasActive && curr == VpnState.DISCONNECTED) {
                    Toast.makeText(
                        context.applicationContext,
                        context.getString(R.string.msg_disconnect_exit_taunt),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }

        var pendingStartAfterPermission by remember { mutableStateOf(false) }
        var pendingRegionConnect by remember { mutableStateOf<String?>(null) }
        var pendingExitModeConnect by remember { mutableStateOf<Pair<app.novavpn.domain.model.HomeExitMode, String>?>(null) }
        var pendingFirefoxConnect by remember { mutableStateOf(false) }
        var pendingFirefoxReconnectSettings by remember { mutableStateOf<FirefoxSettings?>(null) }
        var showLogsDialog by remember { mutableStateOf(false) }

        val vpnPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { res ->
            vpnGranted = res.resultCode == Activity.RESULT_OK || viewModel.prepareVpnIntent() == null
            val region = pendingRegionConnect
            val exitModeReq = pendingExitModeConnect
            val shouldStart = pendingStartAfterPermission
            val shouldFx = pendingFirefoxConnect
            val fxReconnect = pendingFirefoxReconnectSettings
            pendingRegionConnect = null
            pendingExitModeConnect = null
            pendingStartAfterPermission = false
            pendingFirefoxConnect = false
            pendingFirefoxReconnectSettings = null
            if (res.resultCode == Activity.RESULT_OK) {
                when {
                    fxReconnect != null -> viewModel.applyAndReconnectFirefox(fxReconnect)
                    shouldFx -> viewModel.toggleFirefoxConnect()
                    exitModeReq != null -> viewModel.selectExitModeAndConnect(exitModeReq.first, exitModeReq.second)
                    region != null -> viewModel.selectCountryAndConnect(region)
                    shouldStart -> viewModel.toggleConnect()
                }
            }
        }

        val standaloneVpnPrepareLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { res ->
            vpnGranted = res.resultCode == Activity.RESULT_OK || viewModel.prepareVpnIntent() == null
        }

        val handlePrepareVpnOnly: () -> Unit = remember(viewModel, standaloneVpnPrepareLauncher, context) {
            {
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    runCatching { standaloneVpnPrepareLauncher.launch(prep) }.onFailure {
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    vpnGranted = true
                }
            }
        }

        LaunchedEffect(Unit) {
            Fx.refresh(context)
            viewModel.maybeAutoCheckUpdates3Days(BuildConfig.VERSION_NAME)
        }

        val handleConnectOrFix: () -> Unit = remember(viewModel, vpnPermissionLauncher, context) {
            {
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    pendingRegionConnect = null
                    pendingFirefoxConnect = false
                    pendingFirefoxReconnectSettings = null
                    pendingStartAfterPermission = true
                    runCatching { vpnPermissionLauncher.launch(prep) }.onFailure {
                        pendingStartAfterPermission = false
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    viewModel.toggleConnect()
                }
            }
        }

        val handleFirefoxToggleConnect: () -> Unit = remember(viewModel, vpnPermissionLauncher, context) {
            {
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    pendingRegionConnect = null
                    pendingStartAfterPermission = false
                    pendingFirefoxReconnectSettings = null
                    pendingFirefoxConnect = true
                    runCatching { vpnPermissionLauncher.launch(prep) }.onFailure {
                        pendingFirefoxConnect = false
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    viewModel.toggleFirefoxConnect()
                }
            }
        }

        val handleFirefoxApplyReconnect: (FirefoxSettings) -> Unit = remember(viewModel, vpnPermissionLauncher, context) {
            { fx ->
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    pendingRegionConnect = null
                    pendingStartAfterPermission = false
                    pendingFirefoxConnect = false
                    pendingFirefoxReconnectSettings = fx
                    runCatching { vpnPermissionLauncher.launch(prep) }.onFailure {
                        pendingFirefoxReconnectSettings = null
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    viewModel.applyAndReconnectFirefox(fx)
                }
            }
        }

        val handleSelectCountryAndConnect: (String) -> Unit = remember(viewModel, vpnPermissionLauncher, context) {
            { regionCode ->
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    pendingRegionConnect = regionCode
                    pendingExitModeConnect = null
                    pendingStartAfterPermission = true
                    pendingFirefoxConnect = false
                    pendingFirefoxReconnectSettings = null
                    runCatching { vpnPermissionLauncher.launch(prep) }.onFailure {
                        pendingRegionConnect = null
                        pendingStartAfterPermission = false
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    viewModel.selectCountryAndConnect(regionCode)
                }
            }
        }

        val handleSelectExitModeAndConnect: (app.novavpn.domain.model.HomeExitMode, String) -> Unit = remember(viewModel, vpnPermissionLauncher, context) {
            { mode, countryCode ->
                val prep = viewModel.prepareVpnIntent()
                if (prep != null) {
                    pendingExitModeConnect = mode to countryCode
                    pendingRegionConnect = null
                    pendingStartAfterPermission = true
                    pendingFirefoxConnect = false
                    pendingFirefoxReconnectSettings = null
                    runCatching { vpnPermissionLauncher.launch(prep) }.onFailure {
                        pendingExitModeConnect = null
                        pendingStartAfterPermission = false
                        viewModel.postMessage(context.getString(R.string.msg_vpn_consent_unavailable))
                    }
                } else {
                    viewModel.selectExitModeAndConnect(mode, countryCode)
                }
            }
        }

        var awaitingBatteryDirectResult by remember { mutableStateOf(false) }
        val batteryLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { _ ->
            viewModel.refreshBatteryOptimizationCheckIfPresent()
            val exemptNow = BatteryOptimizationPlanner.isIgnoringBatteryOptimizations(context)
            if (awaitingBatteryDirectResult) {
                awaitingBatteryDirectResult = false
                val isXiaomi = BatteryOptimizationPlanner.isXiaomiOrHyperOs()
                val msgRes = when {
                    exemptNow -> R.string.msg_battery_granted
                    isXiaomi -> R.string.msg_battery_xiaomi_unconfirmed
                    else -> R.string.msg_battery_not_granted
                }
                viewModel.postMessage(context.getString(msgRes))
            }
        }

        val notificationPermissionLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            notifGranted = granted || areNotificationsAllowed(context)
            viewModel.recordNotificationPermissionResult(notifGranted)
        }

        val handleRequestNotifications: () -> Unit = remember(notificationPermissionLauncher, viewModel) {
            {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    if (settings.notificationDenialCount >= 2 && !areNotificationsAllowed(context)) {
                        viewModel.openAppNotificationSettings()
                    } else {
                        runCatching {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }.onFailure {
                            viewModel.openAppNotificationSettings()
                        }
                    }
                }
            }
        }

        val handleRequestBatteryExemption: () -> Unit = remember(viewModel, batteryLauncher, context) {
            {
                val pkg = context.packageName
                val isTvDevice = DevicePlatform.isTv(context)
                val alreadyExempt = BatteryOptimizationPlanner.isIgnoringBatteryOptimizations(context)
                val directIntent = BatteryOptimizationPlanner.directRequestIntent(pkg)
                val ignoreListIntent = BatteryOptimizationPlanner.ignoreListIntent()
                val detailsIntent = BatteryOptimizationPlanner.appDetailsIntent(pkg)
                val resolution = BatteryOptimizationPlanner.resolveAction(
                    isTv = isTvDevice,
                    isAlreadyExempt = alreadyExempt,
                    canResolveDirect = BatteryOptimizationPlanner.canResolve(context, directIntent),
                    canResolveIgnoreList = BatteryOptimizationPlanner.canResolve(context, ignoreListIntent),
                    canResolveAppDetails = BatteryOptimizationPlanner.canResolve(context, detailsIntent)
                )
                when (resolution) {
                    BatteryExemptResolution.ALREADY_EXEMPT -> {
                        viewModel.refreshBatteryOptimizationCheckIfPresent()
                        viewModel.postMessage(context.getString(R.string.msg_battery_already_exempt))
                    }
                    BatteryExemptResolution.LAUNCH_DIRECT_REQUEST -> {
                        awaitingBatteryDirectResult = true
                        runCatching { batteryLauncher.launch(directIntent) }.onFailure {
                            awaitingBatteryDirectResult = false
                            viewModel.openBatteryOptimizationSettings()
                        }
                    }
                    BatteryExemptResolution.FALLBACK_IGNORE_LIST -> {
                        runCatching { batteryLauncher.launch(ignoreListIntent) }.onFailure {
                            viewModel.openBatteryOptimizationSettings()
                        }
                    }
                    BatteryExemptResolution.FALLBACK_APP_DETAILS -> {
                        runCatching { batteryLauncher.launch(detailsIntent) }.onFailure {
                            viewModel.openBatteryOptimizationSettings()
                        }
                    }
                    BatteryExemptResolution.UNAVAILABLE -> {
                        viewModel.postMessage(context.getString(R.string.msg_battery_settings_unavailable))
                    }
                }
            }
        }

        val liveSettings = remember(settings, previewClarity) {
            val preview = previewClarity
            if (preview != null) {
                settings.copy(glass = settings.glass.copy(clarity = preview))
            } else {
                settings
            }
        }
        val motionSpeed = liveSettings.glass.animationSpeed.coerceIn(0.5f, 2.0f)

        NovaVpnTheme(settings = liveSettings) {
            val isTv = LocalIsTv.current
            val look = LocalGlassLook.current
            val chrome = rememberGlassChromeBackdrops()
            val tiltState = rememberGlassTilt(liveSettings.glass.motionHighlights && !look.reduced && !isTv)
            val lastTvFocus = remember { mutableStateOf<FocusRequester?>(null) }

            CompositionLocalProvider(
                LocalGlassChrome provides chrome,
                LocalGlassTiltState provides tiltState,
                LocalLastTvFocusRequester provides lastTvFocus,
                LocalNovaMotionSpeed provides motionSpeed
            ) {
                ThemeRevealHost(
                    themeKey = Triple(liveSettings.themeMode, liveSettings.dynamicColor, liveSettings.glass.tint),
                    enabled = !look.reduced && !isTv && liveSettings.glass.heroAnimations,
                    motionSpeed = motionSpeed
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .layerBackdrop(chrome.wall)
                        .background(NovaPalette.current.background)
                        .testTag("mornye_flat_background")
                )

                val navController = rememberNavController()
                        val backStack by navController.currentBackStackEntryAsState()
                        val currentDest: NovaDestination = when {
                            backStack?.destination?.hasRoute<NovaDestination.Profiles>() == true -> NovaDestination.Profiles
                            backStack?.destination?.hasRoute<NovaDestination.FirefoxAccount>() == true -> NovaDestination.FirefoxAccount
                            backStack?.destination?.hasRoute<NovaDestination.Firefox>() == true -> NovaDestination.Firefox
                            backStack?.destination?.hasRoute<NovaDestination.Stats>() == true -> NovaDestination.Stats
                            backStack?.destination?.hasRoute<NovaDestination.Diagnostics>() == true -> NovaDestination.Diagnostics
                            backStack?.destination?.hasRoute<NovaDestination.Extensions>() == true -> NovaDestination.Extensions
                            backStack?.destination?.hasRoute<NovaDestination.Settings>() == true -> NovaDestination.Settings
                            else -> NovaDestination.Home
                        }
                        val barDest: NovaDestination = when (currentDest) {
                            NovaDestination.Extensions -> NovaDestination.Settings
                            NovaDestination.Diagnostics -> NovaDestination.Settings
                            NovaDestination.FirefoxAccount -> NovaDestination.Firefox
                            else -> currentDest
                        }

                        var tabBarShrunk by remember { mutableStateOf(false) }
                        var openDiagnosticsTabNonce by remember { mutableIntStateOf(0) }
                        LaunchedEffect(currentDest, settings.glass.shrinkTabBar) {
                            tabBarShrunk = false
                        }
                        LaunchedEffect(currentDest, status.isFirefoxSession) {
                            if (
                                currentDest != NovaDestination.Firefox &&
                                currentDest != NovaDestination.FirefoxAccount &&
                                !status.isFirefoxSession
                            ) {
                                kotlinx.coroutines.delay(600_000L)
                                if (!Fx.signInActive) {
                                    viewModel.releaseFirefoxManagementIfIdle()
                                }
                            }
                        }

                        val navigateTo: (NovaDestination) -> Unit = remember(navController, currentDest) {
                            { target ->
                                val curName = currentDest?.let { it::class.simpleName } ?: "null"
                                val tgtName = target::class.simpleName ?: "unknown"
                                tabBarShrunk = false
                                if (
                                    (currentDest == NovaDestination.Firefox || currentDest == NovaDestination.FirefoxAccount) &&
                                    target != NovaDestination.Firefox &&
                                    target != NovaDestination.FirefoxAccount &&
                                    Fx.signInActive
                                ) {
                                    Fx.markSignIn(false)
                                }
                                when {
                                    target == NovaDestination.Home -> {
                                        if (currentDest == NovaDestination.Home) {
                                            LogRepository.i("Nav", "Nav request target=$tgtName currentDest=$curName result=ignored reason=already_on_home")
                                        } else {
                                            val popped = navController.popBackStack<NovaDestination.Home>(inclusive = false)
                                            if (!popped) {
                                                navController.navigate(NovaDestination.Home) {
                                                    popUpTo(0) { inclusive = true }
                                                    launchSingleTop = true
                                                }
                                            }
                                            LogRepository.i(
                                                "Nav",
                                                "Nav request target=$tgtName currentDest=$curName result=navigated reason=${if (popped) "pop_back_to_home" else "reset_to_home"}"
                                            )
                                        }
                                    }
                                    currentDest == NovaDestination.Extensions && target == NovaDestination.Settings -> {
                                        navController.popBackStack<NovaDestination.Settings>(inclusive = false)
                                        LogRepository.i("Nav", "Nav request target=$tgtName currentDest=$curName result=navigated reason=pop_subscreen")
                                    }
                                    currentDest == NovaDestination.FirefoxAccount && target == NovaDestination.Firefox -> {
                                        navController.popBackStack<NovaDestination.Firefox>(inclusive = false)
                                        LogRepository.i("Nav", "Nav request target=$tgtName currentDest=$curName result=navigated reason=pop_fx_account")
                                    }
                                    currentDest == target -> {
                                        LogRepository.i("Nav", "Nav request target=$tgtName currentDest=$curName result=ignored reason=already_on_target")
                                    }
                                    else -> {
                                        val leavingSubScreen = currentDest == NovaDestination.Extensions ||
                                            currentDest == NovaDestination.FirefoxAccount ||
                                            currentDest == NovaDestination.Diagnostics
                                        navController.navigate(target) {
                                            popUpTo<NovaDestination.Home> {
                                                saveState = !leavingSubScreen
                                            }
                                            launchSingleTop = true
                                            restoreState = !leavingSubScreen ||
                                                (target != NovaDestination.Settings && target != NovaDestination.Firefox)
                                        }
                                        LogRepository.i("Nav", "Nav request target=$tgtName currentDest=$curName result=navigated reason=tab_switch")
                                    }
                                }
                            }
                        }

                        BackHandler(enabled = currentDest == NovaDestination.Home) {
                            (context as? Activity)?.finish()
                        }

                        val openFirefoxRequestCount by viewModel.openFirefoxRequestCount.collectAsStateWithLifecycle()
                        LaunchedEffect(openFirefoxRequestCount) {
                            if (openFirefoxRequestCount > 0) {
                                viewModel.consumeOpenFirefoxRequest()
                                navigateTo(NovaDestination.Firefox)
                            }
                        }

                        val openBatteryGuideRequestCount by viewModel.openBatteryGuideRequestCount.collectAsStateWithLifecycle()
                        LaunchedEffect(openBatteryGuideRequestCount) {
                            if (openBatteryGuideRequestCount > 0) {
                                viewModel.consumeOpenBatteryGuideRequest()
                                navigateTo(NovaDestination.Settings)
                            }
                        }

                        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                            val useRail = isTv || maxWidth >= 600.dp

                            Scaffold(
                                containerColor = Color.Transparent,
                                snackbarHost = {
                                    SnackbarHost(
                                        hostState = snackbarHostState,
                                        modifier = Modifier.padding(bottom = if (useRail) 12.dp else 88.dp)
                                    ) { data ->
                                        GlassToastBanner(
                                            message = data.visuals.message,
                                            actionLabel = data.visuals.actionLabel,
                                            onAction = { data.performAction() },
                                            backdrop = chrome.combined
                                        )
                                    }
                                }
                            ) { _ ->
                                Row(modifier = Modifier.fillMaxSize()) {
                                    if (useRail) {
                                        GlassNavigationRail(
                                            current = barDest,
                                            onSelect = navigateTo
                                        )
                                    }

                                    Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                                        val perfSignals = remember(context, liveSettings.glass.performanceMode) {
                                            GlassPerfGate.snapshotDeviceSignals(context)
                                        }
                                        val isPowerSave = remember(context, currentDest) {
                                            runCatching {
                                                context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
                                            }.getOrDefault(false)
                                        }
                                        val highRefreshWindowActive = liveSettings.glass.performanceMode &&
                                            !isPowerSave &&
                                            !perfSignals.reduceAnimations
                                        val motionConfig = rememberMaterialMotionConfig(
                                            heroAnimations = liveSettings.glass.heroAnimations,
                                            motionSpeed = motionSpeed,
                                            reduceMotion = look.reduced || perfSignals.reduceAnimations,
                                            tier = NovaGlassMaterial.currentTier(alwaysBlur = liveSettings.glass.alwaysBlur)
                                        )
                                        val currentMotionConfig by rememberUpdatedState(motionConfig)

                                        // Request highest display refresh rate only briefly during active destination transitions when performanceMode is enabled
                                        LaunchedEffect(currentDest, highRefreshWindowActive) {
                                            val activity = context as? Activity ?: return@LaunchedEffect
                                            val win = activity.window ?: return@LaunchedEffect
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                                val display = activity.display
                                                if (highRefreshWindowActive && display != null) {
                                                    val bestRate = display.supportedModes.maxOfOrNull { it.refreshRate } ?: 0f
                                                    if (bestRate > 0f) {
                                                        val lp = win.attributes
                                                        lp.preferredRefreshRate = bestRate
                                                        win.attributes = lp
                                                    }
                                                    delay(420L)
                                                }
                                                val lp = win.attributes
                                                if (lp.preferredRefreshRate != 0f) {
                                                    lp.preferredRefreshRate = 0f
                                                    win.attributes = lp
                                                }
                                            }
                                        }

                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .layerBackdrop(chrome.content)
                                        ) {
                                            NavHost(
                                                navController = navController,
                                                startDestination = NovaDestination.Home,
                                                enterTransition = {
                                                    val fromIdx = destinationIndex(initialState.destination.route)
                                                    val toIdx = destinationIndex(targetState.destination.route)
                                                    MaterialMotionRoute.enterTransition(
                                                        scope = this,
                                                        config = currentMotionConfig,
                                                        forward = toIdx >= fromIdx
                                                    )
                                                },
                                                exitTransition = {
                                                    val fromIdx = destinationIndex(initialState.destination.route)
                                                    val toIdx = destinationIndex(targetState.destination.route)
                                                    MaterialMotionRoute.exitTransition(
                                                        scope = this,
                                                        config = currentMotionConfig,
                                                        forward = toIdx >= fromIdx
                                                    )
                                                },
                                                popEnterTransition = {
                                                    MaterialMotionRoute.popEnterTransition(
                                                        scope = this,
                                                        config = currentMotionConfig
                                                    )
                                                },
                                                popExitTransition = {
                                                    MaterialMotionRoute.popExitTransition(
                                                        scope = this,
                                                        config = currentMotionConfig
                                                    )
                                                }
                                            ) {
                                                composable<NovaDestination.Home> {
                                                    val showNotifDeniedHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                                        !notifGranted &&
                                                        !notifHintDismissedThisStart &&
                                                        settings.firstRunPermissionsSheetDone
                                                    HomeScreen(
                                                        status = status,
                                                        speedHistory = speedHistory,
                                                        settings = settings,
                                                        activeProfile = activeProfile,
                                                        lanAddresses = lanAddresses,
                                                        testingTelemetry = testingTelemetry,
                                                        telemetryUpdatedAtMs = telemetryUpdatedAtMs,
                                                        showNotificationDeniedHint = showNotifDeniedHint,
                                                        onRequestNotifications = handleRequestNotifications,
                                                        onOpenNotificationSettings = { viewModel.openAppNotificationSettings() },
                                                        onDismissNotificationHint = { viewModel.dismissNotificationHintForSession() },
                                                        onToggleConnect = handleConnectOrFix,
                                                        onFreshScanReconnect = { viewModel.connectWithFreshScan() },
                                                        onRefreshTelemetry = { viewModel.refreshTelemetry() },
                                                        onRefreshLanAddresses = { viewModel.refreshLanAddresses() },
                                                        onOpenLogs = { showLogsDialog = true },
                                                        onSwitchVpnMode = { mode ->
                                                            viewModel.updateSettings { it.copy(vpnMode = mode) }
                                                        },
                                                        onPauseResume = { viewModel.pauseOrResume() },
                                                        onDisconnectCompletely = { viewModel.disconnectCompletely() },
                                                        onSelectProfileClick = { navigateTo(NovaDestination.Profiles) },
                                                        onSelectCountryAndConnect = handleSelectCountryAndConnect,
                                                        onSelectExitModeAndConnect = handleSelectExitModeAndConnect,
                                                        networkProfile = networkProfile,
                                                        h3BlockedOnNetwork = remember(settings.learnedMasqueCombos, networkProfile?.operatorKey) {
                                                            val op = networkProfile?.operatorKey.orEmpty()
                                                            op.isNotBlank() && app.novavpn.core.tun.LearnedComboPolicy.isH3Blocked(
                                                                settings.learnedMasqueCombos,
                                                                op,
                                                                System.currentTimeMillis()
                                                            )
                                                        },
                                                        onSelectOperatorOverride = { op -> viewModel.setManualOperatorOverride(op) },
                                                        onSuggestedFixClick = { action ->
                                                            when (action) {
                                                                SuggestedFixAction.GRANT_VPN_PERMISSION -> handleConnectOrFix()
                                                                SuggestedFixAction.GRANT_NOTIFICATION_PERMISSION -> handleRequestNotifications()
                                                                SuggestedFixAction.OPEN_BATTERY_SETTINGS -> handleRequestBatteryExemption()
                                                                SuggestedFixAction.OPEN_VPN_SETTINGS -> viewModel.openVpnSystemSettings()
                                                                SuggestedFixAction.RUN_DIAGNOSTICS -> {
                                                                    viewModel.runUnifiedDiagnostics()
                                                                    navController.navigate(NovaDestination.Diagnostics)
                                                                }
                                                                SuggestedFixAction.APPLY_SAFE_FIX -> viewModel.applySafeConnectionFix()
                                                                SuggestedFixAction.SWITCH_TO_HEV_TUN -> viewModel.switchToHevTunFallback()
                                                                SuggestedFixAction.RESET_PORTS -> viewModel.resetLocalPorts()
                                                                SuggestedFixAction.FRESH_SCAN -> viewModel.connectWithFreshScan()
                                                                SuggestedFixAction.TRY_SMART_AUTO -> viewModel.trySmartAutoConnection()
                                                                else -> Unit
                                                            }
                                                        },
                                                        onDismissError = { viewModel.clearVpnError() },
                                                        onRetryUnstableRoute = { viewModel.retryPreferredRouteAfterUnstable() },
                                                        onPostMessage = { msg -> viewModel.postMessage(msg) },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it }
                                                    )
                                                }
                                                composable<NovaDestination.Profiles> {
                                                    ProfilesScreen(
                                                        profiles = profiles,
                                                        activeProfileId = settings.activeProfileId,
                                                        runtimeStatus = status,
                                                        onSelectProfile = { id -> viewModel.selectProfile(id) },
                                                        onSaveProfile = { prof, setActive -> viewModel.saveProfile(prof, setActive) },
                                                        onDuplicateProfile = { id -> viewModel.duplicateProfile(id) },
                                                        onDeleteProfile = { id -> viewModel.deleteProfile(id) },
                                                        onImportText = { raw -> viewModel.importProfileFromText(raw) },
                                                        onImportFile = { uri -> viewModel.importProfileFromUri(uri) },
                                                        onImportQrImage = { uri -> viewModel.importProfileFromQrImage(uri) },
                                                        onGenerateQr = { prof -> viewModel.exportProfileQrBitmap(prof) },
                                                        onNotify = { msg -> viewModel.postMessage(msg) },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it },
                                                        advancedMode = settings.advancedMode,
                                                        networkProfile = networkProfile,
                                                        operatorLabel = status.activeOperatorName,
                                                        profileBuilderState = profileBuilderState,
                                                        onBuildBestProfile = { viewModel.startProfileBuilder() },
                                                        onCancelBuildBestProfile = { viewModel.cancelProfileBuilder() },
                                                        batchTestState = profileBatchTestState,
                                                        isVpnConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED || status.state == VpnState.CONNECTING,
                                                        onTestAllProfiles = { disconnectIfConnected -> viewModel.testAllProfiles(disconnectIfConnected) },
                                                        onCancelTestAllProfiles = { viewModel.cancelProfileBatchTest() },
                                                        onConnectBestProfile = { viewModel.connectBestProfile() }
                                                    )
                                                }
                                                composable<NovaDestination.Firefox> {
                                                    FirefoxScreen(
                                                        status = status,
                                                        fxSettings = firefoxSettings,
                                                        connectControl = settings.glass.connectControl,
                                                        onUpdateFxSettings = { t -> viewModel.updateFirefoxSettings(t) },
                                                        onToggleConnect = handleFirefoxToggleConnect,
                                                        onApplyAndReconnect = handleFirefoxApplyReconnect,
                                                        onDismissError = { viewModel.clearVpnError() },
                                                        onOpenAccount = { navController.navigate(NovaDestination.FirefoxAccount) },
                                                        onBack = { navigateTo(NovaDestination.Home) },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it }
                                                    )
                                                }
                                                composable<NovaDestination.FirefoxAccount> {
                                                    FirefoxAccountScreen(
                                                        status = status,
                                                        fxSettings = firefoxSettings,
                                                        onUpdateFxSettings = { t -> viewModel.updateFirefoxSettings(t) },
                                                        onApplyAndReconnect = handleFirefoxApplyReconnect,
                                                        onBack = { navController.popBackStack() },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it }
                                                    )
                                                }
                                                composable<NovaDestination.Stats> {
                                                    val aetherCsvStats = remember(compiledGeoPreview.directRules, settings.excludedGeoRules) {
                                                        AetherCoreAdapter.measureRoutingRulesCsv(
                                                            rawRules = "",
                                                            extraCompiledRules = compiledGeoPreview.directRules,
                                                            excludedRules = settings.excludedGeoRules
                                                        )
                                                    }
                                                    StatsScreen(
                                                        dailyUsage = dailyUsage,
                                                        sessions = sessions,
                                                        diagnosticReport = diagReport,
                                                        networkProfile = networkProfile,
                                                        networkProfileRunning = networkProfileRunning,
                                                        networkFindings = networkFindings,
                                                        hasExitCountrySelected = viewModel.hasSelectedExitCountry(),
                                                        openDiagnosticsTabNonce = openDiagnosticsTabNonce,
                                                        domainTestResult = domainTestResult,
                                                        domainTestRunning = domainTestRunning,
                                                        activeTunEngine = status.activeTunEngine,
                                                        tunEnginePreference = settings.tunEnginePreference,
                                                        liveAutoHealDecisions = status.autoHealDecisions,
                                                        compiledRuleCount = compiledGeoPreview.directRules.size,
                                                        aetherAppliedRuleCount = aetherCsvStats.applied,
                                                        aetherRuleLimitExceeded = aetherCsvStats.clipped,
                                                        undoAvailable = undoDiagnosticProfile != null,
                                                        onRunDiagnostics = { viewModel.runDiagnostics() },
                                                        onRunAutoNetworkProfile = { viewModel.runAutoNetworkProfile() },
                                                        onOpenUnifiedDiagnostics = { navController.navigate(NovaDestination.Diagnostics) },
                                                        onBuildNetworkProfileReport = { p -> viewModel.buildNetworkProfileReportText(p) },
                                                        onRetryH3AfterProfile = { viewModel.retryH3AfterProfile() },
                                                        onApplyFinding = { finding -> viewModel.applyDiagnosticFinding(finding) },
                                                        onApplyAllFindings = { viewModel.applyAllDiagnosticFindings() },
                                                        onRerunFailedDiagnostics = { viewModel.rerunFailedDiagnostics() },
                                                        onCancelDiagnostics = { viewModel.cancelDiagnostics() },
                                                        onRunDomainTest = { q -> viewModel.runDomainTest(q) },
                                                        onExcludeGeoRule = { rule -> viewModel.excludeGeoRule(rule) },
                                                        onRunSpeedTest = { viewModel.runSpeedTest() },
                                                        onCancelSpeedTest = { viewModel.cancelSpeedTest() },
                                                        onApplySafeFix = { viewModel.applySafeConnectionFix() },
                                                        onApplyDiagnosticFix = { row ->
                                                            viewModel.applyDiagnosticFix(
                                                                row = row,
                                                                onRequestNotifications = handleRequestNotifications,
                                                                onRequestBatteryExempt = handleRequestBatteryExemption
                                                            )
                                                        },
                                                        onApplyAllFixes = {
                                                            viewModel.applyAllSafeDiagnosticFixes(
                                                                onRequestNotifications = handleRequestNotifications,
                                                                onRequestBatteryExempt = handleRequestBatteryExemption
                                                            )
                                                        },
                                                        onUndoDiagnosticFix = { viewModel.undoDiagnosticProfileChange() },
                                                        onBuildDiagnosticReport = { viewModel.buildDiagnosticsReportText() },
                                                        onPostMessage = { msg -> viewModel.postMessage(msg) },
                                                        onClearStats = { viewModel.clearUsageStats() },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it }
                                                    )
                                                }
                                                composable<NovaDestination.Settings> {
                                                    SettingsScreen(
                                                        settings = liveSettings,
                                                        installedApps = installedApps,
                                                        logsFlow = viewModel.logs,
                                                        updateInfo = updateInfo,
                                                        batteryOptimizationIgnored = batteryIgnored,
                                                        geoResources = geoResources,
                                                        isUpdatingGeoResources = isUpdatingGeoResources,
                                                        geoBatchProgress = geoBatchProgress,
                                                        updatingGeoIds = updatingGeoIds,
                                                        unresolvedGeoTags = unresolvedGeoTags,
                                                        geoDiagnostics = geoDiagnostics,
                                                        geoActionError = geoActionError,
                                                        compiledGeo = compiledGeoPreview,
                                                        onRefreshBatteryOptimizationState = { viewModel.refreshBatteryOptimizationState() },
                                                        onUpdateSettings = { t -> viewModel.updateSettings(t) },
                                                        onToggleSection = { sectionId -> viewModel.toggleSettingsSection(sectionId) },
                                                        onSetAllSectionsExpanded = { expandAll -> viewModel.setAllSettingsSectionsExpanded(expandAll) },
                                                        onLoadApps = { viewModel.loadInstalledApps() },
                                                        onExportBackup = { cb -> viewModel.exportBackupJson(cb) },
                                                        onImportBackup = { raw -> viewModel.importBackupJson(raw) },
                                                        onClearLogs = { viewModel.clearLogs() },
                                                        onCheckUpdates = { ver -> viewModel.checkForUpdates(ver) },
                                                        onDownloadUpdate = { viewModel.downloadAndInstallUpdate() },
                                                        onRetryInstallUpdate = { viewModel.retryInstallDownloadedApk() },
                                                        onOpenVpnSettings = { viewModel.openVpnSystemSettings() },
                                                        onRequestVpnPermission = handlePrepareVpnOnly,
                                                        onRequestNotifications = handleRequestNotifications,
                                                        onOpenNotificationSettings = { viewModel.openAppNotificationSettings() },
                                                        onOpenUsageAccessSettings = { viewModel.openUsageAccessSettings() },
                                                        onOpenBatterySettings = handleRequestBatteryExemption,
                                                        onVerifyBatteryOptimization = { viewModel.verifyBatteryOptimizationStatus() },
                                                        onConfirmXiaomiBattery = { viewModel.confirmXiaomiBatterySteps() },
                                                        onOpenXiaomiAutoStart = { viewModel.openXiaomiAutoStartSettings() },
                                                        onOpenOemBackgroundSettings = { viewModel.openOemBackgroundSettings() },
                                                        onDismissTvBuildHint = { viewModel.dismissTvBuildHint() },
                                                        onClearGeoError = { viewModel.clearGeoActionError() },
                                                        onAddGeoFromUri = { uri -> viewModel.addGeoResourceFromUri(uri) },
                                                        onAddGeoFromUrl = { url, name -> viewModel.addGeoResourceFromUrl(url, name) },
                                                        onImportGeoFromQr = { uri -> viewModel.importGeoResourceFromQrImage(uri) },
                                                        onUpdateAllGeoResources = { viewModel.refreshAllGeoResources() },
                                                        onRefreshSingleGeoResource = { id -> viewModel.refreshGeoResource(id) },
                                                        onDeleteGeoResource = { id -> viewModel.deleteGeoResource(id) },
                                                        onApplySuggestedIranGeoRules = { viewModel.applySuggestedIranGeoRules() },
                                                        onToggleGeoRuleExclusion = { rule -> viewModel.toggleGeoRuleExclusion(rule) },
                                                        onSetDisableAllGeoDirect = { enabled -> viewModel.setDisableAllGeoDirectRules(enabled) },
                                                        onSetUseFullIranDat = { enabled -> viewModel.setUseFullIranDatDirectList(enabled) },
                                                        onSetApplyOnChainedRoutes = { enabled -> viewModel.setApplyGeoDirectOnChainedRoutes(enabled) },
                                                        onSetDebugConnections = { enabled -> viewModel.setDebugConnections(enabled) },
                                                        onUpdateSniFallbackList = { list -> viewModel.updateSniFallbackList(list) },
                                                        runtimeStatus = status,
                                                        activeMtu = activeProfile?.mtu,
                                                        networkProfile = networkProfile,
                                                        onRunAutoNetworkProfile = { viewModel.runAutoNetworkProfile() },
                                                        onOpenUnifiedDiagnostics = { navController.navigate(NovaDestination.Diagnostics) },
                                                        onResetLearnedSettings = { viewModel.resetLearnedSettings() },
                                                        onTestAutoConnect = { draft -> viewModel.testAutoConnectRules(draft) },
                                                        userStoppedAtMs = viewModel.userStoppedAtMs(),
                                                        onOpenExtensions = { navController.navigate(NovaDestination.Extensions) },
                                                        onOpenFirefox = { navigateTo(NovaDestination.Firefox) },
                                                        onBuildDiagnosticReport = { viewModel.buildDiagnosticsReportText() },
                                                        onReconfigureFixedRelay = { viewModel.reconfigureFixedRelayIfActive() },
                                                        onTestLanReachability = { cb -> viewModel.testLanShareReachability(cb) },
                                                        onPostMessage = { msg -> viewModel.postMessage(msg) },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it },
                                                        onPreviewClarity = { c -> viewModel.setPreviewClarity(c) },
                                                        onCommitClarity = { c -> viewModel.commitClarity(c) },
                                                        onSetFullLiquidGlass = { enabled -> viewModel.setFullLiquidGlass(enabled) },
                                                        onSetGlassOutlines = { enabled -> viewModel.setGlassOutlines(enabled) },
                                                        onSelectAppIcon = { id -> viewModel.selectAppIcon(id) },
                                                        onSetMatchAppIconColor = { enabled -> viewModel.setMatchAppIconColor(enabled) },
                                                        onSetUseSystemFont = { enabled -> viewModel.setUseSystemFont(enabled) },
                                                        onSetHeroAnimations = { enabled -> viewModel.setHeroAnimations(enabled) },
                                                        onSetAnimationSpeed = { s -> viewModel.setAnimationSpeed(s) },
                                                        onSetPerformanceMode = { enabled -> viewModel.setPerformanceMode(enabled) },
                                                        onImportCustomFont = { uri -> viewModel.importCustomFont(uri) },
                                                        onRemoveCustomFont = { viewModel.removeCustomFont() },
                                                        onSetAlwaysBlur = { enabled -> viewModel.setAlwaysBlur(enabled) },
                                                        onSetInterfaceScale = { scale -> viewModel.setInterfaceScale(scale) },
                                                        onSetHideStatusBar = { enabled -> viewModel.setHideStatusBar(enabled) }
                                                    )
                                                }
                                                composable<NovaDestination.Diagnostics> {
                                                    app.novavpn.ui.diagnostics.UnifiedDiagnosticsScreen(
                                                        state = unifiedDiagState,
                                                        onStart = { viewModel.runUnifiedDiagnostics() },
                                                        onCancel = { viewModel.cancelUnifiedDiagnostics() },
                                                        onAutoFix = { viewModel.autoFixUnifiedDiagnostics() },
                                                        onApplyFinding = { finding -> viewModel.applyUnifiedFinding(finding) },
                                                        onRevert = { viewModel.revertUnifiedDiagnostics() },
                                                        onSaveForNetwork = { viewModel.saveUnifiedDiagnosticsForNetwork() },
                                                        onVerifyProfile = { viewModel.runVerifyNetworkProfile() },
                                                        onCancelVerifyProfile = { viewModel.cancelVerifyNetworkProfile() },
                                                        onSaveVerifiedProfile = { viewModel.saveVerifiedNetworkProfile() },
                                                        onDeleteVerifiedProfile = { viewModel.deleteVerifiedNetworkProfile() },
                                                        onCopyReportToast = { viewModel.postMessage(context.getString(R.string.udiag_report_copied)) },
                                                        onBack = { navController.popBackStack() },
                                                        dnsScanState = dnsScanState,
                                                        onRunDnsScan = { viewModel.runDnsScanner() },
                                                        onCancelDnsScan = { viewModel.cancelDnsScanner() },
                                                        onApplyBestDns = { ip -> viewModel.applyBestDnsResolver(ip) },
                                                        mtuFinderState = mtuFinderState,
                                                        onStartMtuFinder = { viewModel.runMtuFinder() },
                                                        onCancelMtuFinder = { viewModel.cancelMtuFinder() },
                                                        onApplyMtu = { mtu -> viewModel.applyFoundMtu(mtu) },
                                                        onResetMtu = { viewModel.resetNetworkMtu() }
                                                    )
                                                }
                                                composable<NovaDestination.Extensions> {
                                                    ExtensionsScreen(
                                                        settings = settings,
                                                        geoResources = geoResources,
                                                        installingIds = installingExtensionIds,
                                                        isInstallingRecommendedPack = isInstallingRecommendedPack,
                                                        isInstallingCustomUrl = isInstallingCustomExtension,
                                                        discoveredPlugins = discoveredExtensions,
                                                        isRefreshingCatalog = isRefreshingExtensionsCatalog,
                                                        onRefreshCatalog = { viewModel.refreshExtensionsCatalog() },
                                                        onInstallCustomUrl = { url -> viewModel.installCustomExtensionUrl(url) },
                                                        onInstallPlugin = { plugin -> viewModel.installExtensionPlugin(plugin) },
                                                        onInstallRecommendedPack = { pack -> viewModel.installRecommendedExtensions(pack) },
                                                        onDeleteResource = { id -> viewModel.deleteGeoResource(id) },
                                                        onRefreshResource = { id -> viewModel.refreshGeoResource(id) },
                                                        onBack = { navController.popBackStack() },
                                                        onTabBarShrinkChanged = { tabBarShrunk = it }
                                                    )
                                                }
                                            }
                                        }

                                        if (!useRail) {
                                            // V1: Smooth easeInOutCubic bottom fade scrim behind the floating tab bar
                                            val scrimBase = NovaPalette.current.background
                                            val fadeStops = remember(scrimBase) {
                                                arrayOf(
                                                    0.0f to scrimBase.copy(alpha = 0f),
                                                    0.28f to scrimBase.copy(alpha = NovaMotion.easeInOutCubic.transform(0.28f) * 0.86f),
                                                    0.56f to scrimBase.copy(alpha = NovaMotion.easeInOutCubic.transform(0.56f) * 0.90f),
                                                    0.82f to scrimBase.copy(alpha = 0.92f),
                                                    1.0f to scrimBase.copy(alpha = 0.96f)
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomCenter)
                                                    .fillMaxWidth()
                                                    .background(Brush.verticalGradient(colorStops = fadeStops))
                                                    .navigationBarsPadding()
                                                    .height(92.dp)
                                            )
                                            GlassTabBar(
                                                current = barDest,
                                                onSelect = navigateTo,
                                                shrunk = tabBarShrunk && settings.glass.shrinkTabBar,
                                                onExpandRequested = { tabBarShrunk = false },
                                                backdrop = chrome.combined,
                                                modifier = Modifier.align(Alignment.BottomCenter)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (showLogsDialog) {
                            val dialogLogs by viewModel.logs.collectAsStateWithLifecycle()
                            LogsViewerDialog(
                                logs = dialogLogs,
                                onClear = { viewModel.clearLogs() },
                                onPostMessage = { msg -> viewModel.postMessage(msg) },
                                onDismiss = { showLogsDialog = false }
                            )
                        }



                        pendingDeepLinkProfile?.let { incoming ->
                            val confirmFocus = remember { FocusRequester() }
                            GlassModalDialog(
                                onDismissRequest = { viewModel.dismissDeepLinkImport() },
                                title = stringResource(R.string.deeplink_import_title),
                                icon = GlassIcons.Download,
                                initialFocusRequester = confirmFocus
                            ) {
                                Text(
                                    text = stringResource(
                                        R.string.deeplink_import_body,
                                        incoming.name,
                                        incoming.routeChain.name,
                                        incoming.aetherProtocol.name
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = look.textSecondary
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.common_cancel),
                                        onClick = { viewModel.dismissDeepLinkImport() }
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    GlassCapsuleButton(
                                        text = stringResource(R.string.deeplink_import_confirm),
                                        onClick = { viewModel.confirmDeepLinkImport() },
                                        prominent = true,
                                        focusRequester = confirmFocus
                                    )
                                }
                            }
                        }

                        if (updateInfo.isAutoPrompt && updateInfo.updateAvailable) {
                            val updateFocus = remember { FocusRequester() }
                            val cleanInstalled = (updateInfo.installedVersion.ifBlank { BuildConfig.VERSION_NAME })
                                .trim().removePrefix("v").removePrefix("V")
                            val cleanLatest = updateInfo.latestTag.orEmpty()
                                .trim().removePrefix("v").removePrefix("V")
                            val notesText = updateInfo.releaseNotes?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.update_empty_notes)
                            GlassModalDialog(
                                onDismissRequest = {
                                    if (!updateInfo.downloading) viewModel.snoozeUpdatePrompt()
                                },
                                title = fmtDigits(stringResource(R.string.update_version_transition, cleanInstalled, cleanLatest)),
                                icon = GlassIcons.Download,
                                initialFocusRequester = updateFocus
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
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
                                    Spacer(modifier = Modifier.height(12.dp))
                                    Text(
                                        text = fmtDigits(stringResource(R.string.updates_downloading, pct)),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = look.accent
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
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
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = updateInfo.downloadError.orEmpty(),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.danger
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(16.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.update_modal_later),
                                            onClick = { viewModel.snoozeUpdatePrompt() }
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        when {
                                            updateInfo.needsInstallPermission && updateInfo.downloadedApkPath != null -> {
                                                GlassCapsuleButton(
                                                    text = stringResource(R.string.updates_grant_install_perm),
                                                    icon = GlassIcons.Shield,
                                                    prominent = true,
                                                    tint = look.warning,
                                                    focusRequester = updateFocus,
                                                    onClick = { viewModel.retryInstallDownloadedApk() }
                                                )
                                            }
                                            updateInfo.downloadedApkPath != null -> {
                                                GlassCapsuleButton(
                                                    text = stringResource(R.string.updates_install_now),
                                                    icon = GlassIcons.Box,
                                                    prominent = true,
                                                    focusRequester = updateFocus,
                                                    onClick = { viewModel.retryInstallDownloadedApk() }
                                                )
                                            }
                                            !updateInfo.apkDownloadUrl.isNullOrBlank() -> {
                                                GlassCapsuleButton(
                                                    text = stringResource(R.string.update_modal_download),
                                                    icon = GlassIcons.Download,
                                                    prominent = true,
                                                    focusRequester = updateFocus,
                                                    onClick = { viewModel.downloadAndInstallUpdate() }
                                                )
                                            }
                                            !updateInfo.releaseUrl.isNullOrBlank() -> {
                                                GlassCapsuleButton(
                                                    text = stringResource(R.string.update_modal_download),
                                                    icon = GlassIcons.Link,
                                                    prominent = true,
                                                    focusRequester = updateFocus,
                                                    onClick = {
                                                        val intent = Intent(
                                                            Intent.ACTION_VIEW,
                                                            Uri.parse(updateInfo.releaseUrl)
                                                        )
                                                        if (!DevicePlatform.safeStartActivity(context, intent)) {
                                                            viewModel.postMessage(
                                                                "${context.getString(R.string.msg_no_app_available)} (${updateInfo.releaseUrl})"
                                                            )
                                                        }
                                                        viewModel.dismissUpdatePrompt()
                                                    }
                                                )
                                            }
                                        }
                                    }
                                    if (!updateInfo.apkAssetName.isNullOrBlank()) {
                                        val sizeLabel = updateInfo.apkSizeBytes
                                            ?.takeIf { it > 0L }
                                            ?.let { fmtDigits(formatBytes(it)) }
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = if (sizeLabel != null) {
                                                fmtDigits(
                                                    stringResource(
                                                        R.string.update_asset_compact,
                                                        updateInfo.apkAssetName.orEmpty(),
                                                        sizeLabel
                                                    )
                                                )
                                            } else {
                                                updateInfo.apkAssetName.orEmpty()
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = look.textMuted,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }

                        var whatsNewDismissedLocal by remember { mutableStateOf(false) }
                        val whatsNewIds = remember { WhatsNew.notesForVersion(BuildConfig.VERSION_NAME) }
                        val showWhatsNewPopup = !whatsNewDismissedLocal &&
                            settings.onboardingCompleted &&
                            WhatsNew.shouldShowPopup(BuildConfig.VERSION_NAME, settings.lastSeenWhatsNewVersion) &&
                            !updateInfo.isAutoPrompt
                        if (showWhatsNewPopup && whatsNewIds.isNotEmpty()) {
                            val dismissWhatsNew: () -> Unit = {
                                whatsNewDismissedLocal = true
                                viewModel.markWhatsNewSeen(BuildConfig.VERSION_NAME)
                            }
                            GlassModalDialog(
                                onDismissRequest = dismissWhatsNew,
                                title = fmtDigits(stringResource(R.string.whats_new_title, BuildConfig.VERSION_NAME)),
                                icon = GlassIcons.Sparkles
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    whatsNewIds.forEach { resId ->
                                        Text(
                                            text = "• ${stringResource(resId)}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = look.textSecondary
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.whats_new_got_it),
                                            prominent = true,
                                            onClick = dismissWhatsNew,
                                            modifier = Modifier.testTag("whats_new_dismiss_button")
                                        )
                                    }
                                }
                            }
                        }

                        val initialFirstRunSteps = remember(settings.firstRunPermissionsSheetDone) {
                            FirstRunPermissionsPlanner.decideFirstRunSteps(
                                sdk = Build.VERSION.SDK_INT,
                                notifGranted = notifGranted,
                                vpnGranted = vpnGranted,
                                batteryExempt = batteryIgnored,
                                firstRunDone = settings.firstRunPermissionsSheetDone
                            )
                        }
                        var firstRunSheetDismissedLocal by remember { mutableStateOf(false) }
                        if (!settings.firstRunPermissionsSheetDone &&
                            initialFirstRunSteps.isNotEmpty() &&
                            !firstRunSheetDismissedLocal
                        ) {
                            val batteryOk = BatteryOptimizationPlanner.isEffectivelyOk(
                                isIgnoringBatteryOptimizations = batteryIgnored,
                                userConfirmedXiaomi = settings.xiaomiBatteryConfirmed
                            )
                            val showXiaomi = remember { BatteryOptimizationPlanner.isXiaomiOrHyperOs() }
                            val showOemGuidance = remember { BatteryOptimizationPlanner.needsOemAutostartGuidance() }
                            val dismissSheet: () -> Unit = {
                                firstRunSheetDismissedLocal = true
                                viewModel.markFirstRunPermissionsSheetDone()
                            }
                            GlassSheet(
                                onDismissRequest = dismissSheet,
                                title = stringResource(R.string.first_run_perms_title),
                                icon = GlassIcons.Shield
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.first_run_perms_subtitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = look.textSecondary
                                    )
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        OnboardingPermissionRow(
                                            title = stringResource(R.string.onb_notif_perm),
                                            subtitle = stringResource(
                                                if (notifGranted) R.string.onb_notif_allowed
                                                else R.string.first_run_notif_reason
                                            ),
                                            icon = GlassIcons.Bell,
                                            granted = notifGranted,
                                            grantActionLabel = stringResource(R.string.onb_allow),
                                            onClick = {
                                                if (!notifGranted) handleRequestNotifications()
                                            },
                                            modifier = Modifier.testTag("first_run_notif_row")
                                        )
                                        GlassDivider()
                                    }
                                    OnboardingPermissionRow(
                                        title = stringResource(R.string.onb_vpn_perm),
                                        subtitle = stringResource(
                                            if (vpnGranted) R.string.onb_vpn_granted else R.string.onb_vpn_required
                                        ),
                                        icon = GlassIcons.Lock,
                                        granted = vpnGranted,
                                        grantActionLabel = stringResource(R.string.onb_grant),
                                        onClick = handlePrepareVpnOnly,
                                        modifier = Modifier.testTag("first_run_vpn_row")
                                    )
                                    GlassDivider()
                                    val batterySub = when {
                                        batteryIgnored -> stringResource(R.string.perms_battery_system_ok)
                                        showXiaomi && settings.xiaomiBatteryConfirmed -> stringResource(R.string.perms_battery_user_confirmed)
                                        else -> stringResource(R.string.first_run_battery_optional_desc)
                                    }
                                    OnboardingPermissionRow(
                                        title = stringResource(R.string.onb_battery_perm),
                                        subtitle = batterySub,
                                        icon = GlassIcons.Shield,
                                        iconTint = if (batteryOk) look.success else look.warning,
                                        granted = batteryOk,
                                        grantActionLabel = stringResource(R.string.onb_allow),
                                        onClick = handleRequestBatteryExemption,
                                        modifier = Modifier.testTag("first_run_battery_row")
                                    )
                                    if (showOemGuidance && !batteryOk) {
                                        Text(
                                            text = if (showXiaomi) {
                                                stringResource(R.string.battery_xiaomi_manual_steps)
                                            } else {
                                                stringResource(R.string.battery_oem_generic_steps)
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = look.textSecondary,
                                            modifier = Modifier.padding(horizontal = 4.dp)
                                        )
                                        if (showXiaomi) {
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.battery_xiaomi_autostart_btn),
                                                icon = GlassIcons.Shield,
                                                onClick = { viewModel.openXiaomiAutoStartSettings() },
                                                modifier = Modifier.testTag("first_run_xiaomi_autostart_btn")
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)
                                    ) {
                                        GlassCapsuleButton(
                                            text = stringResource(R.string.first_run_perms_later),
                                            onClick = dismissSheet,
                                            modifier = Modifier.testTag("first_run_perms_later_button")
                                        )
                                        val allChecklistReady = (!initialFirstRunSteps.contains(FirstRunStep.NOTIFICATIONS) || notifGranted) &&
                                            vpnGranted && batteryOk
                                        if (allChecklistReady) {
                                            GlassCapsuleButton(
                                                text = stringResource(R.string.onb_finish),
                                                prominent = true,
                                                onClick = dismissSheet,
                                                modifier = Modifier.testTag("first_run_perms_done_button")
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun areNotificationsAllowed(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
    return runCatching {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
}
