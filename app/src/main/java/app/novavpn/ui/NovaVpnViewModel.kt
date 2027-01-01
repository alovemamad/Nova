package app.novavpn.ui

import android.app.Application
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.VpnService
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.novavpn.ServiceLocator
import app.novavpn.core.AppIconManager
import app.novavpn.core.BatteryOptimizationPlanner
import app.novavpn.core.DevicePlatform
import app.novavpn.core.SessionProxyAuth
import app.novavpn.ui.theme.CustomFontManager
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosisPlanner
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.Finding
import app.novavpn.core.net.GitHubUpdater
import app.novavpn.core.net.LanShareHelper
import app.novavpn.core.net.NetworkProfile
import app.novavpn.core.net.NetworkProfiler
import app.novavpn.core.net.OperatorDetector
import app.novavpn.core.net.SharedHttpClient
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueAttemptSpec
import app.novavpn.core.tun.MasqueFallbackLadder
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.GeoDiagnosticsState
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.data.store.ProfileShareCodec
import app.novavpn.data.store.SettingsMigrator
import app.novavpn.service.NovaVpnService
import com.example.R
import okhttp3.Request
import java.io.ByteArrayOutputStream
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppLanguage
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.AutoConnectSettings
import app.novavpn.domain.model.DataUsageDay
import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticFixAction
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.core.firefox.Fx
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.DomainTestResult
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.ExtensionCatalog
import app.novavpn.domain.model.ExtensionPlugin
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.GeoBatchUpdateProgress
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.InstalledAppInfo
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.UpdateInfo
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.routing.GeoRulePolicy
import app.novavpn.core.reconnect.SettingsReconnectPolicy
import app.novavpn.domain.model.AutoHealSensitivity
import app.novavpn.domain.model.ReconnectRequirement
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class StartupDestination {
    LOADING,
    ONBOARDING,
    MAIN
}

fun resolveStartupDestination(loadedSettings: AppSettings?): StartupDestination = when {
    loadedSettings == null -> StartupDestination.LOADING
    loadedSettings.onboardingCompleted -> StartupDestination.MAIN
    else -> StartupDestination.ONBOARDING
}

fun resolveLanguageCode(
    language: AppLanguage,
    systemLocale: Locale = Locale.getDefault()
): String = when (language) {
    AppLanguage.FA -> "fa"
    AppLanguage.EN -> "en"
    AppLanguage.SYSTEM -> if (systemLocale.language.lowercase(Locale.US).startsWith("fa")) "fa" else "en"
}

class NovaVpnViewModel(application: Application) : AndroidViewModel(application) {
    private val appCtx = application.applicationContext
    private val settingsRepo = ServiceLocator.settingsRepository
    private val statsRepo = ServiceLocator.statsRepository
    private val geoResourceRepo = ServiceLocator.geoResourceRepository
    private val firefoxSettingsRepo = ServiceLocator.firefoxSettingsRepository
    private val diagnosticsEngine = ServiceLocator.diagnosticsEngine
    private val networkProfiler = ServiceLocator.networkProfiler
    private val vpnController = ServiceLocator.vpnController

    val loadedSettings: StateFlow<AppSettings?> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val settingsLoaded: StateFlow<Boolean> = loadedSettings
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val settings: StateFlow<AppSettings> = loadedSettings
        .filterNotNull()
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val firefoxSettings: StateFlow<FirefoxSettings> = firefoxSettingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, FirefoxSettings())

    val profiles: StateFlow<List<VpnProfile>> = settingsRepo.profilesFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val activeProfile: StateFlow<VpnProfile?> = combine(loadedSettings, profiles) { s, list ->
        if (s == null) null else list.firstOrNull { it.id == s.activeProfileId } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val runtimeStatus: StateFlow<VpnRuntimeStatus> = vpnController.status
    val speedHistory: StateFlow<List<Pair<Long, Long>>> = vpnController.speedHistory
    val testingTelemetry: StateFlow<Boolean> = vpnController.testingTelemetry
    val telemetryUpdatedAtMs: StateFlow<Long> = vpnController.telemetryUpdatedAtMs
    val dailyUsage: StateFlow<List<DataUsageDay>> = statsRepo.dailyUsageFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    val sessionHistory: StateFlow<List<SessionRecord>> = statsRepo.sessionsFlow
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    val logs: StateFlow<List<LogEntry>> = LogRepository.logs

    val geoResources: StateFlow<List<GeoResourceItem>> = geoResourceRepo.resources
    val isUpdatingGeoResources: StateFlow<Boolean> = geoResourceRepo.isUpdatingAll
    val geoBatchProgress: StateFlow<GeoBatchUpdateProgress?> = geoResourceRepo.batchUpdateProgress
    val geoDiagnostics: StateFlow<GeoDiagnosticsState> = combine(
        geoResources,
        profiles,
        activeProfile
    ) { _, profileList, active ->
        geoResourceRepo.inspectGeoDiagnostics(profileList, active)
    }.stateIn(viewModelScope, SharingStarted.Lazily, GeoDiagnosticsState())
    val unresolvedGeoTags: StateFlow<List<String>> = geoDiagnostics
        .map { it.unresolvedTags }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val compiledGeoPreview: StateFlow<GeoDatParser.CompiledProfileGeoRules> = combine(
        settings.map {
            listOf(
                it.useFullIranDatDirectList,
                it.applyGeoDirectOnChainedRoutes,
                it.disableAllGeoDirectRules,
                it.excludedGeoRules
            )
        }.distinctUntilChanged(),
        activeProfile.map { p ->
            p?.let { listOf(it.id, it.directRules, it.blockRules, it.routeChain) }
        }.distinctUntilChanged(),
        geoResources,
        runtimeStatus.map {
            val connecting = it.state == VpnState.CONNECTING ||
                it.state == VpnState.VALIDATING ||
                it.state == VpnState.RECONNECTING
            val connectedRoute = if (it.state == VpnState.CONNECTED || it.state == VpnState.DEGRADED) {
                it.activeRoute
            } else {
                null
            }
            Triple(connectedRoute, connecting, it.isFirefoxSession)
        }.distinctUntilChanged(),
        firefoxSettings.map { listOf(it.viaAether, it.mode, it.country) }.distinctUntilChanged()
    ) { _, _, _, (connectedRoute, connecting, isFx), _ ->
        val currentSettings = settings.value
        val profile = if (isFx) {
            firefoxSettings.value.toTransientProfile()
        } else {
            activeProfile.value ?: settingsRepo.getActiveProfile()
        }
        val effectiveRoute = connectedRoute ?: profile.routeChain
        geoResourceRepo.compileRulesForProfile(
            profile = profile,
            settings = currentSettings,
            effectiveRoute = effectiveRoute,
            connectInProgress = connecting
        )
    }.stateIn(viewModelScope, SharingStarted.Lazily, GeoDatParser.CompiledProfileGeoRules())

    private val _geoActionError = MutableStateFlow<String?>(null)
    val geoActionError: StateFlow<String?> = _geoActionError.asStateFlow()

    private val _updatingGeoIds = MutableStateFlow<Set<String>>(emptySet())
    val updatingGeoIds: StateFlow<Set<String>> = _updatingGeoIds.asStateFlow()

    private val _deletingGeoIds = MutableStateFlow<Set<String>>(emptySet())

    private val _installingExtensionIds = MutableStateFlow<Set<String>>(emptySet())
    val installingExtensionIds: StateFlow<Set<String>> = _installingExtensionIds.asStateFlow()

    private val _isInstallingRecommendedPack = MutableStateFlow(false)
    val isInstallingRecommendedPack: StateFlow<Boolean> = _isInstallingRecommendedPack.asStateFlow()

    private val _isInstallingCustomExtension = MutableStateFlow(false)
    val isInstallingCustomExtension: StateFlow<Boolean> = _isInstallingCustomExtension.asStateFlow()

    private val _discoveredExtensions = MutableStateFlow<List<ExtensionPlugin>>(emptyList())
    val discoveredExtensions: StateFlow<List<ExtensionPlugin>> = _discoveredExtensions.asStateFlow()

    private val _isRefreshingExtensionsCatalog = MutableStateFlow(false)
    val isRefreshingExtensionsCatalog: StateFlow<Boolean> = _isRefreshingExtensionsCatalog.asStateFlow()

    private val _diagnosticReport = MutableStateFlow(DiagnosticReport())
    val diagnosticReport: StateFlow<DiagnosticReport> = _diagnosticReport.asStateFlow()

    val networkProfile: StateFlow<NetworkProfile?> = networkProfiler.latestProfile
    private val _networkProfileRunning = MutableStateFlow(false)
    val networkProfileRunning: StateFlow<Boolean> = _networkProfileRunning.asStateFlow()
    private val _networkFindings = MutableStateFlow<List<Finding>>(emptyList())
    val networkFindings: StateFlow<List<Finding>> = _networkFindings.asStateFlow()

    private val _antiFilterUiState = MutableStateFlow(app.novavpn.ui.settings.AntiFilterUiState())
    val antiFilterUiState: StateFlow<app.novavpn.ui.settings.AntiFilterUiState> = _antiFilterUiState.asStateFlow()
    private var antiFilterJob: kotlinx.coroutines.Job? = null
    private var antiFilterSavedBackupProfile: VpnProfile? = null

    private val _unifiedDiagState = MutableStateFlow(app.novavpn.core.net.diag.UnifiedDiagState())
    val unifiedDiagState: StateFlow<app.novavpn.core.net.diag.UnifiedDiagState> = _unifiedDiagState.asStateFlow()
    private var unifiedDiagJob: Job? = null
    private var unifiedAutoFixJob: Job? = null
    private var verifyNetProfileJob: Job? = null
    private var profileBuilderJob: Job? = null
    private val _profileBuilderState = MutableStateFlow(app.novavpn.core.profilebuilder.ProfileBuilderState())
    val profileBuilderState: StateFlow<app.novavpn.core.profilebuilder.ProfileBuilderState> = _profileBuilderState.asStateFlow()

    private var batchProfileTestJob: Job? = null
    private val _profileBatchTestState = MutableStateFlow(app.novavpn.ui.diagnostics.ProfileBatchTestState())
    val profileBatchTestState: StateFlow<app.novavpn.ui.diagnostics.ProfileBatchTestState> = _profileBatchTestState.asStateFlow()

    private var dnsScanJob: Job? = null
    private val _dnsScanState = MutableStateFlow(app.novavpn.ui.diagnostics.DnsScanUiState())
    val dnsScanState: StateFlow<app.novavpn.ui.diagnostics.DnsScanUiState> = _dnsScanState.asStateFlow()

    private var mtuFinderJob: Job? = null
    private val _mtuFinderState = MutableStateFlow(app.novavpn.ui.diagnostics.MtuFinderUiState())
    val mtuFinderState: StateFlow<app.novavpn.ui.diagnostics.MtuFinderUiState> = _mtuFinderState.asStateFlow()

    private var latestUnifiedRemedies: List<app.novavpn.core.antifilter.Remedy> = emptyList()

    private val _domainTestResult = MutableStateFlow<DomainTestResult?>(null)
    val domainTestResult: StateFlow<DomainTestResult?> = _domainTestResult.asStateFlow()

    private val _domainTestRunning = MutableStateFlow(false)
    val domainTestRunning: StateFlow<Boolean> = _domainTestRunning.asStateFlow()

    private val _updateInfo = MutableStateFlow(UpdateInfo())
    val updateInfo: StateFlow<UpdateInfo> = _updateInfo.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppInfo>> = _installedApps.asStateFlow()

    private val _lanAddresses = MutableStateFlow<List<LanShareHelper.Addr>>(emptyList())
    val lanAddresses: StateFlow<List<LanShareHelper.Addr>> = _lanAddresses.asStateFlow()

    private val _batteryOptimizationIgnored = MutableStateFlow(false)
    val batteryOptimizationIgnored: StateFlow<Boolean> = _batteryOptimizationIgnored.asStateFlow()

    private val _notificationHintDismissedThisStart = MutableStateFlow(false)
    val notificationHintDismissedThisStart: StateFlow<Boolean> = _notificationHintDismissedThisStart.asStateFlow()

    private val _undoDiagnosticProfile = MutableStateFlow<VpnProfile?>(null)
    val undoDiagnosticProfile: StateFlow<VpnProfile?> = _undoDiagnosticProfile.asStateFlow()

    private val _uiMessage = MutableStateFlow<String?>(null)
    val uiMessage: StateFlow<String?> = _uiMessage.asStateFlow()

    private val _previewClarity = MutableStateFlow<Float?>(null)
    val previewClarity: StateFlow<Float?> = _previewClarity.asStateFlow()

    private val _pendingDeepLinkProfile = MutableStateFlow<VpnProfile?>(null)
    val pendingDeepLinkProfile: StateFlow<VpnProfile?> = _pendingDeepLinkProfile.asStateFlow()

    private val _openFirefoxRequestCount = MutableStateFlow(0)
    val openFirefoxRequestCount: StateFlow<Int> = _openFirefoxRequestCount.asStateFlow()

    private val _openBatteryGuideRequestCount = MutableStateFlow(0)
    val openBatteryGuideRequestCount: StateFlow<Int> = _openBatteryGuideRequestCount.asStateFlow()

    private val appsLoading = AtomicBoolean(false)
    private val updateCheckInFlight = AtomicBoolean(false)
    private val updateDownloadInFlight = AtomicBoolean(false)
    private val autoUpdateCheckedThisLaunch = AtomicBoolean(false)
    private var diagnosticsJob: Job? = null
    private var networkProfileJob: Job? = null
    private var speedTestJob: Job? = null
    private var domainTestJob: Job? = null
    private var settingsReconnectDebounceJob: Job? = null

    private val startupExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        LogRepository.e(
            "NovaVpnViewModel",
            "Startup coroutine error: ${throwable::class.java.simpleName}: ${throwable.message}"
        )
    }

    init {
        viewModelScope.launch(Dispatchers.IO + startupExceptionHandler) {
            val savedDiagTs = app.novavpn.core.net.diag.UnifiedDiagnosticsStore.lastRunTimestampMs(appCtx)
            if (savedDiagTs != null) {
                while (true) {
                    val current = _unifiedDiagState.value
                    if (current.lastRunTimestampMs != null) break
                    if (_unifiedDiagState.compareAndSet(current, current.copy(lastRunTimestampMs = savedDiagTs))) break
                }
            }
        }
        viewModelScope.launch(startupExceptionHandler) {
            try {
                vpnController.checkAutoConnectRules()
            } catch (t: Throwable) {
                LogRepository.e("NovaVpnViewModel", "checkAutoConnectRules failed: ${t.message}")
            }
            refreshBatteryOptimizationState()
        }
        viewModelScope.launch(startupExceptionHandler) {
            val cachedCatalog = geoResourceRepo.loadCachedChocolate4uSrsCatalog()
            if (cachedCatalog.isNotEmpty()) {
                val existingFiles = ExtensionCatalog.plugins
                    .map { it.fileName.lowercase(Locale.US) }
                    .toSet()
                _discoveredExtensions.value = cachedCatalog.filterNot {
                    it.fileName.lowercase(Locale.US) in existingFiles
                }
            }
        }
        viewModelScope.launch(startupExceptionHandler) {
            vpnController.userNotices.collect { notice ->
                _uiMessage.value = notice
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
    }

    fun consumeMessage() {
        _uiMessage.value = null
    }

    fun postMessage(msg: String) {
        _uiMessage.value = msg
    }

    fun requestOpenFirefoxSection() {
        _openFirefoxRequestCount.value = _openFirefoxRequestCount.value + 1
    }

    fun consumeOpenFirefoxRequest() {
        _openFirefoxRequestCount.value = 0
    }

    fun requestOpenBatteryGuideSection() {
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                s.copy(expandedSettingsSections = s.expandedSettingsSections + "connection")
            }
            _openBatteryGuideRequestCount.value = _openBatteryGuideRequestCount.value + 1
        }
    }

    fun consumeOpenBatteryGuideRequest() {
        _openBatteryGuideRequestCount.value = 0
    }

    fun clearGeoActionError() {
        _geoActionError.value = null
    }

    fun handleIncomingProfileUri(rawUri: String) {
        val res = ProfileShareCodec.decodeFromText(rawUri)
        res.onSuccess { prof ->
            _pendingDeepLinkProfile.value = prof
        }.onFailure { err ->
            _uiMessage.value = err.message ?: "Could not parse profile link"
        }
    }

    fun confirmDeepLinkImport() {
        val prof = _pendingDeepLinkProfile.value ?: return
        _pendingDeepLinkProfile.value = null
        viewModelScope.launch {
            settingsRepo.saveProfile(prof, setActive = true)
            _uiMessage.value = "Imported profile: ${prof.name}"
        }
    }

    fun dismissDeepLinkImport() {
        _pendingDeepLinkProfile.value = null
    }

    fun completeOnboarding() {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(onboardingCompleted = true) }
        }
    }

    fun markFirstRunPermissionsSheetDone() {
        viewModelScope.launch {
            settingsRepo.updateSettings {
                if (it.firstRunPermissionsSheetDone) it else it.copy(firstRunPermissionsSheetDone = true)
            }
        }
    }

    fun markWhatsNewSeen(version: String) {
        if (version.isBlank()) return
        viewModelScope.launch {
            settingsRepo.updateSettings {
                if (it.lastSeenWhatsNewVersion == version) it else it.copy(lastSeenWhatsNewVersion = version)
            }
        }
    }

    fun dismissNotificationHintForSession() {
        _notificationHintDismissedThisStart.value = true
    }

    fun recordNotificationPermissionResult(granted: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                if (granted) {
                    if (s.notificationDenialCount == 0) s else s.copy(notificationDenialCount = 0)
                } else {
                    s.copy(notificationDenialCount = (s.notificationDenialCount + 1).coerceAtMost(10))
                }
            }
        }
        refreshNotificationsCheckIfPresent()
    }

    fun openAppNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, appCtx.packageName)
        }
        if (!DevicePlatform.safeStartActivity(appCtx, intent)) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${appCtx.packageName}"))
            if (!DevicePlatform.safeStartActivity(appCtx, fallback)) {
                _uiMessage.value = appCtx.getString(R.string.msg_system_settings_unavailable)
            }
        }
    }

    fun openUsageAccessSettings() {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        if (!DevicePlatform.safeStartActivity(appCtx, intent)) {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${appCtx.packageName}"))
            if (!DevicePlatform.safeStartActivity(appCtx, fallback)) {
                _uiMessage.value = appCtx.getString(R.string.msg_system_settings_unavailable)
            }
        }
    }

    fun setAutoHealEnabled(enabled: Boolean) {
        updateSettings { it.copy(autoHealEnabled = enabled) }
    }

    fun setAutoHealSensitivity(sensitivity: AutoHealSensitivity) {
        updateSettings { it.copy(autoHealSensitivity = sensitivity) }
    }

    fun setManualOperatorOverride(operatorId: OperatorId) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(manualOperatorOverride = operatorId) }
            val info = OperatorDetector.detect(appCtx, operatorId)
            val isFa = activeLanguageCode().startsWith("fa")
            val label = OperatorDetector.displayLabel(info.operatorId, info.carrierName, isFa)
            vpnController.updateRuntimeStatus {
                it.copy(
                    activeOperator = info.operatorId,
                    activeOperatorName = label
                )
            }
        }
    }

    private fun isTunnelActiveForAutoReconnect(state: VpnState): Boolean =
        state == VpnState.CONNECTED ||
            state == VpnState.DEGRADED ||
            state == VpnState.CONNECTING ||
            state == VpnState.VALIDATING ||
            state == VpnState.RECONNECTING ||
            state == VpnState.RECOVERING ||
            state == VpnState.PAUSED

    private fun reconnectIfActive(
        forceFreshTunRebuild: Boolean = false,
        useFreshScan: Boolean = false,
        tunOnly: Boolean = false
    ) {
        if (!isTunnelActiveForAutoReconnect(runtimeStatus.value.state)) return
        settingsReconnectDebounceJob?.cancel()
        vpnController.updateRuntimeStatus { it.copy(applyingChanges = true) }
        settingsReconnectDebounceJob = viewModelScope.launch {
            delay(800L)
            if (isTunnelActiveForAutoReconnect(runtimeStatus.value.state)) {
                vpnController.reconnectForSettingsChange(
                    forceFreshTunRebuild = forceFreshTunRebuild,
                    useFreshScan = useFreshScan,
                    tunOnly = tunOnly
                )
            } else {
                vpnController.updateRuntimeStatus { it.copy(applyingChanges = false) }
            }
        }
    }

    fun setPreviewClarity(clarity: Float?) {
        _previewClarity.value = clarity?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)
    }

    fun commitClarity(clarity: Float) {
        val clamped = if (clarity.isFinite()) clarity.coerceIn(0f, 1f) else 0.75f
        _previewClarity.value = null
        val mat = when {
            clamped >= 0.85f -> app.novavpn.domain.model.GlassMaterial.CLEAR
            clamped >= 0.50f -> app.novavpn.domain.model.GlassMaterial.REGULAR
            else -> app.novavpn.domain.model.GlassMaterial.TINTED
        }
        updateSettings { s ->
            s.copy(glass = s.glass.copy(clarity = clamped, material = mat))
        }
    }

    fun setGlassOutlines(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(glassOutlines = enabled)) }
    }

    fun setFullLiquidGlass(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(fullLiquidGlass = enabled)) }
    }

    fun setAnimationSpeed(speed: Float) {
        val clamped = if (speed.isFinite()) speed.coerceIn(0.5f, 2.0f) else 1.0f
        updateSettings { it.copy(glass = it.glass.copy(animationSpeed = clamped)) }
    }

    fun setHeroAnimations(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(heroAnimations = enabled)) }
    }

    fun setPerformanceMode(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(performanceMode = enabled)) }
    }

    fun setAlwaysBlur(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(alwaysBlur = enabled)) }
    }

    fun setUseSystemFont(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(useSystemFont = enabled)) }
    }

    fun setInterfaceScale(scale: Float) {
        val clamped = if (scale.isFinite()) scale.coerceIn(0.8f, 1.3f) else 1.0f
        updateSettings { it.copy(glass = it.glass.copy(interfaceScale = clamped)) }
    }

    fun setHideStatusBar(enabled: Boolean) {
        updateSettings { it.copy(glass = it.glass.copy(hideStatusBar = enabled)) }
    }

    fun selectAppIcon(iconId: String) {
        val target = AppIconManager.normalizeId(iconId)
        AppIconManager.applyIcon(appCtx, target)
            .onSuccess { applied ->
                updateSettings {
                    it.copy(glass = it.glass.copy(appIconId = applied, matchAppIconColor = false))
                }
            }
            .onFailure { err ->
                _uiMessage.value = err.message ?: "Could not update app icon"
            }
    }

    fun setMatchAppIconColor(enabled: Boolean) {
        if (!enabled) {
            updateSettings { it.copy(glass = it.glass.copy(matchAppIconColor = false)) }
            return
        }
        val matchedId = AppIconManager.closestIconForTint(settings.value.glass.tint)
        AppIconManager.applyIcon(appCtx, matchedId)
            .onSuccess { applied ->
                updateSettings {
                    it.copy(glass = it.glass.copy(appIconId = applied, matchAppIconColor = true))
                }
            }
            .onFailure { err ->
                _uiMessage.value = err.message ?: "Could not update app icon"
            }
    }

    fun importCustomFont(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                CustomFontManager.importFont(appCtx, uri)
            }
            result.onSuccess { imported ->
                updateSettings {
                    it.copy(
                        glass = it.glass.copy(
                            customFontPath = imported.path,
                            customFontName = imported.displayName,
                            useSystemFont = false
                        )
                    )
                }
                _uiMessage.value = appCtx.getString(R.string.settings_custom_font_imported, imported.displayName)
            }.onFailure { err ->
                val reason = err.message ?: appCtx.getString(R.string.settings_custom_font_error)
                _uiMessage.value = reason
            }
        }
    }

    fun removeCustomFont() {
        val oldPath = settings.value.glass.customFontPath
        viewModelScope.launch(Dispatchers.IO) {
            CustomFontManager.deleteCustomFont(appCtx, oldPath)
        }
        updateSettings {
            it.copy(glass = it.glass.copy(customFontPath = "", customFontName = ""))
        }
        _uiMessage.value = appCtx.getString(R.string.settings_custom_font_removed)
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            var beforeSnapshot: AppSettings? = null
            var afterSnapshot: AppSettings? = null
            settingsRepo.updateSettings { current ->
                beforeSnapshot = current
                transform(current).also { afterSnapshot = it }
            }
            val before = beforeSnapshot ?: return@launch
            val after = afterSnapshot ?: return@launch
            if (after.glass.matchAppIconColor &&
                (before.glass.tint != after.glass.tint || before.dynamicColor != after.dynamicColor)
            ) {
                val matchedId = AppIconManager.closestIconForTint(after.glass.tint)
                if (matchedId != after.glass.appIconId) {
                    AppIconManager.applyIcon(appCtx, matchedId).onSuccess { applied ->
                        settingsRepo.updateSettings { cur ->
                            if (cur.glass.matchAppIconColor && cur.glass.appIconId != applied) {
                                cur.copy(glass = cur.glass.copy(appIconId = applied))
                            } else {
                                cur
                            }
                        }
                    }
                }
            }
            if (before.autoConnect != after.autoConnect) {
                app.novavpn.service.AutoConnectCoordinator.sync(appCtx, after.autoConnect)
            }
            if (!isTunnelActiveForAutoReconnect(runtimeStatus.value.state)) return@launch

            if (before.vpnMode != after.vpnMode) {
                settingsReconnectDebounceJob?.cancel()
                vpnController.switchModeAndReconnectIfActive(before.vpnMode, after.vpnMode)
                return@launch
            }

            when (SettingsReconnectPolicy.requiresReconnect(before, after)) {
                ReconnectRequirement.NONE -> Unit
                ReconnectRequirement.RESTART_TUN_ONLY -> {
                    reconnectIfActive(
                        forceFreshTunRebuild = true,
                        useFreshScan = false,
                        tunOnly = true
                    )
                }
                ReconnectRequirement.RESTART_CORE -> {
                    val forceFreshTunRebuild =
                        before.tunEnginePreference != after.tunEnginePreference ||
                            before.splitTunnelMode != after.splitTunnelMode ||
                            before.splitTunnelPackages != after.splitTunnelPackages ||
                            before.blockIpv6Leak != after.blockIpv6Leak
                    reconnectIfActive(
                        forceFreshTunRebuild = forceFreshTunRebuild,
                        useFreshScan = before.activeProfileId != after.activeProfileId,
                        tunOnly = false
                    )
                }
            }
        }
    }

    fun toggleConnect() {
        vpnController.toggleConnect(useFreshScan = false)
    }

    fun updateFirefoxSettings(transform: (FirefoxSettings) -> FirefoxSettings) {
        viewModelScope.launch {
            firefoxSettingsRepo.updateSettings { current ->
                transform(current).normalized()
            }
        }
    }

    fun toggleFirefoxConnect() {
        val st = runtimeStatus.value
        if (st.isFirefoxSession && st.state != VpnState.DISCONNECTED && st.state != VpnState.ERROR) {
            Fx.markSignIn(false)
        }
        vpnController.toggleFirefoxConnect(firefoxSettings.value)
    }

    fun applyAndReconnectFirefox(fx: FirefoxSettings = firefoxSettings.value) {
        viewModelScope.launch {
            val normalized = fx.normalized()
            firefoxSettingsRepo.updateSettings { normalized }
            vpnController.applyAndReconnectFirefox(normalized)
        }
    }

    fun releaseFirefoxManagementIfIdle() {
        if (Fx.signInActive) return
        val now = SystemClock.elapsedRealtime()
        if (now - Fx.lastApiUseMs < 600_000L) return
        val st = runtimeStatus.value
        if (!st.isFirefoxSession || st.state == VpnState.DISCONNECTED || st.state == VpnState.ERROR) {
            viewModelScope.launch(Dispatchers.IO) {
                Fx.releaseManagementAsync()
            }
        }
    }

    fun connectWithFreshScan() {
        vpnController.reconnectFreshScan()
    }

    fun pauseOrResume() {
        if (runtimeStatus.value.state == VpnState.PAUSED) {
            vpnController.resume()
        } else {
            vpnController.pause()
        }
    }

    fun disconnectCompletely() {
        vpnController.disconnect(DropReason.USER_DISCONNECTED)
    }

    fun dismissSingBoxAutoNotice() {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(showSingBoxAutoNotice = false) }
        }
    }

    fun clearVpnError() {
        vpnController.clearError()
    }

    fun refreshTelemetry() {
        vpnController.refreshTelemetry()
    }

    fun refreshLanAddresses() {
        viewModelScope.launch(Dispatchers.IO) {
            _lanAddresses.value = LanShareHelper.addresses()
        }
    }

    fun refreshBatteryOptimizationState() {
        viewModelScope.launch(Dispatchers.IO) {
            val pm = appCtx.getSystemService(PowerManager::class.java)
            _batteryOptimizationIgnored.value = pm?.let {
                runCatching { it.isIgnoringBatteryOptimizations(appCtx.packageName) }.getOrDefault(false)
            } ?: false
        }
    }

    fun selectProfile(id: String) {
        viewModelScope.launch {
            var changed = false
            settingsRepo.updateSettings { current ->
                if (current.activeProfileId != id) changed = true
                current.copy(activeProfileId = id)
            }
            if (changed) {
                reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = true)
            }
        }
    }

    fun trySmartAutoConnection() {
        viewModelScope.launch {
            val wasConnecting = runtimeStatus.value.state == VpnState.CONNECTING ||
                runtimeStatus.value.state == VpnState.VALIDATING ||
                runtimeStatus.value.state == VpnState.RECONNECTING
            if (wasConnecting) {
                vpnController.cancelInFlightConnectAndWait()
            }
            val current = settingsRepo.getActiveProfile()
            if (current.routeChain != RouteChain.SMART_AUTO) {
                val existingSmart = settingsRepo.getProfiles()
                    .firstOrNull { it.routeChain == RouteChain.SMART_AUTO }
                if (existingSmart != null) {
                    settingsRepo.updateSettings { it.copy(activeProfileId = existingSmart.id) }
                } else {
                    val created = VpnProfile(
                        id = "preset-smart-auto",
                        name = appCtx.getString(R.string.route_smart_auto_short),
                        routeChain = RouteChain.SMART_AUTO,
                        aetherProtocol = AetherProtocol.MASQUE,
                        masqueOverH2 = false,
                        mtu = current.mtu
                    )
                    settingsRepo.saveProfile(created, setActive = true)
                }
            }
            vpnController.clearError()
            vpnController.connect(useFreshScan = true)
        }
    }

    /**
     * U3: Unified Home exit capsule selection without creating new profiles.
     * Persists [mode] in AppSettings.homeExitMode, updates SharedConnectionSettings & active profile overrides,
     * and connects or reconnects immediately.
     */
    fun selectExitModeAndConnect(mode: app.novavpn.domain.model.HomeExitMode, countryCode: String) {
        viewModelScope.launch {
            val cleanCc = when (mode) {
                app.novavpn.domain.model.HomeExitMode.IR_FAST -> ""
                else -> app.novavpn.domain.validation.InputValidators.normalizeExitCountry(countryCode)
            }
            val wasConnecting = runtimeStatus.value.state == VpnState.CONNECTING ||
                runtimeStatus.value.state == VpnState.VALIDATING ||
                runtimeStatus.value.state == VpnState.RECONNECTING
            if (wasConnecting) {
                vpnController.cancelInFlightConnectAndWait()
            }

            settingsRepo.updateSettings { s ->
                s.copy(homeExitMode = mode)
            }

            val current = settingsRepo.getActiveProfile()
            val updatedRoute = when (mode) {
                app.novavpn.domain.model.HomeExitMode.COUNTRY_H3 ->
                    if (current.routeChain == RouteChain.AETHER_PSIPHON ||
                        current.routeChain == RouteChain.PSIPHON_ONLY ||
                        current.routeChain == RouteChain.PSIPHON_REVERSE ||
                        RouteChain.isFirefoxRoute(current.routeChain)
                    ) RouteChain.AETHER else current.routeChain
                app.novavpn.domain.model.HomeExitMode.COUNTRY_PSIPHON ->
                    if (current.routeChain == RouteChain.SMART_AUTO || current.routeChain == RouteChain.AETHER) {
                        RouteChain.AETHER_PSIPHON
                    } else current.routeChain
                app.novavpn.domain.model.HomeExitMode.IR_FAST -> current.routeChain
            }
            val updatedH2 = when (mode) {
                app.novavpn.domain.model.HomeExitMode.COUNTRY_H3 -> false
                app.novavpn.domain.model.HomeExitMode.COUNTRY_PSIPHON -> true
                app.novavpn.domain.model.HomeExitMode.IR_FAST -> current.masqueOverH2
            }
            val updatedProto = when (mode) {
                app.novavpn.domain.model.HomeExitMode.COUNTRY_H3 ->
                    if (current.aetherProtocol == AetherProtocol.WIREGUARD || current.aetherProtocol == AetherProtocol.WARP_IN_WARP) {
                        AetherProtocol.MASQUE
                    } else current.aetherProtocol
                else -> current.aetherProtocol
            }
            val updatedProfile = current.copy(
                routeChain = updatedRoute,
                aetherProtocol = updatedProto,
                masqueOverH2 = updatedH2,
                exitCountry = cleanCc,
                psiphonRegion = cleanCc.ifBlank { "AUTO" },
                requiresCountry = mode != app.novavpn.domain.model.HomeExitMode.IR_FAST && cleanCc.length == 2,
                updatedAtEpochMs = System.currentTimeMillis()
            )
            settingsRepo.saveProfile(updatedProfile, setActive = true)

            when (runtimeStatus.value.state) {
                VpnState.CONNECTED,
                VpnState.DEGRADED,
                VpnState.CONNECTING,
                VpnState.VALIDATING,
                VpnState.RECONNECTING,
                VpnState.PAUSED -> vpnController.reconnectFreshScan()
                else -> vpnController.connect(useFreshScan = false)
            }
        }
    }

    fun selectCountryAndConnect(regionCode: String) {
        viewModelScope.launch {
            val normalized = regionCode.trim().uppercase().ifBlank { "AUTO" }
            val wasConnecting = runtimeStatus.value.state == VpnState.CONNECTING ||
                runtimeStatus.value.state == VpnState.VALIDATING ||
                runtimeStatus.value.state == VpnState.RECONNECTING
            if (wasConnecting) {
                vpnController.cancelInFlightConnectAndWait()
            }

            val current = settingsRepo.getActiveProfile()
            if (current.isCountryIndependent) {
                if (normalized == "AUTO") {
                    when (runtimeStatus.value.state) {
                        VpnState.CONNECTED,
                        VpnState.DEGRADED,
                        VpnState.CONNECTING,
                        VpnState.VALIDATING,
                        VpnState.RECONNECTING,
                        VpnState.PAUSED -> vpnController.reconnectFreshScan()
                        else -> vpnController.connect(useFreshScan = false)
                    }
                    return@launch
                }
                val existingPsiphon = settingsRepo.getProfiles().firstOrNull {
                    !it.isCountryIndependent &&
                        (it.routeChain == RouteChain.AETHER_PSIPHON ||
                            it.routeChain == RouteChain.PSIPHON_ONLY ||
                            it.routeChain == RouteChain.PSIPHON_REVERSE)
                }
                val target = (existingPsiphon ?: VpnProfile(
                    id = "preset-aether-psiphon",
                    name = "Aether → Psiphon",
                    routeChain = RouteChain.AETHER_PSIPHON,
                    aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
                    masqueOverH2 = true,
                    requiresCountry = true,
                    mtu = current.mtu
                )).copy(psiphonRegion = normalized, requiresCountry = true)
                settingsRepo.saveProfile(target, setActive = true)
            } else {
                val needsPsiphonSwitch = normalized != "AUTO" &&
                    current.routeChain != RouteChain.AETHER_PSIPHON &&
                    current.routeChain != RouteChain.PSIPHON_ONLY &&
                    current.routeChain != RouteChain.PSIPHON_REVERSE
                val updated = current.copy(
                    psiphonRegion = normalized,
                    routeChain = if (needsPsiphonSwitch) RouteChain.AETHER_PSIPHON else current.routeChain
                )
                settingsRepo.saveProfile(updated, setActive = true)
            }
            when (runtimeStatus.value.state) {
                VpnState.CONNECTED,
                VpnState.DEGRADED,
                VpnState.CONNECTING,
                VpnState.VALIDATING,
                VpnState.RECONNECTING,
                VpnState.PAUSED -> vpnController.reconnectFreshScan()
                else -> vpnController.connect(useFreshScan = true)
            }
        }
    }

    fun saveProfile(profile: VpnProfile, setActive: Boolean = false) {
        viewModelScope.launch {
            val normalized = if (profile.id == VpnProfile.PRESET_AETHER_ID) {
                profile.copy(requiresCountry = false, psiphonRegion = "")
            } else if (!profile.requiresCountry) {
                profile.copy(psiphonRegion = "")
            } else {
                profile
            }
            val currentActiveId = settings.value.activeProfileId
            val previousActive = profiles.value.firstOrNull { it.id == currentActiveId }
            val isActiveTarget = setActive || normalized.id == currentActiveId

            settingsRepo.saveProfile(normalized, setActive)
            _uiMessage.value = "Saved profile: ${normalized.name}"
            if (isActiveTarget && normalized != previousActive) {
                val req = if (previousActive != null && normalized.id == previousActive.id) {
                    SettingsReconnectPolicy.requiresReconnect(
                        oldSettings = settings.value,
                        newSettings = settings.value,
                        oldProfile = previousActive,
                        newProfile = normalized
                    )
                } else {
                    ReconnectRequirement.RESTART_CORE
                }
                when (req) {
                    ReconnectRequirement.NONE -> Unit
                    ReconnectRequirement.RESTART_TUN_ONLY ->
                        reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false, tunOnly = true)
                    ReconnectRequirement.RESTART_CORE ->
                        reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = true, tunOnly = false)
                }
            }
        }
    }

    fun duplicateProfile(id: String) {
        viewModelScope.launch {
            settingsRepo.duplicateProfile(id)
        }
    }

    fun deleteProfile(id: String) {
        viewModelScope.launch {
            settingsRepo.deleteProfile(id)
        }
    }

    fun importProfileFromText(raw: String) {
        viewModelScope.launch {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                _uiMessage.value = "Could not parse profile"
                return@launch
            }
            val payloadResult = if (
                trimmed.startsWith("https://", ignoreCase = true) ||
                trimmed.startsWith("http://", ignoreCase = true)
            ) {
                fetchRemoteProfileText(trimmed)
            } else {
                Result.success(trimmed)
            }
            payloadResult.onSuccess { textPayload ->
                decodeAndSaveImportedProfile(textPayload)
            }.onFailure { err ->
                _uiMessage.value = err.message ?: "Failed to fetch profile URL"
            }
        }
    }

    fun importProfileFromUri(uri: Uri) {
        viewModelScope.launch {
            val readResult = withContext(Dispatchers.IO) {
                runCatching {
                    val maxBytes = 512 * 1024
                    appCtx.contentResolver.openInputStream(uri)?.use { stream ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val read = stream.read(buf)
                            if (read <= 0) break
                            total += read
                            if (total > maxBytes) error("Selected file is too large (max 512 KB)")
                            out.write(buf, 0, read)
                        }
                        out.toByteArray().toString(Charsets.UTF_8)
                    } ?: error("Cannot open selected file")
                }
            }
            readResult.onSuccess { fileContent ->
                decodeAndSaveImportedProfile(fileContent)
            }.onFailure { err ->
                _uiMessage.value = err.message ?: "Could not read profile file"
            }
        }
    }

    private suspend fun fetchRemoteProfileText(url: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val client = SharedHttpClient.forTimeout(connectMs = 10_000L, readMs = 15_000L)
            val req = Request.Builder().url(url).get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("Empty response body")
                val maxBytes = 512 * 1024L
                val source = body.source()
                if (source.request(maxBytes + 1)) error("Profile response exceeds 512 KB")
                source.readString(Charsets.UTF_8)
            }
        }
    }

    private suspend fun decodeAndSaveImportedProfile(rawPayload: String) {
        val trimmed = rawPayload.trim()
        val candidate = trimmed
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("novavpn://", ignoreCase = true) || it.startsWith("{") }
            ?: trimmed
        val res = ProfileShareCodec.decodeFromText(candidate)
        res.onSuccess { prof ->
            settingsRepo.saveProfile(prof, setActive = true)
            _uiMessage.value = "Imported profile: ${prof.name}"
        }.onFailure { err ->
            _uiMessage.value = err.message ?: "Could not parse profile"
        }
    }

    fun importProfileFromQrImage(uri: Uri) {
        viewModelScope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeQrTextFromImageUri(uri)
            }
            decoded.onSuccess { qrText ->
                importProfileFromText(qrText)
            }.onFailure { err ->
                _uiMessage.value = "QR decode failed: ${err.message}"
            }
        }
    }

    suspend fun exportProfileQrBitmap(profile: VpnProfile): Pair<String, Bitmap?> =
        withContext(Dispatchers.Default) {
            val uri = ProfileShareCodec.encodeToUri(profile)
            uri to ProfileShareCodec.generateQrBitmap(uri)
        }

    // --- Geo-Resource (.dat) Management ---

    fun addGeoResourceFromUri(uri: Uri) {
        viewModelScope.launch {
            _geoActionError.value = null
            geoResourceRepo.importFromUri(uri)
                .onSuccess { item ->
                    _uiMessage.value = "Added geo-resource: ${item.name}"
                    notifyGeoChanged(item.name)
                }
                .onFailure { err ->
                    _geoActionError.value = err.message ?: "Invalid geo-resource file"
                }
        }
    }

    private fun activeProxyForDownloads(): Pair<Int?, SessionProxyAuth?> {
        val status = runtimeStatus.value
        return if (status.state == VpnState.CONNECTED && status.tunnelSocksPort in 1..65535) {
            status.tunnelSocksPort to vpnController.currentProxyAuth().takeIf { status.tunnelSocksUsesAuth }
        } else {
            null to null
        }
    }

    fun addGeoResourceFromUrl(url: String, customName: String? = null) {
        viewModelScope.launch {
            _geoActionError.value = null
            val (port, auth) = activeProxyForDownloads()
            geoResourceRepo.addFromUrl(url, customName, socksPort = port, proxyAuth = auth)
                .onSuccess { item ->
                    _uiMessage.value = "Downloaded geo-resource: ${item.name}"
                    notifyGeoChanged(item.name)
                }
                .onFailure { err ->
                    _geoActionError.value = err.message ?: "Invalid URL or download failed"
                }
        }
    }

    fun importGeoResourceFromQrImage(uri: Uri) {
        viewModelScope.launch {
            _geoActionError.value = null
            val decoded = withContext(Dispatchers.IO) {
                decodeQrTextFromImageUri(uri)
            }
            decoded.onSuccess { qrText ->
                val validUrl = GeoResourceRepository.validateUrl(qrText)
                validUrl.onSuccess { cleanUrl ->
                    val (port, auth) = activeProxyForDownloads()
                    geoResourceRepo.addFromUrl(cleanUrl, socksPort = port, proxyAuth = auth)
                        .onSuccess { item ->
                            _uiMessage.value = "Imported geo-resource from QR: ${item.name}"
                            notifyGeoChanged(item.name)
                        }
                        .onFailure { err ->
                            _geoActionError.value = err.message ?: "Failed to download QR resource"
                        }
                }.onFailure { err ->
                    _geoActionError.value = err.message ?: "QR does not contain a valid HTTP/HTTPS URL"
                }
            }.onFailure { err ->
                _geoActionError.value = "QR decode failed: ${err.message}"
            }
        }
    }

    private fun notifyGeoChanged(name: String) {
        val st = runtimeStatus.value.state
        when {
            st == VpnState.CONNECTING || st == VpnState.VALIDATING -> {
                _uiMessage.value = appCtx.getString(R.string.geo_updated_next_connect, name)
            }
            st == VpnState.CONNECTED || st == VpnState.DEGRADED -> {
                _uiMessage.value = appCtx.getString(R.string.geo_updated_next_connect, name)
            }
            else -> Unit
        }
    }

    fun refreshGeoResource(id: String) {
        if (id in _updatingGeoIds.value) return
        val prevHash = geoResourceRepo.resources.value.firstOrNull { it.id == id }?.sha256
        if (geoResourceRepo.resources.value.any { it.id == id && it.status == GeoResourceStatus.UPDATING }) return
        viewModelScope.launch {
            _updatingGeoIds.value = _updatingGeoIds.value + id
            _geoActionError.value = null
            try {
                val (port, auth) = activeProxyForDownloads()
                geoResourceRepo.updateSingleUrlResource(id, socksPort = port, proxyAuth = auth)
                    .onSuccess { item ->
                        if (item.sha256 != prevHash) {
                            notifyGeoChanged(item.name)
                        } else {
                            _uiMessage.value = "Up to date: ${item.name}"
                        }
                    }
                    .onFailure { err ->
                        _geoActionError.value = err.message ?: "Update failed"
                    }
            } finally {
                _updatingGeoIds.value = _updatingGeoIds.value - id
            }
        }
    }

    fun refreshAllGeoResources() {
        viewModelScope.launch {
            _geoActionError.value = null
            val prevHashes = geoResourceRepo.resources.value.associate { it.id to it.sha256 }
            val (port, auth) = activeProxyForDownloads()
            val summary = geoResourceRepo.updateAllUrlResources(socksPort = port, proxyAuth = auth)
            if (summary.skippedDuplicate) return@launch
            val changedCount = geoResourceRepo.resources.value.count { prevHashes[it.id] != it.sha256 }
            when {
                summary.totalUrlResources == 0 ->
                    _uiMessage.value = "No URL geo-resources to update"
                summary.failedCount == 0 -> {
                    if (changedCount > 0) {
                        notifyGeoChanged("$changedCount geo-resource(s)")
                    } else {
                        _uiMessage.value = "All geo-resources are up to date"
                    }
                }
                else -> {
                    _geoActionError.value = "Updated ${summary.updatedCount}, failed ${summary.failedCount} (previous healthy files preserved)"
                    if (changedCount > 0) {
                        notifyGeoChanged("$changedCount geo-resource(s)")
                    }
                }
            }
        }
    }

    fun deleteGeoResource(id: String) {
        if (id in _deletingGeoIds.value) return
        viewModelScope.launch {
            _deletingGeoIds.value = _deletingGeoIds.value + id
            _geoActionError.value = null
            try {
                geoResourceRepo.deleteResource(id)
                val st = runtimeStatus.value.state
                if (st != VpnState.CONNECTING && st != VpnState.VALIDATING && st != VpnState.CONNECTED) {
                    reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
                } else {
                    _uiMessage.value = appCtx.getString(R.string.geo_updated_next_connect, id)
                }
            } finally {
                _deletingGeoIds.value = _deletingGeoIds.value - id
            }
        }
    }

    fun installExtensionPlugin(plugin: ExtensionPlugin) {
        viewModelScope.launch {
            if (plugin.id in _installingExtensionIds.value) return@launch
            _geoActionError.value = null
            _installingExtensionIds.value = _installingExtensionIds.value + plugin.id
            try {
                val (port, auth) = activeProxyForDownloads()
                val candidateUrls = listOf(plugin.downloadUrl) + plugin.mirrorUrls
                geoResourceRepo.addFromUrlWithMirrors(
                    urls = candidateUrls,
                    customName = plugin.fileName,
                    socksPort = port,
                    proxyAuth = auth
                )
                    .onSuccess { item ->
                        _uiMessage.value = appCtx.getString(R.string.ext_install_success, item.name)
                        reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
                    }
                    .onFailure { err ->
                        val msg = err.message ?: appCtx.getString(R.string.ext_install_failed)
                        _geoActionError.value = msg
                        _uiMessage.value = msg
                    }
            } finally {
                _installingExtensionIds.value = _installingExtensionIds.value - plugin.id
            }
        }
    }

    fun installCustomExtensionUrl(rawUrl: String) {
        if (_isInstallingCustomExtension.value) return
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            val msg = appCtx.getString(R.string.ext_custom_url_https_only)
            _geoActionError.value = msg
            _uiMessage.value = msg
            return
        }
        viewModelScope.launch {
            _isInstallingCustomExtension.value = true
            _geoActionError.value = null
            try {
                val (port, auth) = activeProxyForDownloads()
                geoResourceRepo.addFromUrl(trimmed, socksPort = port, proxyAuth = auth)
                    .onSuccess { item ->
                        _uiMessage.value = appCtx.getString(R.string.ext_install_success, item.name)
                        reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
                    }
                    .onFailure { err ->
                        val msg = err.message ?: appCtx.getString(R.string.ext_install_failed)
                        _geoActionError.value = msg
                        _uiMessage.value = msg
                    }
            } finally {
                _isInstallingCustomExtension.value = false
            }
        }
    }

    fun refreshExtensionsCatalog() {
        if (_isRefreshingExtensionsCatalog.value) return
        viewModelScope.launch {
            _isRefreshingExtensionsCatalog.value = true
            try {
                val (port, auth) = activeProxyForDownloads()
                val existingFiles = ExtensionCatalog.plugins
                    .map { it.fileName.lowercase(Locale.US) }
                    .toSet()
                geoResourceRepo.fetchChocolate4uSrsCatalog(
                    socksPort = port,
                    proxyAuth = auth,
                    forceRefresh = true
                )
                    .onSuccess { fetched ->
                        val extra = fetched.filterNot { it.fileName.lowercase(Locale.US) in existingFiles }
                        _discoveredExtensions.value = extra
                        _uiMessage.value = appCtx.getString(R.string.ext_catalog_refreshed, fetched.size)
                    }
                    .onFailure { err ->
                        LogRepository.w(
                            "GeoResources",
                            "Catalog refresh unavailable (${err.message}); silently using built-in/cached catalog"
                        )
                        val fallback = geoResourceRepo.loadCachedChocolate4uSrsCatalog(allowExpired = true)
                        if (fallback.isNotEmpty()) {
                            _discoveredExtensions.value = fallback.filterNot {
                                it.fileName.lowercase(Locale.US) in existingFiles
                            }
                        }
                    }
            } finally {
                _isRefreshingExtensionsCatalog.value = false
            }
        }
    }

    fun installRecommendedExtensions(plugins: List<ExtensionPlugin>) {
        if (plugins.isEmpty() || _isInstallingRecommendedPack.value) return
        viewModelScope.launch {
            _isInstallingRecommendedPack.value = true
            _geoActionError.value = null
            val pendingIds = plugins.map { it.id }
            _installingExtensionIds.value = _installingExtensionIds.value + pendingIds
            var installedCount = 0
            var failedCount = 0
            try {
                val (port, auth) = activeProxyForDownloads()
                for (plugin in plugins) {
                    try {
                        val candidateUrls = listOf(plugin.downloadUrl) + plugin.mirrorUrls
                        val res = geoResourceRepo.addFromUrlWithMirrors(
                            urls = candidateUrls,
                            customName = plugin.fileName,
                            socksPort = port,
                            proxyAuth = auth
                        )
                        if (res.isSuccess) {
                            installedCount++
                        } else {
                            failedCount++
                        }
                    } finally {
                        _installingExtensionIds.value = _installingExtensionIds.value - plugin.id
                    }
                }
                if (installedCount > 0) {
                    reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
                }
                _uiMessage.value = if (failedCount == 0) {
                    appCtx.getString(R.string.ext_pack_done, installedCount)
                } else {
                    appCtx.getString(R.string.ext_pack_partial, installedCount, failedCount)
                }
            } finally {
                _installingExtensionIds.value = _installingExtensionIds.value - pendingIds.toSet()
                _isInstallingRecommendedPack.value = false
            }
        }
    }

    fun applySuggestedIranGeoRules() {
        viewModelScope.launch {
            val current = settingsRepo.getActiveProfile()
            val updated = GeoResourceRepository.applyIranDatSuggestionToProfile(current)
            if (updated != current) {
                settingsRepo.saveProfile(updated, setActive = true)
                _uiMessage.value = "Updated ${updated.name} rules for iran.dat (geosite:other, geosite:ir, geosite:ads)"
                reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
            }
        }
    }

    fun toggleGeoRuleExclusion(rawRule: String) {
        val key = GeoRulePolicy.normalizeRuleKey(rawRule)
        if (key.isBlank()) return
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                val next = s.excludedGeoRules.toMutableSet()
                val existing = next.firstOrNull { GeoRulePolicy.isRuleExcluded(key, setOf(it)) }
                if (existing != null) {
                    next.remove(existing)
                } else {
                    next.add(key)
                }
                s.copy(excludedGeoRules = next)
            }
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
        }
    }

    fun excludeGeoRule(rawRule: String) {
        val key = GeoRulePolicy.extractHostFromRule(rawRule).ifBlank { GeoRulePolicy.normalizeRuleKey(rawRule) }
        if (key.isBlank()) return
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                val next = s.excludedGeoRules.toMutableSet()
                next.add(key)
                s.copy(excludedGeoRules = next)
            }
            _uiMessage.value = appCtx.getString(R.string.diag_domain_tester_excluded_toast, key)
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
            val currentTest = _domainTestResult.value
            if (currentTest != null && GeoRulePolicy.matchesDomain(currentTest.queryDomain, key)) {
                runDomainTest(currentTest.queryDomain)
            }
        }
    }

    fun setDisableAllGeoDirectRules(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(disableAllGeoDirectRules = enabled) }
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
        }
    }

    fun setUseFullIranDatDirectList(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(useFullIranDatDirectList = enabled) }
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
        }
    }

    fun setApplyGeoDirectOnChainedRoutes(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(applyGeoDirectOnChainedRoutes = enabled) }
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
        }
    }

    fun setDebugConnections(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(debugConnections = enabled) }
            reconnectIfActive(forceFreshTunRebuild = false, useFreshScan = false)
        }
    }

    fun runDomainTest(rawQuery: String) {
        val trimmed = rawQuery.trim()
        if (trimmed.isBlank()) return
        domainTestJob?.cancel()
        domainTestJob = viewModelScope.launch {
            _domainTestRunning.value = true
            try {
                val status = runtimeStatus.value
                val prof = if (status.isFirefoxSession && status.state != VpnState.DISCONNECTED) {
                    firefoxSettings.value.toTransientProfile()
                } else {
                    settingsRepo.getActiveProfile()
                }
                val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
                val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
                val effectiveRoute = if (isConnected) status.activeRoute else prof.routeChain
                val port = if (isConnected) status.tunnelSocksPort.takeIf { it in 1..65535 } else null
                val auth = if (isConnected && status.tunnelSocksUsesAuth) vpnController.currentProxyAuth() else null
                val isFa = resolveLanguageCode(currentSettings.language).startsWith("fa")
                val result = diagnosticsEngine.testDomain(
                    rawQuery = trimmed,
                    profile = prof,
                    appSettings = currentSettings,
                    effectiveRoute = effectiveRoute,
                    geoRepo = geoResourceRepo,
                    socksPort = port,
                    auth = auth,
                    vpnConnected = isConnected,
                    isFa = isFa
                )
                _domainTestResult.value = result
            } finally {
                _domainTestRunning.value = false
            }
        }
    }

    private fun decodeQrTextFromImageUri(uri: Uri): Result<String> = runCatching {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appCtx.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        } ?: error("Cannot open image")

        val maxDim = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        var sampleSize = 1
        while (maxDim / sampleSize > 1024) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = appCtx.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: error("Could not decode image")

        try {
            ProfileShareCodec.decodeQrFromBitmap(bmp).getOrThrow()
        } finally {
            bmp.recycle()
        }
    }

    private fun activeLanguageCode(): String {
        val currentSettings = loadedSettings.value ?: settings.value
        return resolveLanguageCode(currentSettings.language)
    }

    fun runDiagnostics() {
        diagnosticsJob?.cancel()
        diagnosticsJob = viewModelScope.launch {
            val prev = _diagnosticReport.value
            _diagnosticReport.value = DiagnosticReport(
                running = true,
                safeFixAppliedNote = null,
                speedTestResult = prev.speedTestResult,
                speedTestRunning = prev.speedTestRunning,
                speedTestProgress = prev.speedTestProgress,
                speedTestError = prev.speedTestError
            )
            val status = runtimeStatus.value
            val prof = if (status.isFirefoxSession && status.state != VpnState.DISCONNECTED) {
                firefoxSettings.value.toTransientProfile()
            } else {
                settingsRepo.getActiveProfile()
            }
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            val port = if (isConnected) status.tunnelSocksPort.takeIf { it in 1..65535 } else null
            val auth = if (isConnected && status.tunnelSocksUsesAuth) vpnController.currentProxyAuth() else null
            val report = diagnosticsEngine.runFullDiagnostics(
                context = appCtx,
                profile = prof,
                appSettings = currentSettings,
                runtimeStatus = status,
                geoRepo = geoResourceRepo,
                socksPort = port,
                auth = auth,
                vpnConnected = isConnected,
                languageCode = resolveLanguageCode(currentSettings.language),
                onProgress = { partial ->
                    _diagnosticReport.value = partial.copy(
                        speedTestResult = _diagnosticReport.value.speedTestResult,
                        speedTestRunning = _diagnosticReport.value.speedTestRunning,
                        speedTestProgress = _diagnosticReport.value.speedTestProgress,
                        speedTestError = _diagnosticReport.value.speedTestError
                    )
                }
            )
            _diagnosticReport.value = report.copy(
                speedTestResult = _diagnosticReport.value.speedTestResult,
                speedTestRunning = _diagnosticReport.value.speedTestRunning,
                speedTestProgress = _diagnosticReport.value.speedTestProgress,
                speedTestError = _diagnosticReport.value.speedTestError
            )
        }
    }

    fun rerunFailedDiagnostics() {
        val prev = _diagnosticReport.value
        val failedIds = prev.checks
            .filter { it.status == DiagnosticCheckStatus.FAIL || it.status == DiagnosticCheckStatus.WARNING }
            .map { it.id }
            .toSet()
        if (failedIds.isEmpty()) {
            runDiagnostics()
            return
        }
        diagnosticsJob?.cancel()
        diagnosticsJob = viewModelScope.launch {
            _diagnosticReport.value = prev.copy(
                running = true,
                cancelled = false,
                safeFixAppliedNote = null
            )
            val status = runtimeStatus.value
            val prof = if (status.isFirefoxSession && status.state != VpnState.DISCONNECTED) {
                firefoxSettings.value.toTransientProfile()
            } else {
                settingsRepo.getActiveProfile()
            }
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            val port = if (isConnected) status.tunnelSocksPort.takeIf { it in 1..65535 } else null
            val auth = if (isConnected && status.tunnelSocksUsesAuth) vpnController.currentProxyAuth() else null
            val report = diagnosticsEngine.runFullDiagnostics(
                context = appCtx,
                profile = prof,
                appSettings = currentSettings,
                runtimeStatus = status,
                geoRepo = geoResourceRepo,
                socksPort = port,
                auth = auth,
                vpnConnected = isConnected,
                languageCode = resolveLanguageCode(currentSettings.language),
                failedOnlyIds = failedIds,
                previousReport = prev,
                onProgress = { partial ->
                    _diagnosticReport.value = partial.copy(
                        speedTestResult = _diagnosticReport.value.speedTestResult,
                        speedTestRunning = _diagnosticReport.value.speedTestRunning,
                        speedTestProgress = _diagnosticReport.value.speedTestProgress,
                        speedTestError = _diagnosticReport.value.speedTestError
                    )
                }
            )
            _diagnosticReport.value = report.copy(
                speedTestResult = _diagnosticReport.value.speedTestResult,
                speedTestRunning = _diagnosticReport.value.speedTestRunning,
                speedTestProgress = _diagnosticReport.value.speedTestProgress,
                speedTestError = _diagnosticReport.value.speedTestError
            )
        }
    }

    fun cancelDiagnostics() {
        diagnosticsEngine.cancelActiveDiagnostics()
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        _diagnosticReport.value = _diagnosticReport.value.copy(
            running = false,
            cancelled = true
        )
    }

    fun runSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = viewModelScope.launch {
            val prev = _diagnosticReport.value
            _diagnosticReport.value = prev.copy(
                speedTestRunning = true,
                speedTestProgress = 0f,
                speedTestResult = null,
                speedTestError = null
            )
            val status = runtimeStatus.value
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            val fxPort = if (status.isFirefoxSession || RouteChain.isFirefoxRoute(status.activeRoute)) {
                app.novavpn.core.firefox.Fx.session?.let { sess ->
                    app.novavpn.core.firefox.FirefoxCore.parseUpstreamPort(sess.listenAddress)
                }
            } else {
                null
            }
            val (port, auth) = resolveSpeedTestTunnelProxy(status, vpnController.currentProxyAuth(), firefoxProxyPort = fxPort)
            LogRepository.i(
                "SpeedTest",
                "start route=${status.activeRoute.name} connected=$isConnected port=${port ?: 0} usesAuth=${auth != null}"
            )
            val result = diagnosticsEngine.runSpeedAndBufferbloatTest(
                socksPort = port,
                auth = auth,
                vpnConnected = isConnected,
                baselineLatencyMs = null,
                languageCode = activeLanguageCode(),
                route = status.activeRoute.name,
                onProgress = { pct ->
                    _diagnosticReport.value = _diagnosticReport.value.copy(speedTestProgress = pct)
                }
            )
            result.onSuccess { speed ->
                _diagnosticReport.value = _diagnosticReport.value.copy(
                    speedTestRunning = false,
                    speedTestProgress = 1f,
                    speedTestResult = speed,
                    speedTestError = speed.errorMessage?.takeIf { it.isNotBlank() }
                )
            }.onFailure { err ->
                val fallbackMsg = appCtx.getString(R.string.speed_test_error_fallback)
                val msg = err.message?.takeIf { it.isNotBlank() } ?: fallbackMsg
                LogRepository.w(
                    "SpeedTest",
                    "result route=${status.activeRoute.name} port=${port ?: 0} result=failed error=$msg"
                )
                _diagnosticReport.value = _diagnosticReport.value.copy(
                    speedTestRunning = false,
                    speedTestError = msg
                )
            }
        }
    }

    fun cancelSpeedTest() {
        diagnosticsEngine.cancelSpeedTest()
        speedTestJob?.cancel()
        speedTestJob = null
        _diagnosticReport.value = _diagnosticReport.value.copy(
            speedTestRunning = false,
            speedTestProgress = 0f
        )
    }

    private fun currentEngineDecisionLines(): List<String> = buildList {
        val statusDecisions = runtimeStatus.value.autoHealDecisions
        val reportDecisions = _diagnosticReport.value.autoHealDecisions
        val merged = (if (reportDecisions.isNotEmpty()) reportDecisions else statusDecisions)
        merged.forEach { d ->
            add("[${d.outcome}] ${d.reason}: ${d.stepTaken}")
        }
        val why = _diagnosticReport.value.smartAutoWhy
            ?: runtimeStatus.value.smartAutoDecisionReason
            ?: loadedSettings.value?.lastSmartAutoDecisionReason
        if (!why.isNullOrBlank()) {
            add("SmartAuto: $why")
        }
    }

    fun buildDiagnosticsReportText(): String {
        val currentStatus = runtimeStatus.value
        val lastSummary = app.novavpn.core.tun.TunnelStartOrchestrator.lastConnectSummary()
        val activeProf = activeProfile.value
        val activeMtuDesc = when {
            activeProf == null -> ""
            activeProf.mtu == VpnProfile.DEFAULT_MTU -> "default"
            else -> "profile"
        }
        val mergedReport = _diagnosticReport.value.let { current ->
            val freshSpeed = current.speedTestResult?.takeIf { sp ->
                sp.route.isBlank() ||
                    currentStatus.state == VpnState.DISCONNECTED ||
                    sp.route.equals(currentStatus.activeRoute.name, ignoreCase = true)
            }
            val withMeta = current.copy(
                smartAutoWhy = lastSummary ?: current.smartAutoWhy,
                activeMtu = current.activeMtu ?: activeProf?.mtu,
                activeMtuReason = current.activeMtuReason.ifBlank { activeMtuDesc },
                speedTestResult = freshSpeed
            )
            val withDecisions = if (withMeta.autoHealDecisions.isEmpty()) {
                withMeta.copy(autoHealDecisions = currentStatus.autoHealDecisions)
            } else {
                withMeta
            }
            if (withDecisions.lastClassifiedExitReason.isNullOrBlank()) {
                withDecisions.copy(lastClassifiedExitReason = currentStatus.lastClassifiedExitReason)
            } else {
                withDecisions
            }
        }
        val baseReport = DiagnosticsEngine.formatPlainTextReport(
            report = mergedReport,
            logLines = LogRepository.lastLines(200),
            languageCode = activeLanguageCode()
        )
        val findings = _networkFindings.value.ifEmpty { recomputeNetworkFindings() }
        val appendix = DiagnosisPlanner.formatReportAppendix(
            findings = findings,
            recentConnects = recentConnectSummaries(),
            engineDecisions = currentEngineDecisionLines()
        )
        val x1Scan = ServiceLocator.antiFilterStore.latestScan()
        val compact = app.novavpn.core.net.diag.CompactReportFormatter.formatAppendix(
            lastSessionRoute = currentStatus.activeRoute.name,
            lastSessionCarrier = currentStatus.activeProtocol.name,
            speed = null,
            scanResult = x1Scan,
            timestampMs = System.currentTimeMillis()
        )
        val processKills = runCatching {
            app.novavpn.core.ProcessExitTracker.formatReportSummary(appCtx)
        }.getOrDefault("")
        return buildString {
            append(baseReport)
            if (processKills.isNotBlank()) {
                append("\n\nprocess_kills=")
                append(processKills)
            }
            if (appendix.isNotBlank()) {
                append("\n\n")
                append(appendix)
            }
            if (compact.isNotBlank()) {
                append("\n\n")
                append(compact)
            }
        }
    }

    fun reconfigureFixedRelayIfActive() {
        vpnController.reconfigureFixedRelayIfActive()
    }

    fun testLanShareReachability(onResult: (String) -> Unit) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val st = runtimeStatus.value
            val port = st.fixedRelayPort.takeIf { it in 1..65535 } ?: st.socksPort
            val active = st.state == VpnState.CONNECTED || st.state == VpnState.DEGRADED
            if (!active || !st.lanShareActive || port !in 1..65535) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    onResult(appCtx.getString(R.string.settings_lan_test_not_running))
                }
                return@launch
            }
            val addrs = LanShareHelper.addresses()
            if (addrs.isEmpty()) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    onResult(appCtx.getString(R.string.settings_lan_test_no_addr))
                }
                return@launch
            }
            val results = LanShareHelper.testReachability(port = port, targets = addrs)
            val okList = results.filter { it.second }.map { "${it.first.ip}:$port" }
            val failList = results.filterNot { it.second }.map { "${it.first.ip}:$port" }
            val msg = if (okList.isNotEmpty()) {
                appCtx.getString(R.string.settings_lan_test_ok, okList.joinToString(", "))
            } else {
                appCtx.getString(R.string.settings_lan_test_fail, failList.joinToString(", "))
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                onResult(msg)
            }
        }
    }

    private fun currentAntiFilterScope(): app.novavpn.core.antifilter.AntiFilterScopeKey {
        val currentSettings = loadedSettings.value ?: settings.value
        val opKey = ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
        val simSubId = NetworkProfiler.readActiveDataSimSubId(appCtx)
        val transport = NetworkProfiler.readActiveTransportLabel(appCtx)
        return app.novavpn.core.antifilter.AntiFilterScopeKey.from(opKey, simSubId, transport)
    }

    fun runAntiFilterScanAndFix() {
        antiFilterJob?.cancel()
        antiFilterJob = viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val prof = activeProfile.value ?: settingsRepo.getActiveProfile()
            val status = runtimeStatus.value
            val scope = currentAntiFilterScope()
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            val userSnis = buildList {
                if (prof.masqueSni.isNotBlank()) add(prof.masqueSni)
                prof.masqueSniList.split(',', '\n', ' ').forEach { s ->
                    if (s.isNotBlank()) add(s.trim())
                }
                addAll(currentSettings.sniFallbackList)
            }.distinct()

            _antiFilterUiState.value = app.novavpn.ui.settings.AntiFilterUiState(
                running = true,
                stage = app.novavpn.core.antifilter.AntiFilterStage.GATEWAY_RACE
            )

            try {
                var finalScan: app.novavpn.core.antifilter.AntiFilterScanResult? = null
                ServiceLocator.antiFilterScanner.scanStream(
                    scope = scope,
                    userSnis = userSnis,
                    existingProfile = networkProfile.value,
                    tunnelSocksHost = if (isConnected) "127.0.0.1" else null,
                    tunnelSocksPort = if (isConnected) status.tunnelSocksPort.takeIf { it in 1..65535 } else null
                ).collect { progress ->
                    if (progress.partialResult != null) {
                        finalScan = progress.partialResult
                    }
                    _antiFilterUiState.value = _antiFilterUiState.value.copy(
                        running = progress.stage != app.novavpn.core.antifilter.AntiFilterStage.COMPLETE &&
                            progress.stage != app.novavpn.core.antifilter.AntiFilterStage.CANCELLED,
                        stage = progress.stage,
                        progressDetail = progress.detail,
                        lastScan = finalScan ?: _antiFilterUiState.value.lastScan
                    )
                }

                val scan = finalScan ?: run {
                    _antiFilterUiState.value = _antiFilterUiState.value.copy(running = false)
                    return@launch
                }
                ServiceLocator.antiFilterStore.setLatestScanResult(scan)

                _antiFilterUiState.value = _antiFilterUiState.value.copy(
                    running = true,
                    stage = app.novavpn.core.antifilter.AntiFilterStage.DIAGNOSING
                )
                val remedies = app.novavpn.core.antifilter.AntiFilterDiagnosis.diagnoseRemedies(
                    scan = scan,
                    ctx = app.novavpn.core.antifilter.RemedyContext(
                        hasCountry = hasSelectedExitCountry(),
                        currentGateway = prof.customEndpoint,
                        currentSni = prof.masqueSni,
                        currentMtu = prof.mtu,
                        torBridgesConfigured = prof.torUseBridges && prof.torBridges.isNotEmpty(),
                        lastHandshakeViaCountry = loadedSettings.value?.learnedMasqueCombos?.get(scope.operatorKey)?.lastHandshakeVia.orEmpty(),
                        h2Suspicious = LearnedComboPolicy.isH2Suspicious(scope.operatorKey, System.currentTimeMillis())
                    )
                )
                val topRemedy = remedies.firstOrNull()
                if (topRemedy != null) {
                    antiFilterSavedBackupProfile = prof
                    ServiceLocator.antiFilterStore.recordOutcome(scope, topRemedy, worked = true)
                }
                _antiFilterUiState.value = app.novavpn.ui.settings.AntiFilterUiState(
                    running = false,
                    stage = app.novavpn.core.antifilter.AntiFilterStage.COMPLETE,
                    lastScan = scan,
                    recommendedRemedies = remedies,
                    pendingTemporaryRemedy = topRemedy,
                    savedApplied = false
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                _antiFilterUiState.value = _antiFilterUiState.value.copy(
                    running = false,
                    stage = app.novavpn.core.antifilter.AntiFilterStage.CANCELLED
                )
                throw ce
            }
        }
    }

    fun cancelAntiFilterScan() {
        antiFilterJob?.cancel()
        antiFilterJob = null
        _antiFilterUiState.value = _antiFilterUiState.value.copy(
            running = false,
            stage = app.novavpn.core.antifilter.AntiFilterStage.CANCELLED
        )
    }

    fun saveAntiFilterRemedy() {
        val remedy = _antiFilterUiState.value.pendingTemporaryRemedy ?: return
        viewModelScope.launch {
            val current = activeProfile.value ?: settingsRepo.getActiveProfile()
            val updated = when (remedy.kind) {
                app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON -> current.copy(masqueOverH2 = true)
                app.novavpn.core.antifilter.RemedyKind.SWITCH_GATEWAY -> remedy.params["endpoint"]?.let { current.copy(customEndpoint = it) } ?: current
                app.novavpn.core.antifilter.RemedyKind.SWITCH_SNI -> remedy.params["sni"]?.let { current.copy(masqueSni = it) } ?: current
                app.novavpn.core.antifilter.RemedyKind.USE_IN_TUNNEL_DNS -> current.copy(dnsMode = DnsMode.PLAIN, customDnsPrimary = "1.1.1.1")
                app.novavpn.core.antifilter.RemedyKind.SET_MTU -> remedy.params["mtu"]?.toIntOrNull()?.let { current.copy(mtu = it) } ?: current
                app.novavpn.core.antifilter.RemedyKind.DISABLE_IPV6 -> current.copy(ipv6Enabled = false)
                app.novavpn.core.antifilter.RemedyKind.PREFER_H2_V6 -> current.copy(ipv6Enabled = true)
                else -> current
            }
            settingsRepo.saveProfile(updated)
            antiFilterSavedBackupProfile = current
            _antiFilterUiState.value = _antiFilterUiState.value.copy(savedApplied = true)
            postMessage(appCtx.getString(R.string.antifilter_saved_msg))
        }
    }

    fun revertAntiFilterRemedy() {
        val backup = antiFilterSavedBackupProfile
        viewModelScope.launch {
            if (backup != null) {
                settingsRepo.saveProfile(backup)
            }
            _antiFilterUiState.value = _antiFilterUiState.value.copy(
                pendingTemporaryRemedy = null,
                savedApplied = false
            )
            postMessage(appCtx.getString(R.string.antifilter_reverted_msg))
        }
    }

    fun forgetAntiFilterStore() {
        viewModelScope.launch {
            ServiceLocator.antiFilterStore.forget()
            antiFilterSavedBackupProfile = null
            _antiFilterUiState.value = app.novavpn.ui.settings.AntiFilterUiState()
            postMessage(appCtx.getString(R.string.antifilter_forgotten_msg))
        }
    }

    fun runUnifiedDiagnostics() {
        unifiedAutoFixJob?.cancel()
        unifiedDiagJob?.cancel()
        diagnosticsEngine.cancelActiveDiagnostics()
        unifiedDiagJob = viewModelScope.launch {
            val prevLastRun = _unifiedDiagState.value.lastRunTimestampMs
                ?: app.novavpn.core.net.diag.UnifiedDiagnosticsStore.lastRunTimestampMs(appCtx)
            val status = runtimeStatus.value
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val prof = if (status.isFirefoxSession && status.state != VpnState.DISCONNECTED) {
                firefoxSettings.value.toTransientProfile()
            } else {
                settingsRepo.getActiveProfile()
            }
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            val fxPort = if (status.isFirefoxSession || RouteChain.isFirefoxRoute(status.activeRoute)) {
                Fx.session?.let { app.novavpn.core.firefox.FirefoxCore.parseUpstreamPort(it.listenAddress) }
            } else null
            val (tunnelPort, tunnelAuth) = resolveSpeedTestTunnelProxy(status, vpnController.currentProxyAuth(), firefoxProxyPort = fxPort)
            val scope = currentAntiFilterScope()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            // R4/R7: Silently reset scoped network knowledge (marks, last_good, gateway cache, prior overrides)
            // for this network key only so diagnostics always starts neutral from zero without touching profiles/settings.
            resetNetworkKnowledgeForKey(opKey, reason = "diag_reset")
            val sni = MasqueFallbackLadder.normalizeSniToken(prof.masqueSni)
            val scanRef = java.util.concurrent.atomic.AtomicReference<app.novavpn.core.antifilter.AntiFilterScanResult?>(null)
            val partialScanRef = java.util.concurrent.atomic.AtomicReference<app.novavpn.core.antifilter.AntiFilterScanResult?>(null)
            val netProfRef = java.util.concurrent.atomic.AtomicReference<NetworkProfile?>(networkProfile.value)
            val operatorIdNow = withContext(Dispatchers.IO) {
                OperatorDetector.detect(appCtx, currentSettings.manualOperatorOverride).operatorId
            }
            val transportNow = NetworkProfiler.readActiveTransportLabel(appCtx)
            val verifiedScopeNow = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.buildScopeKey(
                operatorId = operatorIdNow,
                transportType = transportNow
            )
            val savedVerifiedNow = app.novavpn.core.net.diag.VerifiedNetworkProfileStore.loadValid(appCtx, verifiedScopeNow)
            val operatorLabelFaNow = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.operatorLabelFa(operatorIdNow)
            val initialSlowNet = app.novavpn.core.net.diag.DiagnosticsPlaybook.isVerySlowNetwork(networkProfile.value)
            val timeoutMult = if (initialSlowNet) 2L else 1L
            val diagScanTimeoutMs = 10_000L * timeoutMult
            val playbookPlanRef = java.util.concurrent.atomic.AtomicReference<app.novavpn.core.net.diag.PlaybookPlan?>(null)

            fun synthesizeScanFromProfile(): app.novavpn.core.antifilter.AntiFilterScanResult? {
                val p = networkProfile.value ?: return null
                return app.novavpn.core.antifilter.AntiFilterScanResult(
                    scope = scope,
                    scannedAtMs = p.atMs,
                    durationMs = 0L,
                    viaTunnel = isConnected,
                    quicReachable = p.quicReachable,
                    h3StunOpenerOk = p.h3StunOpenerOk,
                    dns = app.novavpn.core.antifilter.DnsScanSummary(
                        poisoned = p.dnsPoisoned,
                        dohReachable = p.dohReachable,
                        dotReachable = p.dotReachable,
                        directUdpDnsOk = p.udpScore >= 1
                    ),
                    probedMtu = p.probedMtu,
                    ipv4Works = p.tcp443,
                    ipv6Working = p.ipv6Working,
                    h2V6Works = p.h2V6Reachable == true,
                    tcp443CfBlocked = !p.tcp443,
                    notes = listOf("synthesized_from_network_profile")
                )
            }

            fun buildScanOutcome(
                rawScan: app.novavpn.core.antifilter.AntiFilterScanResult?,
                isPartial: Boolean
            ): app.novavpn.core.net.diag.UnifiedDiagStepOutcome {
                val baseScan = rawScan ?: synthesizeScanFromProfile()
                val v6VerifiedNow = (netProfRef.get() ?: networkProfile.value)?.h2V6Reachable == true
                // W2: Filter out unverified IPv6 gateways so reports never suggest bad v6 endpoints
                val scan = baseScan?.copy(
                    gateways = baseScan.gateways.filter { !it.isIpv6 || v6VerifiedNow },
                    h2V6Works = v6VerifiedNow
                )
                if (scan != null) {
                    scanRef.set(scan)
                    if (!isPartial) {
                        ServiceLocator.antiFilterStore.setLatestScanResult(scan)
                    }
                }
                val learnedComboNow = currentSettings.learnedMasqueCombos[opKey]
                val remedies = if (scan != null) {
                    app.novavpn.core.antifilter.AntiFilterDiagnosis.diagnoseRemedies(
                        scan = scan,
                        ctx = app.novavpn.core.antifilter.RemedyContext(
                            hasCountry = hasSelectedExitCountry(),
                            currentGateway = prof.customEndpoint,
                            currentSni = prof.masqueSni,
                            currentMtu = prof.mtu,
                            torBridgesConfigured = prof.torUseBridges && prof.torBridges.isNotEmpty(),
                            lastHandshakeViaCountry = learnedComboNow?.lastHandshakeVia.orEmpty(),
                            h2Suspicious = LearnedComboPolicy.isH2Suspicious(opKey, System.currentTimeMillis()) || initialSlowNet
                        )
                    )
                } else emptyList()
                latestUnifiedRemedies = remedies
                val findings = remedies.mapIndexed { idx, r ->
                    unifiedFindingFromRemedy(idx, r)
                }
                val stepStatus = when {
                    isPartial || scan == null -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.INCOMPLETE
                    remedies.any {
                        it.cause == app.novavpn.core.antifilter.AntiFilterCause.TCP443_CF_BLOCKED ||
                            it.cause == app.novavpn.core.antifilter.AntiFilterCause.GATEWAY_FILTERED
                    } -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                    remedies.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                    else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                }
                val bestGwEntry = scan?.gateways?.firstOrNull()
                val bestGw = bestGwEntry?.let { "${it.endpoint} (${it.rttMs}ms)" } ?: "یافت نشد"
                val learnedH3Sni = learnedComboNow?.takeIf { !it.masqueOverH2 && it.sni.isNotBlank() }?.sni
                val plainH3FailedNow = app.novavpn.core.net.diag.DiagnosticsPlaybook.computeRealH3Dataplane(
                    learnedComboNow,
                    System.currentTimeMillis()
                ) == app.novavpn.core.net.H3DataplaneState.FAIL
                val viaCcNow = app.novavpn.core.net.diag.DiagnosticsPlaybook.resolveViaCountry(
                    prof.effectiveExitCountry,
                    learnedComboNow
                )
                val quicIsOpen = scan?.quicReachable == true || networkProfile.value?.quicReachable == true
                val learnedViaTag = if (plainH3FailedNow || operatorIdNow == OperatorId.MCI) {
                    "H3+via:$viaCcNow"
                } else {
                    learnedComboNow?.lastHandshakeVia?.takeIf { it.isNotBlank() }?.let { "H3+via:$it" } ?: "H3"
                }
                val throttledCount = scan?.throttledSnis?.size ?: 0
                val bestSniObj = scan?.bestSni
                val bestSniStr = when {
                    bestSniObj != null && quicIsOpen && (plainH3FailedNow || operatorIdNow == OperatorId.MCI) ->
                        "${bestSniObj.sni} [$learnedViaTag] (${bestSniObj.uploadKbps.toInt()}KB/s)"
                    bestSniObj != null -> "${bestSniObj.sni} (${bestSniObj.uploadKbps.toInt()}KB/s)"
                    scan?.gateways?.isNotEmpty() == true && quicIsOpen && learnedH3Sni != null ->
                        "$learnedH3Sni [$learnedViaTag]"
                    scan?.gateways?.isNotEmpty() == true && quicIsOpen ->
                        "دروازه IPv4 سالم؛ H2 کند/محدود است"
                    throttledCount > 0 ->
                        "$throttledCount SNI وصل شد ولی H2 محدود (throttled) است"
                    else -> "هیچ SNI جواب نداد"
                }
                val reportBestSni = when {
                    bestSniObj != null && quicIsOpen && (plainH3FailedNow || operatorIdNow == OperatorId.MCI) ->
                        "${bestSniObj.sni}[$learnedViaTag]"
                    bestSniObj != null -> bestSniObj.sni
                    quicIsOpen && learnedH3Sni != null -> "$learnedH3Sni[$learnedViaTag]"
                    else -> "none"
                }
                val detail = if (isPartial) {
                    "ناتمام (داده جزئی) · دروازه: $bestGw · SNI: $bestSniStr"
                } else {
                    "دروازه: $bestGw · SNI: $bestSniStr"
                }
                return app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                    status = stepStatus,
                    detail = detail,
                    findings = findings,
                    reportSection = "[scan]\npartial=$isPartial best_gw=${bestGwEntry?.endpoint ?: "none"} best_sni=$reportBestSni quic=$quicIsOpen h2_throttled=$throttledCount v6_verified=$v6VerifiedNow remedies=${remedies.size}"
                )
            }

            val runner = app.novavpn.core.net.diag.UnifiedDiagnosticsRunner(
                totalBudgetMs = app.novavpn.core.net.diag.UnifiedDiagnosticsRunner.DEFAULT_TOTAL_BUDGET_MS * timeoutMult,
                stepTimeoutMs = app.novavpn.core.net.diag.UnifiedDiagnosticsRunner.DEFAULT_STEP_TIMEOUT_MS * timeoutMult,
                stepTimeoutMsById = mapOf(
                    app.novavpn.core.net.diag.UnifiedDiagStepId.GATEWAY_SNI_SCAN to (diagScanTimeoutMs + 2_000L)
                )
            )

            val headerLines = buildList {
                add("mode=${if (isConnected) "tunnel" else "direct"} route=${status.activeRoute.name} operator=$opKey")
                add("auto_decisions=${currentEngineDecisionLines().joinToString(" | ").ifBlank { "none" }}")
            }

            val executors: Map<
                app.novavpn.core.net.diag.UnifiedDiagStepId,
                suspend (Long) -> app.novavpn.core.net.diag.UnifiedDiagStepOutcome
                > = mapOf(
                app.novavpn.core.net.diag.UnifiedDiagStepId.CONNECTION_PERMS to { _ ->
                    val stepChecks = setOf(
                        DiagnosticCheckId.CORE_HEALTH,
                        DiagnosticCheckId.DEVICE_VPN_PERMISSION,
                        DiagnosticCheckId.DEVICE_NOTIFICATIONS,
                        DiagnosticCheckId.DEVICE_BATTERY,
                        DiagnosticCheckId.DEVICE_ALWAYS_ON,
                        DiagnosticCheckId.TIME_SYNC,
                        DiagnosticCheckId.CAPTIVE_PORTAL
                    )
                    val rep = diagnosticsEngine.runFullDiagnostics(
                        context = appCtx,
                        profile = prof,
                        appSettings = currentSettings,
                        runtimeStatus = status,
                        geoRepo = geoResourceRepo,
                        socksPort = tunnelPort,
                        auth = tunnelAuth,
                        vpnConnected = isConnected,
                        languageCode = "fa",
                        failedOnlyIds = stepChecks
                    )
                    val relevant = rep.checks.filter { it.id in stepChecks }
                    val fails = relevant.filter { it.status == DiagnosticCheckStatus.FAIL }
                    val warns = relevant.filter { it.status == DiagnosticCheckStatus.WARNING }
                    val findings = (fails + warns).map { row ->
                        app.novavpn.core.net.diag.UnifiedDiagFinding(
                            id = "perm_${row.id.name.lowercase()}",
                            stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.CONNECTION_PERMS,
                            titleFa = row.title,
                            causeFa = row.explanation.ifBlank { row.summary },
                            evidence = "check=${row.id.name} status=${row.status.name}",
                            measuredValue = row.summary,
                            severity = if (row.status == DiagnosticCheckStatus.FAIL) {
                                app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                            } else {
                                app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                            },
                            suggestedFixFa = row.suggestedFix ?: "تنظیمات دسترسی یا سیستم را بررسی کنید."
                        )
                    }
                    val stepStatus = when {
                        fails.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                        warns.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                        else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                    }
                    val detail = when {
                        fails.isNotEmpty() -> fails.first().summary
                        warns.isNotEmpty() -> warns.first().summary
                        else -> "مجوزها، زمان دستگاه و هسته آماده است"
                    }
                    app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                        status = stepStatus,
                        detail = detail,
                        findings = findings,
                        reportSection = relevant.joinToString("\n") { "perm_${it.id.name}=${it.status.name}:${it.summary}" }
                    )
                },
                app.novavpn.core.net.diag.UnifiedDiagStepId.DNS_TLS_LOSS to { _ ->
                    val stepChecks = setOf(
                        DiagnosticCheckId.MASQUE_SNI,
                        DiagnosticCheckId.ROUTING_GEO,
                        DiagnosticCheckId.DNS_LEAK,
                        DiagnosticCheckId.IPV6_LEAK,
                        DiagnosticCheckId.MTU_PROBE
                    )
                    val rep = diagnosticsEngine.runFullDiagnostics(
                        context = appCtx,
                        profile = prof,
                        appSettings = currentSettings,
                        runtimeStatus = status,
                        geoRepo = geoResourceRepo,
                        socksPort = tunnelPort,
                        auth = tunnelAuth,
                        vpnConnected = isConnected,
                        languageCode = "fa",
                        failedOnlyIds = stepChecks
                    )
                    val relevant = rep.checks.filter { it.id in stepChecks }
                    val fails = relevant.filter { it.status == DiagnosticCheckStatus.FAIL }
                    val warns = relevant.filter { it.status == DiagnosticCheckStatus.WARNING }
                    val findings = (fails + warns).map { row ->
                        app.novavpn.core.net.diag.UnifiedDiagFinding(
                            id = "net_${row.id.name.lowercase()}",
                            stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.DNS_TLS_LOSS,
                            titleFa = row.title,
                            causeFa = row.explanation.ifBlank { row.summary },
                            evidence = "check=${row.id.name} mtu=${rep.recommendedMtu ?: prof.mtu}",
                            measuredValue = row.summary,
                            severity = if (row.status == DiagnosticCheckStatus.FAIL) {
                                app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                            } else {
                                app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                            },
                            suggestedFixFa = row.suggestedFix ?: "تنظیمات DNS یا SNI و MTU را اصلاح کنید."
                        )
                    }.toMutableList()
                    val extraDetails = mutableListOf<String>()
                    val reportLines = relevant.map { "net_${it.id.name}=${it.status.name}:${it.summary}" }.toMutableList()

                    // V5: Conditional DNS scan ONLY when DNS is poisoned, failed, or DoH+DoT blocked.
                    val cachedNet = networkProfile.value
                    val dnsCheckProblem = relevant.any {
                        it.id == DiagnosticCheckId.DNS_LEAK && it.status != DiagnosticCheckStatus.OK
                    }
                    val linkDnsPoisoned = withContext(Dispatchers.IO) {
                        runCatching {
                            val cm = appCtx.getSystemService(android.net.ConnectivityManager::class.java)
                            val net = cm?.activeNetwork
                            val dnsIps = if (net != null) cm.getLinkProperties(net)?.dnsServers.orEmpty().mapNotNull { it.hostAddress } else emptyList()
                            dnsIps.any { it.startsWith("10.10.") && app.novavpn.core.net.DnsResolverCatalog.isSpecialIp(it) }
                        }.getOrDefault(false)
                    }
                    val dohDotBlocked = cachedNet != null && !cachedNet.dohReachable && !cachedNet.dotReachable
                    if (cachedNet?.dnsPoisoned == true || linkDnsPoisoned || dnsCheckProblem || dohDotBlocked) {
                        val resolvers = app.novavpn.core.net.DnsResolverCatalog.PUBLIC_RESOLVERS
                        val sem = kotlinx.coroutines.sync.Semaphore(6)
                        val probeResults = withContext(Dispatchers.IO) {
                            kotlinx.coroutines.coroutineScope {
                                resolvers.map { (ip, label) ->
                                    async {
                                        sem.acquire()
                                        try {
                                            val udp = app.novavpn.core.net.DnsResolverCatalog.probeUdp(ip, label, timeoutMs = 1_500)
                                            if (udp.reachable) udp else app.novavpn.core.net.DnsResolverCatalog.probeTcp(ip, label, timeoutMs = 1_500)
                                        } finally {
                                            sem.release()
                                        }
                                    }
                                }.map { it.await() }
                            }
                        }
                        val bestDns = app.novavpn.core.net.DnsResolverCatalog.rankResults(probeResults, limit = 3)
                            .firstOrNull { it.reachable }
                        if (bestDns != null) {
                            val top3 = app.novavpn.core.net.DnsResolverCatalog.rankResults(probeResults, limit = 3)
                                .filter { it.reachable }.map { it.ip }
                            settingsRepo.updateSettings { cur ->
                                val nextPool = cur.dnsResolverPoolPerNetwork.toMutableMap()
                                nextPool[opKey] = app.novavpn.domain.model.CachedDnsPoolEntry(
                                    resolvers = top3,
                                    savedAtMs = System.currentTimeMillis()
                                )
                                cur.copy(dnsResolverPoolPerNetwork = nextPool)
                            }
                            val dnsLatency = bestDns.latencyMs ?: 0L
                            val dnsLine = "DNS: ${bestDns.ip} (${dnsLatency}ms) اعمال شد"
                            extraDetails += dnsLine
                            reportLines += "auto_dns=${bestDns.ip}:${dnsLatency}ms"
                            findings += app.novavpn.core.net.diag.UnifiedDiagFinding(
                                id = "auto_dns_best",
                                stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.DNS_TLS_LOSS,
                                titleFa = dnsLine,
                                causeFa = "DNS شبکه مسموم یا مسدود تشخیص داده شد.",
                                evidence = "best=${bestDns.ip} latency_ms=$dnsLatency poisoned=${cachedNet?.dnsPoisoned == true || linkDnsPoisoned}",
                                measuredValue = "${bestDns.ip} (${dnsLatency}ms)",
                                severity = app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN,
                                suggestedFixFa = "استفاده از ${bestDns.ip} به‌عنوان resolver پیشنهادی.",
                                remedy = app.novavpn.core.antifilter.Remedy(
                                    cause = if (cachedNet?.dnsPoisoned == true || linkDnsPoisoned) {
                                        app.novavpn.core.antifilter.AntiFilterCause.DNS_POISONED
                                    } else {
                                        app.novavpn.core.antifilter.AntiFilterCause.DOH_BLOCKED
                                    },
                                    kind = app.novavpn.core.antifilter.RemedyKind.USE_IN_TUNNEL_DNS,
                                    params = mapOf("dnsMode" to "PLAIN", "resolver" to bestDns.ip),
                                    evidence = dnsLine,
                                    confidence = 0.85
                                )
                            )
                        }
                    }

                    // V5: Conditional MTU search ONLY when MTU probe warned/failed OR tunnel is up with slow/degraded traffic.
                    val mtuCheckProblem = relevant.any {
                        it.id == DiagnosticCheckId.MTU_PROBE && it.status != DiagnosticCheckStatus.OK
                    }
                    val dataPlaneDegraded = isConnected && (
                        status.state == VpnState.DEGRADED ||
                            (status.pingMs != null && status.pingMs!! > 1_200)
                        )
                    if (mtuCheckProblem || dataPlaneDegraded) {
                        val cap = if (!prof.masqueOverH2 && (
                                prof.aetherProtocol == AetherProtocol.MASQUE ||
                                    prof.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                                    prof.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                                )
                        ) {
                            app.novavpn.core.net.MtuOverhead.QUIC_H3_CAP_MTU
                        } else {
                            app.novavpn.core.net.MtuOverhead.MAX_MTU
                        }
                        val baseBest = withContext(Dispatchers.IO) {
                            app.novavpn.core.net.MtuOverhead.findBestPathMtu(
                                low = app.novavpn.core.net.MtuOverhead.MIN_MTU,
                                high = cap
                            ) { candidateMtu ->
                                val payloadSize = (candidateMtu - 28).coerceAtLeast(548)
                                runCatching {
                                    val packet = ByteArray(payloadSize)
                                    java.net.DatagramSocket().use { sock ->
                                        sock.soTimeout = 1_000
                                        val addr = java.net.InetAddress.getByName("1.1.1.1")
                                        sock.send(java.net.DatagramPacket(packet, packet.size, addr, 53))
                                        true
                                    }
                                }.getOrDefault(false)
                            }
                        }
                        val suggestedMtu = app.novavpn.core.net.MtuOverhead.effectiveTunnelMtu(
                            baseMtu = baseBest,
                            protocol = prof.aetherProtocol,
                            masqueOverH2 = prof.masqueOverH2
                        ).coerceIn(app.novavpn.core.net.MtuOverhead.MIN_MTU, cap)
                        val mtuLine = "MTU: $suggestedMtu اعمال شد"
                        extraDetails += mtuLine
                        reportLines += "auto_mtu=$suggestedMtu"
                        findings += app.novavpn.core.net.diag.UnifiedDiagFinding(
                            id = "auto_mtu_best",
                            stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.DNS_TLS_LOSS,
                            titleFa = mtuLine,
                            causeFa = "احتمال افت بسته یا تاخیر در انتقال داده به‌دلیل MTU نامناسب.",
                            evidence = "suggested_mtu=$suggestedMtu cap=$cap degraded=$dataPlaneDegraded",
                            measuredValue = "$suggestedMtu",
                            severity = app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN,
                            suggestedFixFa = "تنظیم MTU روی $suggestedMtu برای این شبکه.",
                            remedy = app.novavpn.core.antifilter.Remedy(
                                cause = app.novavpn.core.antifilter.AntiFilterCause.MTU_BLACK_HOLE,
                                kind = app.novavpn.core.antifilter.RemedyKind.SET_MTU,
                                params = mapOf("mtu" to suggestedMtu.toString()),
                                evidence = mtuLine,
                                confidence = 0.8
                            )
                        )
                    }

                    val stepStatus = when {
                        fails.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                        warns.isNotEmpty() || extraDetails.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                        else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                    }
                    val baseDetail = when {
                        fails.isNotEmpty() -> fails.first().summary
                        warns.isNotEmpty() -> warns.first().summary
                        else -> "DNS و TLS و MTU در وضعیت سالم است"
                    }
                    val detail = if (extraDetails.isNotEmpty()) {
                        extraDetails.joinToString(" · ")
                    } else {
                        baseDetail
                    }
                    app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                        status = stepStatus,
                        detail = detail,
                        findings = findings,
                        reportSection = reportLines.joinToString("\n")
                    )
                },
                app.novavpn.core.net.diag.UnifiedDiagStepId.NETWORK_PROFILE to { _ ->
                    val netProfRaw = networkProfiler.profile(
                        operatorKey = opKey,
                        force = true,
                        masqueSni = sni,
                        includeExtendedDiagnostics = true
                    )
                    val learnedNow = currentSettings.learnedMasqueCombos[opKey]
                    val nowCheckMs = System.currentTimeMillis()
                    // W2: h3_dataplane computed STRICTLY from real MASQUE tunnel history (never direct QUIC probe)
                    val h3Dp = app.novavpn.core.net.diag.DiagnosticsPlaybook.computeRealH3Dataplane(learnedNow, nowCheckMs)
                    val h3ViaOk = app.novavpn.core.net.diag.DiagnosticsPlaybook.hasFreshH3ViaSuccess(learnedNow, nowCheckMs)
                    val plainH3Failed = h3Dp == app.novavpn.core.net.H3DataplaneState.FAIL
                    val netProf = netProfRaw.copy(
                        h3Dataplane = h3Dp,
                        plainH3Failed = plainH3Failed,
                        h3ViaSucceeded = h3ViaOk
                    )
                    netProfRef.set(netProf)
                    val h3Blocked = LearnedComboPolicy.isH3Blocked(
                        currentSettings.learnedMasqueCombos,
                        opKey,
                        System.currentTimeMillis()
                    )
                    val legacyFindings = recomputeNetworkFindings(
                        profile = netProf,
                        vpnProfile = prof,
                        h3AlreadyBlocked = h3Blocked
                    )
                    val findings = buildList {
                        addAll(
                            legacyFindings.filterNot { it.fixed }.map { f ->
                                app.novavpn.core.net.diag.UnifiedDiagFinding(
                                    id = "prof_${f.id}",
                                    stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.NETWORK_PROFILE,
                                    titleFa = f.titleFa,
                                    causeFa = f.causeFa,
                                    evidence = "operator=$opKey udp=${netProf.udpScore}/4 quic=${netProf.quicReachable} doh=${netProf.dohReachable}",
                                    measuredValue = "H2 port=${netProf.h2Port ?: "-"} DNS poisoned=${netProf.dnsPoisoned} IPv6=${netProf.ipv6Working}",
                                    severity = if (f.id == "dns_poisoned") {
                                        app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                                    } else if (f.severity == app.novavpn.core.net.DiagnosticSeverity.FAIL) {
                                        app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                                    } else {
                                        app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                                    },
                                    suggestedFixFa = f.actionFa,
                                    legacyFinding = f
                                )
                            }
                        )
                        if (netProf.quicReachable && netProf.plainH3Failed) {
                            val viaCc = learnedNow?.lastHandshakeVia?.takeIf { it.isNotBlank() } ?: "US"
                            add(
                                app.novavpn.core.net.diag.UnifiedDiagFinding(
                                    id = "h3_dataplane_blocked",
                                    stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.NETWORK_PROFILE,
                                    titleFa = "H3 با handshake از طریق Psiphon",
                                    causeFa = "QUIC پاسخ می‌دهد ولی دادهٔ H3 مستقیم عبور نمی‌کند؛ با handshake از طریق Psiphon کار می‌کند",
                                    evidence = "quic=true h3_dataplane=${h3Dp.name} h3_via_ok=$h3ViaOk",
                                    measuredValue = "country=$viaCc",
                                    severity = app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN,
                                    suggestedFixFa = "با زدن «اعمال»، تنظیم First handshake via ($viaCc) فعال می‌شود.",
                                    remedy = app.novavpn.core.net.diag.DiagnosticsPlaybook.buildH3DataplaneRemedy(
                                        viaCountry = viaCc,
                                        sni = "",
                                        evidence = "quic=true plain_h3=FAIL",
                                        confidence = 0.95
                                    )
                                )
                            )
                        }
                    }
                    val stepStatus = when {
                        findings.any { it.severity == app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL } ->
                            app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                        findings.isNotEmpty() -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                        else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                    }
                    val slowFlag = app.novavpn.core.net.diag.DiagnosticsPlaybook.isVerySlowNetwork(netProf)
                    val rttSuffix = if (slowFlag && netProf.rttMedianMs != null) " · شبکه کند (${netProf.rttMedianMs}ms)" else ""
                    val detail = "QUIC=${if (netProf.quicReachable) "باز" else "بسته"} · DoH=${if (netProf.dohReachable) "باز" else "بسته"} · UDP=${netProf.udpScore}/4$rttSuffix"
                    app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                        status = stepStatus,
                        detail = detail,
                        findings = findings,
                        reportSection = NetworkProfiler.formatPlainTextReport(netProf, hasCountry = hasSelectedExitCountry())
                    )
                },
                app.novavpn.core.net.diag.UnifiedDiagStepId.GATEWAY_SNI_SCAN to { _ ->
                    val userSnis = buildList {
                        if (prof.masqueSni.isNotBlank()) add(prof.masqueSni)
                        prof.masqueSniList.split(',', '\n', ' ').forEach { s ->
                            if (s.isNotBlank()) add(s.trim())
                        }
                        addAll(currentSettings.sniFallbackList)
                    }.distinct()
                    val diagScanner = app.novavpn.core.antifilter.AntiFilterScanner(
                        config = app.novavpn.core.antifilter.AntiFilterScanConfig(
                            totalTimeoutMs = diagScanTimeoutMs,
                            minUploadKbps = app.novavpn.core.antifilter.AntiFilterScanConfig.defaultMinUploadKbpsForTransport(transportNow)
                        )
                    )
                    var finalScan: app.novavpn.core.antifilter.AntiFilterScanResult? = null
                    diagScanner.scanStream(
                        scope = scope,
                        userSnis = userSnis,
                        existingProfile = networkProfile.value,
                        tunnelSocksHost = if (tunnelPort != null) "127.0.0.1" else null,
                        tunnelSocksPort = tunnelPort
                    ).collect { progress ->
                        if (progress.partialResult != null) {
                            partialScanRef.set(progress.partialResult)
                            if (progress.stage == app.novavpn.core.antifilter.AntiFilterStage.COMPLETE) {
                                finalScan = progress.partialResult
                            }
                        }
                    }
                    buildScanOutcome(finalScan ?: partialScanRef.get(), isPartial = finalScan == null)
                },
                app.novavpn.core.net.diag.UnifiedDiagStepId.SERVICE_REACHABILITY to { _ ->
                    // W2: Reachability without VPN is informational ONLY (no WARN, no blocked finding).
                    // Real reachability is verified and displayed after connecting through Nova ("از طریق Nova: X/Y باز").
                    val scan = scanRef.get()
                    val summary = app.novavpn.core.net.diag.ServiceReachabilityReport.fromScanResult(scan)
                    if (!isConnected) {
                        val infoDetail = if (summary != null) {
                            "اطلاعاتی (بدون VPN): ${summary.reachableCount}/${summary.entries.size} باز — بررسی اصلی پس از اتصال انجام می‌شود"
                        } else {
                            "اطلاعاتی (بدون VPN) — بررسی دسترسی پس از اتصال از طریق Nova انجام می‌شود"
                        }
                        val infoReport = if (summary != null) {
                            app.novavpn.core.net.diag.ServiceReachabilityReport.formatCompactLines(scan).joinToString("\n")
                        } else {
                            "[reachability]\nvia=direct\nstatus=skipped_no_vpn"
                        }
                        app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                            status = app.novavpn.core.net.diag.UnifiedDiagStepStatus.SKIPPED,
                            detail = infoDetail,
                            findings = emptyList(),
                            reportSection = infoReport
                        )
                    } else if (summary != null) {
                        val totalCount = summary.entries.size
                        val blockedNames = summary.entries.filter { !it.reachable }.joinToString("، ") { it.serviceId }
                        val findings = if (summary.blockedCount > 0) {
                            listOf(
                                app.novavpn.core.net.diag.UnifiedDiagFinding(
                                    id = "reach_blocked",
                                    stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.SERVICE_REACHABILITY,
                                    titleFa = "از طریق Nova: ${summary.reachableCount}/$totalCount باز",
                                    causeFa = "سرویس‌های مسدود: $blockedNames",
                                    evidence = "ok=${summary.reachableCount} blocked=${summary.blockedCount} via=tunnel",
                                    measuredValue = blockedNames,
                                    severity = if (summary.reachableCount == 0) {
                                        app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                                    } else {
                                        app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                                    },
                                    suggestedFixFa = "مسیر جایگزین به‌صورت خودکار بررسی می‌شود."
                                )
                            )
                        } else emptyList()
                        val st = when {
                            summary.reachableCount == 0 -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                            summary.blockedCount > 0 -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                            else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                        }
                        app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                            status = st,
                            detail = "از طریق Nova: ${summary.reachableCount}/$totalCount باز",
                            findings = findings,
                            reportSection = app.novavpn.core.net.diag.ServiceReachabilityReport.formatCompactLines(scan).joinToString("\n")
                        )
                    } else {
                        val quickTargets = app.novavpn.core.antifilter.MasquePresets.reachabilityTargets
                        val quickResults = withContext(Dispatchers.IO) {
                            coroutineScope {
                                quickTargets.map { target ->
                                    async {
                                        val t0 = System.currentTimeMillis()
                                        val ok = runCatching {
                                            val proxy = if (tunnelPort != null) {
                                                java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", tunnelPort))
                                            } else {
                                                java.net.Proxy.NO_PROXY
                                            }
                                            java.net.Socket(proxy).use { sock ->
                                                sock.connect(java.net.InetSocketAddress(target.host, 443), 2_500)
                                            }
                                            true
                                        }.getOrDefault(false)
                                        val rtt = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                                        Triple(target.id, ok, rtt)
                                    }
                                }.awaitAll()
                            }
                        }
                        val okCount = quickResults.count { it.second }
                        val blockedCount = quickResults.size - okCount
                        val st = when {
                            okCount == 0 -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
                            blockedCount > 0 -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                            else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS
                        }
                        val reachSection = buildString {
                            appendLine("[reachability]")
                            appendLine("via=tunnel")
                            appendLine("ok=$okCount blocked=$blockedCount")
                            quickResults.forEach { (id, ok, ms) ->
                                appendLine("$id=${if (ok) "OK ${ms}ms" else "BLOCKED"}")
                            }
                        }.trimEnd()
                        app.novavpn.core.net.diag.UnifiedDiagStepOutcome(
                            status = st,
                            detail = "از طریق Nova: $okCount/${quickResults.size} باز",
                            reportSection = reachSection
                        )
                    }
                }
            )

            try {
                val finalState = runner.run(
                    stepExecutors = executors,
                    viaTunnel = isConnected,
                    previousLastRunMs = prevLastRun,
                    headerLines = headerLines,
                    footerLines = buildList {
                        val recent = recentConnectSummaries()
                        if (recent.isNotEmpty()) {
                            add("[recent_connects_5]")
                            recent.forEach(::add)
                        }
                        val finalScan = scanRef.get()
                        val finalNetProf = netProfRef.get() ?: networkProfile.value
                        val prevDot = app.novavpn.core.net.diag.VerifiedNetworkProfileStore.readPreviousDotReachable(appCtx, verifiedScopeNow)
                        val dnsEval = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.evaluateDnsRemedies(finalNetProf, prevDot)
                        val momentaryThrottle = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.detectMomentaryThrottle(finalNetProf, finalScan)
                        val learnedNow = currentSettings.learnedMasqueCombos[opKey]
                        val nowFootMs = System.currentTimeMillis()
                        val plan = app.novavpn.core.net.diag.DiagnosticsPlaybook.evaluate(
                            app.novavpn.core.net.diag.PlaybookInput(
                                operatorId = operatorIdNow,
                                operatorKey = opKey,
                                networkProfile = finalNetProf,
                                scanResult = finalScan,
                                learnedCombo = learnedNow,
                                requestedExitCountry = prof.effectiveExitCountry,
                                currentGateway = prof.customEndpoint,
                                currentSni = sni,
                                currentMtu = prof.mtu,
                                isConnected = isConnected,
                                nowMs = nowFootMs
                            )
                        )
                        playbookPlanRef.set(plan)
                        val realH3 = app.novavpn.core.net.diag.DiagnosticsPlaybook.computeRealH3Dataplane(learnedNow, nowFootMs)
                        val viaOk = app.novavpn.core.net.diag.DiagnosticsPlaybook.hasFreshH3ViaSuccess(learnedNow, nowFootMs)
                        val h3Label = when {
                            realH3 == app.novavpn.core.net.H3DataplaneState.FAIL && viaOk -> "PLAIN_FAIL_VIA_OK"
                            else -> realH3.name
                        }
                        val summaryLines = plan.buildSummaryLinesFa()
                        val compact = app.novavpn.core.net.diag.CompactReportFormatter.formatAppendix(
                            lastSessionRoute = status.activeRoute.name,
                            lastSessionCarrier = status.activeProtocol.name,
                            speed = null,
                            scanResult = finalScan,
                            timestampMs = nowFootMs,
                            networkProfile = finalNetProf,
                            dotUnstable = dnsEval.dotUnstable,
                            bestDnsRemedy = dnsEval.bestRemedyFa,
                            momentaryThrottle = momentaryThrottle,
                            summaryLinesFa = summaryLines,
                            isH3Route = plan.recommendedRouteSummaryFa.contains("H3"),
                            includeReachabilitySection = false,
                            includeScanSection = false,
                            h3DataplaneLabel = h3Label
                        )
                        if (compact.isNotBlank()) add(compact)
                    },
                    timeoutFallbackExecutors = mapOf(
                        app.novavpn.core.net.diag.UnifiedDiagStepId.GATEWAY_SNI_SCAN to {
                            buildScanOutcome(partialScanRef.get(), isPartial = true)
                        }
                    ),
                    onProgress = { progressState ->
                        val prevUi = _unifiedDiagState.value
                        _unifiedDiagState.value = progressState.copy(
                            autoFixMessage = prevUi.autoFixMessage,
                            autoFixRunning = prevUi.autoFixRunning,
                            canRevert = prevUi.canRevert,
                            canSaveForNetwork = prevUi.canSaveForNetwork,
                            verifiedProfile = savedVerifiedNow ?: prevUi.verifiedProfile,
                            verifiedScopeKey = verifiedScopeNow,
                            verifiedOperatorLabelFa = operatorLabelFaNow,
                            verifyRunning = prevUi.verifyRunning,
                            verifyProgressText = prevUi.verifyProgressText,
                            verifyCandidates = prevUi.verifyCandidates,
                            verifyRecommended = prevUi.verifyRecommended,
                            verifyMessage = prevUi.verifyMessage,
                            threeLineSummaryFa = prevUi.threeLineSummaryFa,
                            momentaryThrottleDetected = prevUi.momentaryThrottleDetected,
                            slowNetworkNoticeFa = prevUi.slowNetworkNoticeFa,
                            h3LockOverrideNoticeFa = prevUi.h3LockOverrideNoticeFa,
                            postConnectReachabilityLineFa = prevUi.postConnectReachabilityLineFa,
                            appliedActionsLines = prevUi.appliedActionsLines,
                            compactReport = prevUi.compactReport
                        )
                    }
                )
                if (!finalState.cancelled) {
                    val finalScan = scanRef.get()
                    val finalNetProf = netProfRef.get() ?: networkProfile.value
                    val learnedNow = currentSettings.learnedMasqueCombos[opKey]
                    val plan = playbookPlanRef.get() ?: app.novavpn.core.net.diag.DiagnosticsPlaybook.evaluate(
                        app.novavpn.core.net.diag.PlaybookInput(
                            operatorId = operatorIdNow,
                            operatorKey = opKey,
                            networkProfile = finalNetProf,
                            scanResult = finalScan,
                            learnedCombo = learnedNow,
                            requestedExitCountry = prof.effectiveExitCountry,
                            currentGateway = prof.customEndpoint,
                            currentSni = sni,
                            currentMtu = prof.mtu,
                            isConnected = isConnected
                        )
                    )
                    if (finalNetProf != null) {
                        app.novavpn.core.net.diag.VerifiedNetworkProfileStore.savePreviousDotReachable(
                            appCtx, verifiedScopeNow, finalNetProf.dotReachable
                        )
                    }
                    val momentaryThrottle = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.detectMomentaryThrottle(finalNetProf, finalScan)
                    val summaryLines = plan.buildSummaryLinesFa()
                    val honestSummary = app.novavpn.core.net.diag.UnifiedDiagSummary(
                        mainProblemFa = plan.mainCauseTextFa(),
                        suggestedFixFa = plan.remedies.firstOrNull()?.labelFa ?: "بررسی مجدد شبکه",
                        severity = if (plan.causes.isEmpty()) app.novavpn.core.net.diag.UnifiedDiagStepStatus.PASS else app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
                    )
                    val compactReportNow = app.novavpn.core.net.diag.DiagnosticReportBuilder.buildCompactReport(
                        operatorKey = opKey,
                        lastGood = currentSettings.lastGoodConnections[
                            app.novavpn.core.tun.LastGoodConnectionPolicy.networkKey(
                                opKey,
                                NetworkProfiler.readActiveTransportLabel(appCtx),
                                prof.effectiveExitCountry
                            )
                        ],
                        appVersion = com.example.BuildConfig.VERSION_NAME,
                        aetherVersion = AetherCoreAdapter.displayVersion(),
                        nowMs = System.currentTimeMillis()
                    )
                    _unifiedDiagState.value = _unifiedDiagState.value.copy(
                        verifiedProfile = savedVerifiedNow,
                        verifiedScopeKey = verifiedScopeNow,
                        verifiedOperatorLabelFa = operatorLabelFaNow,
                        summary = honestSummary,
                        threeLineSummaryFa = summaryLines,
                        momentaryThrottleDetected = momentaryThrottle,
                        slowNetworkNoticeFa = plan.userNoticeFa,
                        compactReport = compactReportNow
                    )
                    val ts = finalState.lastRunTimestampMs ?: System.currentTimeMillis()
                    app.novavpn.core.net.diag.UnifiedDiagnosticsStore.recordRun(
                        context = appCtx,
                        timestampMs = ts,
                        summaryText = honestSummary.mainProblemFa,
                        source = "manual"
                    )
                    // W2: Automatically execute ordered Playbook remedies (knowledge base first, max 3 + Firefox)
                    // without requiring an extra "Apply" tap, unless already connected & healthy.
                    if (!isConnected && plan.remedies.isNotEmpty()) {
                        autoFixUnifiedDiagnostics(playbookPlan = plan)
                    }
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                val cur = _unifiedDiagState.value
                _unifiedDiagState.value = cur.copy(
                    running = false,
                    cancelled = true,
                    lastRunTimestampMs = prevLastRun,
                    steps = cur.steps.map { s ->
                        if (s.status == app.novavpn.core.net.diag.UnifiedDiagStepStatus.PENDING ||
                            s.status == app.novavpn.core.net.diag.UnifiedDiagStepStatus.RUNNING
                        ) {
                            s.copy(status = app.novavpn.core.net.diag.UnifiedDiagStepStatus.CANCELLED, detail = "متوقف شد")
                        } else s
                    }
                )
            }
        }
    }

    fun cancelUnifiedDiagnostics() {
        diagnosticsEngine.cancelActiveDiagnostics()
        diagnosticsEngine.cancelSpeedTest()
        unifiedDiagJob?.cancel()
        unifiedDiagJob = null
        val cur = _unifiedDiagState.value
        val cancelledSteps = cur.steps.map { s ->
            if (s.status == app.novavpn.core.net.diag.UnifiedDiagStepStatus.PENDING ||
                s.status == app.novavpn.core.net.diag.UnifiedDiagStepStatus.RUNNING
            ) {
                s.copy(status = app.novavpn.core.net.diag.UnifiedDiagStepStatus.CANCELLED, detail = "متوقف شد")
            } else s
        }
        _unifiedDiagState.value = cur.copy(
            running = false,
            cancelled = true,
            steps = cancelledSteps,
            summary = app.novavpn.core.net.diag.UnifiedDiagnosticsSummaryBuilder.build(cancelledSteps, cur.findings)
        )
    }

    fun autoFixUnifiedDiagnostics(playbookPlan: app.novavpn.core.net.diag.PlaybookPlan? = null) {
        val rawRemedies = playbookPlan?.remedies?.mapNotNull { it.legacyRemedy }?.takeIf { it.isNotEmpty() }
            ?: latestUnifiedRemedies.ifEmpty {
                _unifiedDiagState.value.findings.mapNotNull { it.remedy }
            }
        unifiedAutoFixJob?.cancel()
        unifiedAutoFixJob = viewModelScope.launch {
            val baseProf = activeProfile.value ?: settingsRepo.getActiveProfile()
            if (baseProf.id == FirefoxSettings.TRANSIENT_PROFILE_ID) {
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    autoFixMessage = "تغییرات پروفایل روی نشست موقت Firefox اعمال نمی‌شود."
                )
                return@launch
            }

            suspend fun resolveActiveSocksProxy(): Pair<Int?, SessionProxyAuth?> {
                val st = runtimeStatus.value
                val fxPort = if (st.isFirefoxSession || RouteChain.isFirefoxRoute(st.activeRoute)) {
                    Fx.session?.let { app.novavpn.core.firefox.FirefoxCore.parseUpstreamPort(it.listenAddress) }
                } else null
                val resolved = resolveSpeedTestTunnelProxy(st, vpnController.currentProxyAuth(), firefoxProxyPort = fxPort)
                if (resolved.first != null) return resolved
                val fallbackPort = st.tunnelSocksPort.takeIf { it in 1..65535 }
                    ?: st.socksPort.takeIf { it in 1..65535 }
                    ?: fxPort?.takeIf { it in 1..65535 }
                return fallbackPort to resolved.second
            }

            val wasConnectedAtStart = runtimeStatus.value.state == VpnState.CONNECTED ||
                runtimeStatus.value.state == VpnState.DEGRADED

            if (wasConnectedAtStart) {
                val (curPort, curAuth) = resolveActiveSocksProxy()
                if (curPort != null) {
                    val curCheck = diagnosticsEngine.verifyRealHttpsConnectivity(curPort, curAuth, timeoutMs = 8_000L)
                    if (curCheck.isSuccess) {
                        val ms = curCheck.getOrNull() ?: 0
                        _unifiedDiagState.value = _unifiedDiagState.value.copy(
                            autoFixRunning = false,
                            autoFixMessage = "اتصال فعلی سالم است (${ms}ms)؛ نیازی به تغییر یا قطع تونل نیست.",
                            canRevert = false,
                            canSaveForNetwork = false
                        )
                        return@launch
                    }
                }
            }

            val settingsNow = loadedSettings.value ?: settingsRepo.getSettings()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, settingsNow.manualOperatorOverride)
            }
            val operatorIdNow = withContext(Dispatchers.IO) {
                OperatorDetector.detect(appCtx, settingsNow.manualOperatorOverride).operatorId
            }
            val requestedCountry = app.novavpn.core.tun.CountryFallbackPolicy.normalizeRequestedCountry(
                baseProf.effectiveExitCountry
            )
            val resolvedLearnedForScope = app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
                existing = settingsNow.learnedMasqueCombos,
                key = opKey,
                requestedCountry = requestedCountry
            )
            val activePlan = playbookPlan ?: app.novavpn.core.net.diag.DiagnosticsPlaybook.evaluate(
                app.novavpn.core.net.diag.PlaybookInput(
                    operatorId = operatorIdNow,
                    operatorKey = opKey,
                    networkProfile = networkProfile.value,
                    scanResult = ServiceLocator.antiFilterStore.latestScan(),
                    learnedCombo = resolvedLearnedForScope,
                    requestedExitCountry = baseProf.effectiveExitCountry,
                    currentGateway = baseProf.customEndpoint,
                    currentSni = baseProf.masqueSni,
                    currentMtu = baseProf.mtu,
                    isConnected = wasConnectedAtStart
                )
            )
            val h2Suspicious = LearnedComboPolicy.isH2Suspicious(opKey, System.currentTimeMillis()) || activePlan.slowNetworkMode
            val learnedViaCountry = LearnedComboPolicy.effectiveHandshakeViaForRetry(
                profile = baseProf,
                learnedCombo = resolvedLearnedForScope,
                defaultCountry = "DE"
            )
            val quicOpen = networkProfile.value?.quicReachable == true

            val firefoxFallbackRemedy = app.novavpn.core.antifilter.Remedy(
                kind = app.novavpn.core.antifilter.RemedyKind.FALLBACK_ROUTE,
                cause = app.novavpn.core.antifilter.AntiFilterCause.TCP443_CF_BLOCKED,
                params = buildMap {
                    put("route", RouteChain.FIREFOX.name)
                    if (requestedCountry.isNotEmpty()) put("country", requestedCountry)
                },
                evidence = "last_resort_firefox",
                confidence = 0.50
            )
            val orderedRemedies = if (requestedCountry.isNotEmpty()) {
                // B2: Country requests allow at most 3 Nova candidates in A2 order (evidence only reorders preference)
                // followed by Firefox with the same requested country.
                val defaultCause = rawRemedies.firstOrNull()?.cause ?: app.novavpn.core.antifilter.AntiFilterCause.H3_BLOCKED
                val h3PsiphonCand = "h3+psiphon" to app.novavpn.core.antifilter.Remedy(
                    kind = app.novavpn.core.antifilter.RemedyKind.FALLBACK_ROUTE,
                    cause = defaultCause,
                    params = mapOf(
                        "route" to RouteChain.AETHER_PSIPHON.name,
                        "protocol" to AetherProtocol.MASQUE.name,
                        "masqueOverH2" to "false",
                        "usePsiphon" to "true",
                        "country" to requestedCountry
                    ),
                    evidence = "diag_a2_h3_psiphon",
                    confidence = 0.96
                )
                val h3ViaCand = "h3+via" to app.novavpn.core.net.diag.DiagnosticsPlaybook.buildH3DataplaneRemedy(
                    viaCountry = requestedCountry,
                    sni = baseProf.masqueSni.ifBlank { "auto" },
                    evidence = "diag_a2_h3_via",
                    confidence = 0.90
                )
                val h2PsiphonCand = "h2+psiphon" to app.novavpn.core.antifilter.Remedy(
                    kind = app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON,
                    cause = app.novavpn.core.antifilter.AntiFilterCause.H3_BLOCKED,
                    params = mapOf("usePsiphon" to "true", "country" to requestedCountry),
                    evidence = "diag_a2_h2_psiphon",
                    confidence = 0.80
                )
                val baseA2 = listOf(h3PsiphonCand, h3ViaCand, h2PsiphonCand)
                val nowMsCheck = System.currentTimeMillis()
                val preferH2FromEvidence = app.novavpn.core.process.PsiphonHealthTracker.isSlow(opKey, requestedCountry) ||
                    app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonSlow(opKey, requestedCountry, nowMsCheck) ||
                    (resolvedLearnedForScope?.masqueOverH2 == true && !quicOpen)
                val preferViaFromEvidence = !preferH2FromEvidence &&
                    resolvedLearnedForScope?.masqueOverH2 == false &&
                    resolvedLearnedForScope.lastHandshakeVia.isNotBlank()
                val preferredTag = when {
                    preferH2FromEvidence -> "h2+psiphon"
                    preferViaFromEvidence -> "h3+via"
                    else -> null
                }
                val reorderedA2 = if (preferredTag != null) {
                    val front = baseA2.filter { it.first == preferredTag }
                    val rest = baseA2.filterNot { it.first == preferredTag }
                    front + rest
                } else {
                    baseA2
                }.map { it.second }.take(3)
                reorderedA2 + firefoxFallbackRemedy
            } else {
                buildList {
                    addAll(rawRemedies)
                    if (none { it.kind == app.novavpn.core.antifilter.RemedyKind.ENABLE_HANDSHAKE_VIA } && quicOpen) {
                        add(
                            app.novavpn.core.net.diag.DiagnosticsPlaybook.buildH3DataplaneRemedy(
                                viaCountry = learnedViaCountry,
                                sni = baseProf.masqueSni.ifBlank { "auto" },
                                evidence = "autofix_quic_open=true",
                                confidence = 0.96
                            )
                        )
                    }
                    if (none { it.kind == app.novavpn.core.antifilter.RemedyKind.FALLBACK_ROUTE && it.params["route"] == RouteChain.FIREFOX.name }) {
                        add(firefoxFallbackRemedy)
                    }
                }.filterNot { r ->
                    r.kind == app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON && (quicOpen && h2Suspicious)
                }.take(4)
            }

            if (orderedRemedies.isEmpty()) {
                LogRepository.i("AntiFilter", "Remedy applied=none persisted=none lockChanged=false")
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    autoFixMessage = "راهکار خودکاری برای اعمال یافت نشد."
                )
                return@launch
            }

            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                autoFixRunning = true,
                autoFixMessage = activePlan.userNoticeFa ?: "در حال آزمایش خودکار راه‌حل و تست ترافیک واقعی…",
                slowNetworkNoticeFa = activePlan.userNoticeFa
            )
            val scope = currentAntiFilterScope()
            val initialState = app.novavpn.core.antifilter.AttemptState(
                masqueOverH2 = baseProf.masqueOverH2,
                gatewayEndpoint = baseProf.customEndpoint,
                sni = baseProf.masqueSni,
                routeName = baseProf.routeChain.name,
                protocolName = baseProf.aetherProtocol.name,
                useInTunnelDns = baseProf.dnsMode == DnsMode.PLAIN,
                mtu = baseProf.mtu,
                ipv6Enabled = baseProf.ipv6Enabled,
                exitCountry = baseProf.effectiveExitCountry
            )
            var lateConnectSucceeded = false
            var currentCandidateTimeoutMs = app.novavpn.core.tun.RouteTimeoutBudgets.REMEDY_VERIFY_NO_COUNTRY_MS
            var currentCandidateExtended = 0
            var currentCandidateStartedAt = SystemClock.elapsedRealtime()
            var currentCandidateLabel = "unknown"
            var currentCandidateCause = activePlan.causes.firstOrNull()?.name ?: "AUTO"
            var verifiedExitCountryForCandidate: String? = null
            val executor = object : app.novavpn.core.antifilter.RemedyExecutor {
                override suspend fun applyAndReconnect(candidateState: app.novavpn.core.antifilter.AttemptState): Boolean {
                    lateConnectSucceeded = false
                    verifiedExitCountryForCandidate = null
                    currentCandidateExtended = 0
                    val patched = applyAttemptStateToProfile(baseProf, candidateState)
                    val candidateReqCc = app.novavpn.core.tun.CountryFallbackPolicy.normalizeRequestedCountry(
                        patched.effectiveExitCountry
                    )
                    val usesPsiphon = candidateState.usePsiphon ||
                        patched.routeChain == RouteChain.AETHER_PSIPHON ||
                        patched.routeChain == RouteChain.PSIPHON_ONLY ||
                        (!patched.masqueOverH2 && candidateReqCc.isNotEmpty())
                    val baseBudget = app.novavpn.core.tun.RouteTimeoutBudgets.remedyVerifyBudgetMs(
                        hasCountry = candidateReqCc.isNotEmpty(),
                        route = patched.routeChain,
                        protocol = patched.aetherProtocol,
                        masqueOverH2 = patched.masqueOverH2,
                        hasHandshakeVia = !patched.masqueOverH2 && candidateReqCc.isNotEmpty()
                    )
                    currentCandidateTimeoutMs = baseBudget * activePlan.timeoutMultiplier
                    currentCandidateLabel = buildString {
                        append(patched.routeChain.name)
                        append(if (patched.masqueOverH2) "/H2" else "/H3")
                        if (usesPsiphon) append("+Psiphon")
                        if (candidateReqCc.isNotEmpty()) append("($candidateReqCc)")
                    }
                    NovaVpnService.setTemporaryDiagnosticsOverride(
                        patched,
                        ttlMs = maxOf(currentCandidateTimeoutMs, app.novavpn.core.tun.RouteTimeoutBudgets.REMEDY_VERIFY_MAX_EXTENDED_MS) + 20_000L
                    )

                    val curState = runtimeStatus.value.state
                    if (curState == VpnState.CONNECTED || curState == VpnState.DEGRADED || curState == VpnState.VALIDATING) {
                        vpnController.disconnect(source = app.novavpn.domain.model.StopSource.DIAGNOSTICS)
                        delay(300L)
                    }
                    val baselineLogLines = LogRepository.lastLines(40).toHashSet()
                    vpnController.connect(useFreshScan = false)
                    val startedAt = SystemClock.elapsedRealtime()
                    currentCandidateStartedAt = startedAt
                    var deadline = startedAt + currentCandidateTimeoutMs
                    val launchGraceMs = 3_500L
                    var sawConnectTransition = false
                    var failedStage = "connect_timeout"
                    while (SystemClock.elapsedRealtime() < deadline) {
                        if (currentCandidateExtended == 0) {
                            val stage = LogRepository.lastLines(40)
                                .asSequence()
                                .filter { it !in baselineLogLines }
                                .mapNotNull { app.novavpn.core.tun.RouteTimeoutBudgets.detectHandoffProgressStage(it) }
                                .firstOrNull()
                            if (stage != null) {
                                val (newBudget, nextExt) = app.novavpn.core.tun.RouteTimeoutBudgets.extendRemedyBudgetIfEligible(
                                    currentBudgetMs = currentCandidateTimeoutMs,
                                    extendedCount = currentCandidateExtended,
                                    progressStage = stage
                                )
                                if (nextExt > currentCandidateExtended) {
                                    currentCandidateTimeoutMs = maxOf(newBudget, currentCandidateTimeoutMs)
                                    currentCandidateExtended = nextExt
                                    deadline = startedAt + currentCandidateTimeoutMs
                                }
                            }
                        }
                        val st = runtimeStatus.value.state
                        if (st == VpnState.CONNECTED || st == VpnState.DEGRADED) return true
                        if (st == VpnState.CONNECTING || st == VpnState.VALIDATING) {
                            sawConnectTransition = true
                        } else if (st == VpnState.ERROR && (sawConnectTransition || SystemClock.elapsedRealtime() - startedAt >= launchGraceMs)) {
                            failedStage = if (sawConnectTransition) "connect_error" else "launch_error"
                            break
                        }
                        delay(400L)
                    }
                    val finalState = runtimeStatus.value.state
                    if (finalState == VpnState.CONNECTED || finalState == VpnState.DEGRADED) {
                        lateConnectSucceeded = true
                        return true
                    }
                    val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                    LogRepository.w(
                        "AntiFilter",
                        app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                            cause = currentCandidateCause,
                            remedy = currentCandidateLabel,
                            budgetMs = currentCandidateTimeoutMs,
                            extended = currentCandidateExtended,
                            failedAt = failedStage,
                            elapsedMs = elapsedMs
                        )
                    )
                    return false
                }

                override suspend fun verifyTunnelTraffic(): Result<Int> {
                    val (port, auth) = resolveActiveSocksProxy()
                    if (port == null) {
                        LogRepository.w(
                            "AntiFilter",
                            app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                                cause = currentCandidateCause,
                                remedy = currentCandidateLabel,
                                budgetMs = currentCandidateTimeoutMs,
                                extended = currentCandidateExtended,
                                failedAt = "socks_unavailable",
                                elapsedMs = SystemClock.elapsedRealtime() - currentCandidateStartedAt
                            )
                        )
                        return Result.failure(IllegalStateException("tunnel socks port unavailable"))
                    }
                    val trafficResult = diagnosticsEngine.verifyRealHttpsConnectivity(
                        port,
                        auth,
                        timeoutMs = app.novavpn.core.tun.RouteTimeoutBudgets.REMEDY_TRAFFIC_VERIFY_MS * activePlan.timeoutMultiplier
                    )
                    if (trafficResult.isFailure) {
                        LogRepository.w(
                            "AntiFilter",
                            app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                                cause = currentCandidateCause,
                                remedy = currentCandidateLabel,
                                budgetMs = currentCandidateTimeoutMs,
                                extended = currentCandidateExtended,
                                failedAt = "traffic_check",
                                elapsedMs = SystemClock.elapsedRealtime() - currentCandidateStartedAt
                            )
                        )
                        return trafficResult
                    }
                    if (requestedCountry.isNotEmpty()) {
                        val runtimeCc = runtimeStatus.value.exitCountryCode?.trim()?.uppercase().orEmpty()
                        val realCc = runtimeCc.ifBlank {
                            diagnosticsEngine.fetchExitIpInfo(port, auth)?.countryCode?.trim()?.uppercase().orEmpty()
                        }
                        verifiedExitCountryForCandidate = realCc.takeIf { it.isNotBlank() }
                        if (realCc.isNotEmpty() && !realCc.equals(requestedCountry, ignoreCase = true)) {
                            LogRepository.w(
                                "AntiFilter",
                                app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                                    cause = currentCandidateCause,
                                    remedy = currentCandidateLabel,
                                    budgetMs = currentCandidateTimeoutMs,
                                    extended = currentCandidateExtended,
                                    failedAt = "exit_country_mismatch($realCc!=$requestedCountry)",
                                    elapsedMs = SystemClock.elapsedRealtime() - currentCandidateStartedAt
                                )
                            )
                            return Result.failure(
                                IllegalStateException("exit country mismatch: expected=$requestedCountry actual=$realCc")
                            )
                        }
                    }
                    LogRepository.i(
                        "AntiFilter",
                        app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                            cause = currentCandidateCause,
                            remedy = currentCandidateLabel,
                            budgetMs = currentCandidateTimeoutMs,
                            extended = currentCandidateExtended,
                            failedAt = "none",
                            elapsedMs = SystemClock.elapsedRealtime() - currentCandidateStartedAt
                        )
                    )
                    return trafficResult
                }

                override suspend fun rollback(previousState: app.novavpn.core.antifilter.AttemptState) {
                    val st = runtimeStatus.value.state
                    if (lateConnectSucceeded || st == VpnState.CONNECTED || st == VpnState.DEGRADED) {
                        return
                    }
                    // W5/R7: Always clear temp override; user profile on disk was never mutated.
                    NovaVpnService.clearTemporaryDiagnosticsOverride()
                    LogRepository.i("AntiFilter", "Remedy rolled back")
                    if (wasConnectedAtStart && (st == VpnState.DISCONNECTED || st == VpnState.ERROR)) {
                        vpnController.connect(useFreshScan = false)
                    }
                }
            }
            val totalRemedyBudgetMs = maxOf(240_000L, orderedRemedies.size.toLong() * 90_000L + 30_000L) * activePlan.timeoutMultiplier
            val applier = app.novavpn.core.antifilter.RemedyApplier(
                store = ServiceLocator.antiFilterStore,
                executor = executor,
                maxRemedies = 4,
                totalBudgetMs = totalRemedyBudgetMs
            )
            try {
                val runResult = applier.applyFirstWorking(
                    scope = scope,
                    initialState = initialState,
                    remedies = orderedRemedies,
                    routeConfigKey = baseProf.routeChain.name,
                    skipNegativeLearning = activePlan.slowNetworkMode
                )
                val actionLines = runResult.attempts.map { a ->
                    val why = if (a.detail.isNotBlank()) " (${a.detail})" else ""
                    "${a.remedy.name}: ${a.result}$why [${a.durationMs}ms]"
                }
                val applied = runResult.appliedRemedy
                if (runResult.succeeded && applied != null) {
                    // W5 + A5: Save working result ONLY in country-scoped knowledge base when exit matches requestedCountry
                    val successState = initialState.withRemedy(applied)
                    val spec = app.novavpn.core.tun.MasqueAttemptSpec(
                        sni = successState.sni.ifBlank { baseProf.masqueSni },
                        masqueOverH2 = successState.masqueOverH2,
                        ipVersion = app.novavpn.domain.model.MasqueIpVersion.V4,
                        usesPsiphon = successState.usePsiphon,
                        handshakeVia = if (!successState.masqueOverH2) successState.exitCountry else ""
                    )
                    val canPersistLearned = app.novavpn.core.tun.CountryFallbackPolicy.shouldAllowSaveForRequestedCountry(
                        requestedCountry = requestedCountry,
                        actualExitCountry = verifiedExitCountryForCandidate ?: runtimeStatus.value.exitCountryCode
                    )
                    if (canPersistLearned) {
                        settingsRepo.updateSettings { s ->
                            s.copy(
                                learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordSuccess(
                                    existing = s.learnedMasqueCombos,
                                    key = opKey,
                                    spec = spec,
                                    nowMs = System.currentTimeMillis(),
                                    transport = NetworkProfiler.readActiveTransportLabel(appCtx),
                                    logTag = "AntiFilter",
                                    requestedCountry = requestedCountry
                                )
                            )
                        }
                    }
                    // Post-connect reachability through Nova
                    val (postPort, _) = resolveActiveSocksProxy()
                    val postReachLine = if (postPort != null) {
                        val targets = app.novavpn.core.antifilter.MasquePresets.reachabilityTargets
                        val resList = withContext(Dispatchers.IO) {
                            coroutineScope {
                                targets.map { t ->
                                    async {
                                        runCatching {
                                            val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, java.net.InetSocketAddress("127.0.0.1", postPort))
                                            java.net.Socket(proxy).use { s -> s.connect(java.net.InetSocketAddress(t.host, 443), 2_500) }
                                            true
                                        }.getOrDefault(false)
                                    }
                                }.awaitAll()
                            }
                        }
                        "از طریق Nova: ${resList.count { it }}/${resList.size} باز"
                    } else null

                    val isH3LockOverride = app.novavpn.core.net.diag.DiagnosticsPlaybook.shouldTemporarilyOverrideH3Lock(
                        profileMasqueOverH2 = baseProf.masqueOverH2,
                        quicReachable = networkProfile.value?.quicReachable,
                        plainH3Failed = networkProfile.value?.plainH3Failed == true,
                        operatorId = operatorIdNow
                    )
                    val h3LockMsg = if (isH3LockOverride) {
                        app.novavpn.core.net.diag.DiagnosticsPlaybook.H3_LOCK_TEMP_OVERRIDE_NOTICE_FA
                    } else null
                    val updatedSummaryLines = activePlan.buildSummaryLinesFa(
                        appliedActionFa = remedyTitleFa(applied),
                        actionDurationMs = runResult.totalDurationMs,
                        outcomeFa = "وصل شد"
                    )
                    val isFirefoxCountryFallback =
                        applied.kind == app.novavpn.core.antifilter.RemedyKind.FALLBACK_ROUTE &&
                            applied.params["route"] == RouteChain.FIREFOX.name &&
                            requestedCountry.isNotEmpty()
                    val firefoxCountryNotice = if (isFirefoxCountryFallback) {
                        val actualCc = runtimeStatus.value.exitCountryCode
                            ?.takeIf { it.isNotBlank() }
                            ?: requestedCountry
                        appCtx.getString(
                            R.string.country_fallback_firefox_notice,
                            app.novavpn.core.tun.CountryFallbackPolicy.displayCountryName(actualCc, isPersian = true)
                        )
                    } else null
                    val prevReport = _unifiedDiagState.value.technicalReport
                    val actionsSection = if (actionLines.isNotEmpty()) {
                        "\n\n[applied_actions]\n" + actionLines.joinToString("\n")
                    } else ""
                    val reachPostSection = if (postReachLine != null) "\n\n[reachability_post_connect]\n$postReachLine" else ""
                    val successMessage = firefoxCountryNotice
                        ?: "وصل شد با «${remedyTitleFa(applied)}» (${runResult.verifyLatencyMs ?: 0}ms) · بدون تغییر قفل پروفایل"
                    _unifiedDiagState.value = _unifiedDiagState.value.copy(
                        autoFixRunning = false,
                        autoFixMessage = successMessage,
                        canRevert = false,
                        canSaveForNetwork = false,
                        threeLineSummaryFa = updatedSummaryLines,
                        h3LockOverrideNoticeFa = h3LockMsg,
                        postConnectReachabilityLineFa = postReachLine,
                        appliedActionsLines = actionLines,
                        technicalReport = prevReport + actionsSection + reachPostSection
                    )
                    if (firefoxCountryNotice != null) {
                        _uiMessage.value = firefoxCountryNotice
                    }
                    _antiFilterUiState.value = _antiFilterUiState.value.copy(
                        pendingTemporaryRemedy = applied,
                        savedApplied = true
                    )
                } else {
                    NovaVpnService.clearTemporaryDiagnosticsOverride()
                    val updatedSummaryLines = activePlan.buildSummaryLinesFa(
                        appliedActionFa = actionLines.lastOrNull() ?: "بررسی مسیرهای جایگزین",
                        actionDurationMs = runResult.totalDurationMs,
                        outcomeFa = "هیچ مسیری وصل نشد (remedy failed)"
                    )
                    val prevReport = _unifiedDiagState.value.technicalReport
                    val actionsSection = if (actionLines.isNotEmpty()) {
                        "\n\n[applied_actions]\n" + actionLines.joinToString("\n")
                    } else ""
                    _unifiedDiagState.value = _unifiedDiagState.value.copy(
                        autoFixRunning = false,
                        autoFixMessage = "هیچ راه‌حلی ترافیک واقعی را برقرار نکرد؛ تنظیمات قبلی بدون تغییر ماند.",
                        canRevert = false,
                        canSaveForNetwork = false,
                        threeLineSummaryFa = updatedSummaryLines,
                        appliedActionsLines = actionLines,
                        technicalReport = prevReport + actionsSection
                    )
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                NovaVpnService.clearTemporaryDiagnosticsOverride()
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    autoFixRunning = false,
                    autoFixMessage = "لغو شد؛ تنظیمات قبلی حفظ شد."
                )
                throw ce
            }
        }
    }

    fun applyUnifiedFinding(finding: app.novavpn.core.net.diag.UnifiedDiagFinding) {
        val legacy = finding.legacyFinding
        if (legacy != null) {
            applyDiagnosticFinding(legacy)
            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                canRevert = false,
                canSaveForNetwork = false,
                autoFixMessage = "تغییر موقت «${finding.titleFa}» بدون تغییر قفل پروفایل اعمال شد."
            )
            return
        }
        val remedy = finding.remedy ?: return
        viewModelScope.launch {
            val baseProf = activeProfile.value ?: settingsRepo.getActiveProfile()
            if (baseProf.id == FirefoxSettings.TRANSIENT_PROFILE_ID) {
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    autoFixMessage = "تغییرات پروفایل روی نشست موقت Firefox اعمال نمی‌شود."
                )
                return@launch
            }
            // W5: Never persist locks onto user VpnProfile; use temporary override + knowledge base only.
            val next = applyAttemptStateToProfile(
                baseProf,
                app.novavpn.core.antifilter.AttemptState(
                    masqueOverH2 = baseProf.masqueOverH2,
                    gatewayEndpoint = baseProf.customEndpoint,
                    sni = baseProf.masqueSni,
                    routeName = baseProf.routeChain.name,
                    protocolName = baseProf.aetherProtocol.name,
                    useInTunnelDns = baseProf.dnsMode == DnsMode.PLAIN,
                    mtu = baseProf.mtu,
                    ipv6Enabled = baseProf.ipv6Enabled,
                    exitCountry = baseProf.effectiveExitCountry
                ).withRemedy(remedy)
            )
            NovaVpnService.setTemporaryDiagnosticsOverride(next, ttlMs = 120_000L)
            ServiceLocator.antiFilterStore.recordOutcome(currentAntiFilterScope(), remedy, worked = true)
            LogRepository.i("AntiFilter", "Remedy applied=${remedy.kind} persisted=knowledge_base lockChanged=false")
            _antiFilterUiState.value = _antiFilterUiState.value.copy(
                pendingTemporaryRemedy = remedy,
                savedApplied = true
            )
            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                canRevert = false,
                canSaveForNetwork = false,
                autoFixMessage = "تغییر موقت «${remedyTitleFa(remedy)}» اعمال شد (پروفایل کاربر دست‌نخورده ماند)."
            )
            val st = runtimeStatus.value.state
            if (st == VpnState.CONNECTED || st == VpnState.DEGRADED) {
                vpnController.reconnectFreshScan()
            }
        }
    }

    fun revertUnifiedDiagnostics() {
        viewModelScope.launch {
            if (_undoDiagnosticProfile.value != null) {
                undoDiagnosticProfileChange()
            }
            if (antiFilterSavedBackupProfile != null || _antiFilterUiState.value.pendingTemporaryRemedy != null) {
                revertAntiFilterRemedy()
            }
            antiFilterSavedBackupProfile = null
            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                canRevert = false,
                canSaveForNetwork = false,
                autoFixMessage = "همه تغییرات موقت به تنظیمات قبلی بازگردانده شد."
            )
        }
    }

    fun saveUnifiedDiagnosticsForNetwork() {
        viewModelScope.launch {
            val remedy = _antiFilterUiState.value.pendingTemporaryRemedy ?: latestUnifiedRemedies.firstOrNull()
            if (remedy != null) {
                ServiceLocator.antiFilterStore.recordOutcome(currentAntiFilterScope(), remedy, worked = true)
                _antiFilterUiState.value = _antiFilterUiState.value.copy(
                    pendingTemporaryRemedy = remedy,
                    savedApplied = true
                )
            }
            _undoDiagnosticProfile.value = null
            antiFilterSavedBackupProfile = null
            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                canSaveForNetwork = false,
                canRevert = false,
                autoFixMessage = "تنظیمات پیشنهادی برای این شبکه ذخیره شد."
            )
        }
    }

    fun runVerifyNetworkProfile() {
        verifyNetProfileJob?.cancel()
        verifyNetProfileJob = viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val prof = activeProfile.value ?: settingsRepo.getActiveProfile()
            val operatorId = withContext(Dispatchers.IO) {
                OperatorDetector.detect(appCtx, currentSettings.manualOperatorOverride).operatorId
            }
            val transport = NetworkProfiler.readActiveTransportLabel(appCtx)
            val scopeKey = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.buildScopeKey(
                operatorId = operatorId,
                transportType = transport
            )
            val opLabel = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.operatorLabelFa(operatorId)
            val existing = app.novavpn.core.net.diag.VerifiedNetworkProfileStore.loadValid(appCtx, scopeKey)
            val scan = ServiceLocator.antiFilterStore.latestScan()
            val netProf = networkProfile.value
            val opKeyNow = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val lastViaCountry = currentSettings.learnedMasqueCombos[opKeyNow]?.lastHandshakeVia.orEmpty()
            val candidates = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.buildCandidates(
                operatorId = operatorId,
                networkProfile = netProf,
                scanResult = scan,
                baseProfile = prof,
                lastHandshakeViaCountry = lastViaCountry
            )

            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                verifiedProfile = existing,
                verifiedScopeKey = scopeKey,
                verifiedOperatorLabelFa = opLabel,
                verifyRunning = true,
                verifyProgressText = "در حال بررسی ${candidates.size} ترکیب…",
                verifyCandidates = emptyList(),
                verifyRecommended = null,
                verifyMessage = null
            )

            try {
                val results = withContext(Dispatchers.IO) {
                    app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.verifyCandidates(
                        candidates = candidates,
                        maxConcurrent = 2,
                        perCandidateTimeoutMs = 15_000L,
                        probeFn = { cand -> probeCandidateLightweight(cand) },
                        onProgress = { completed, total, latest ->
                            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                                verifyProgressText = "بررسی ($completed/$total): ${latest.candidate.labelFa}"
                            )
                        }
                    )
                }
                val best = results.firstOrNull { it.ok }
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    verifyRunning = false,
                    verifyProgressText = "",
                    verifyCandidates = results,
                    verifyRecommended = best,
                    verifyMessage = if (best != null) {
                        "بهترین ترکیب: ${best.candidate.labelFa} (${best.connectMs}ms)"
                    } else {
                        "ترکیب فعالی روی این شبکه پاسخ نداد؛ می‌توانید دوباره تلاش کنید."
                    }
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                _unifiedDiagState.value = _unifiedDiagState.value.copy(
                    verifyRunning = false,
                    verifyProgressText = "",
                    verifyMessage = "بررسی متوقف شد."
                )
            }
        }
    }

    fun cancelVerifyNetworkProfile() {
        verifyNetProfileJob?.cancel()
        verifyNetProfileJob = null
        _unifiedDiagState.value = _unifiedDiagState.value.copy(
            verifyRunning = false,
            verifyProgressText = "",
            verifyMessage = "بررسی متوقف شد."
        )
    }

    fun saveVerifiedNetworkProfile() {
        viewModelScope.launch {
            val st = _unifiedDiagState.value
            val best = st.verifyRecommended ?: return@launch
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val operatorId = withContext(Dispatchers.IO) {
                OperatorDetector.detect(appCtx, currentSettings.manualOperatorOverride).operatorId
            }
            val transport = NetworkProfiler.readActiveTransportLabel(appCtx)
            val scopeKey = st.verifiedScopeKey.ifBlank {
                app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.buildScopeKey(operatorId, transport)
            }
            val saved = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.toVerifiedProfile(
                scopeKey = scopeKey,
                operatorId = operatorId,
                transportType = transport,
                outcome = best
            )
            withContext(Dispatchers.IO) {
                app.novavpn.core.net.diag.VerifiedNetworkProfileStore.save(appCtx, saved)
            }
            _unifiedDiagState.value = st.copy(
                verifiedProfile = saved,
                verifiedScopeKey = scopeKey,
                verifyMessage = "پروفایل تأییدشده برای «${saved.operatorDisplayNameFa}» به‌صورت محلی ذخیره شد."
            )
            postMessage("پروفایل شبکه ذخیره شد")
        }
    }

    fun deleteVerifiedNetworkProfile() {
        viewModelScope.launch {
            val scopeKey = _unifiedDiagState.value.verifiedScopeKey
            if (scopeKey.isNotBlank()) {
                withContext(Dispatchers.IO) {
                    app.novavpn.core.net.diag.VerifiedNetworkProfileStore.delete(appCtx, scopeKey)
                }
            }
            _unifiedDiagState.value = _unifiedDiagState.value.copy(
                verifiedProfile = null,
                verifyMessage = "پروفایل ذخیره‌شده این شبکه حذف شد."
            )
        }
    }

    fun startProfileBuilder() {
        profileBuilderJob?.cancel()
        profileBuilderJob = viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val baseProf = activeProfile.value ?: settingsRepo.getActiveProfile()
            val operatorId = withContext(Dispatchers.IO) {
                OperatorDetector.detect(appCtx, currentSettings.manualOperatorOverride).operatorId
            }
            val opLabelFa = app.novavpn.core.profilebuilder.ProfileBuilder.operatorDisplayFa(
                operatorId = operatorId,
                fallbackLabel = runtimeStatus.value.activeOperatorName
            )
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val lastVia = currentSettings.learnedMasqueCombos[opKey]?.lastHandshakeVia.orEmpty()
            val netProf = networkProfile.value
            val candidates = app.novavpn.core.profilebuilder.ProfileBuilder.buildCandidateMatrix(
                operatorId = operatorId,
                networkProfile = netProf,
                baseProfile = baseProf,
                lastHandshakeViaCountry = lastVia,
                hasPsiphon = true
            )
            _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
                running = true,
                completed = 0,
                total = candidates.size,
                currentLabelFa = candidates.firstOrNull()?.labelFa.orEmpty()
            )
            try {
                val outcomes = withContext(Dispatchers.IO) {
                    app.novavpn.core.profilebuilder.ProfileBuilder.run(
                        candidates = candidates,
                        probeFn = { cand ->
                            val t0 = System.currentTimeMillis()
                            val targets = listOf("cp.cloudflare.com", "one.one.one.one", "www.gstatic.com")
                            val sniHost = cand.sni.takeIf { it.isNotBlank() && cand.protocol != AetherProtocol.WIREGUARD }
                                ?: "www.cloudflare.com"
                            var okHits = 0
                            var lastErr: String? = null
                            for (host in targets) {
                                val ok = try {
                                    java.net.Socket().use { sock ->
                                        sock.connect(java.net.InetSocketAddress(host, 443), 3_000)
                                        sock.soTimeout = 3_000
                                        val sf = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
                                        (sf.createSocket(sock, sniHost, 443, true) as javax.net.ssl.SSLSocket).use { ssl ->
                                            ssl.startHandshake()
                                        }
                                    }
                                    true
                                } catch (t: Throwable) {
                                    lastErr = t.javaClass.simpleName
                                    false
                                }
                                if (ok) okHits++
                            }
                            val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                            val quicRequired = !cand.masqueOverH2 && cand.protocol != AetherProtocol.WIREGUARD
                            val quicOk = !quicRequired || (netProf?.quicReachable != false)
                            val viaBonus = cand.handshakeVia.isNotBlank() && quicRequired
                            val ok = quicOk && okHits >= 2
                            app.novavpn.core.profilebuilder.ProfileBuilderOutcome(
                                candidate = cand,
                                ok = ok,
                                connectMs = elapsed,
                                httpsOkCount = okHits,
                                httpsTargetCount = targets.size,
                                stable10s = ok && (viaBonus || (okHits == targets.size && cand.masqueOverH2)),
                                error = if (ok) null else (lastErr ?: "unreachable")
                            )
                        },
                        onProgress = { completed, total, cand ->
                            _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
                                running = true,
                                completed = completed,
                                total = total,
                                currentLabelFa = cand.labelFa
                            )
                        }
                    )
                }
                val winner = app.novavpn.core.profilebuilder.ProfileBuilder.chooseBestCandidate(outcomes)
                if (winner != null) {
                    val existingNames = settingsRepo.getProfiles().map { it.name }
                    val newName = app.novavpn.core.profilebuilder.ProfileBuilder.nextProfileName(
                        operatorLabelFa = opLabelFa,
                        existingNames = existingNames,
                        winner = winner.candidate
                    )
                    val newProfile = app.novavpn.core.profilebuilder.ProfileBuilder.toVpnProfile(
                        name = newName,
                        winner = winner.candidate,
                        baseProfile = baseProf
                    )
                    // Do not auto-activate per E3.
                    settingsRepo.saveProfile(newProfile, setActive = false)
                    val summary = appCtx.getString(
                        R.string.profile_builder_created,
                        newName,
                        winner.candidate.labelFa,
                        outcomes.size,
                        candidates.size
                    )
                    _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
                        running = false,
                        completed = outcomes.size,
                        total = candidates.size,
                        summaryFa = summary,
                        createdProfileName = newName
                    )
                    postMessage(summary)
                } else {
                    val msg = appCtx.getString(R.string.profile_builder_no_winner, outcomes.size)
                    _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
                        running = false,
                        completed = outcomes.size,
                        total = candidates.size,
                        summaryFa = msg
                    )
                    postMessage(msg)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                val msg = appCtx.getString(R.string.profile_builder_cancelled)
                _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
                    running = false,
                    cancelled = true,
                    summaryFa = msg
                )
            }
        }
    }

    fun cancelProfileBuilder() {
        profileBuilderJob?.cancel()
        profileBuilderJob = null
        _profileBuilderState.value = app.novavpn.core.profilebuilder.ProfileBuilderState(
            running = false,
            cancelled = true,
            summaryFa = appCtx.getString(R.string.profile_builder_cancelled)
        )
    }

    /**
     * U6: Real end-to-end sequential test across all profiles (max 28s each, no TUN).
     * Starts the real core via CoreProcessManager + AetherCommandBuilder on temp loopback ports,
     * measures core ready time (connectMs), verifies tunnel traffic twice (2nd = real pingMs),
     * captures detectedExitCountry, and restores LastGoodConnection / active VPN after finish or cancel.
     */
    fun testAllProfiles(disconnectIfConnected: Boolean = false) {
        if (batchProfileTestJob?.isActive == true) return
        val wasConnected = runtimeStatus.value.state == VpnState.CONNECTED ||
            runtimeStatus.value.state == VpnState.DEGRADED ||
            runtimeStatus.value.state == VpnState.CONNECTING ||
            runtimeStatus.value.state == VpnState.VALIDATING
        val prevActiveId = (loadedSettings.value ?: return).activeProfileId
        if (wasConnected && !disconnectIfConnected) return

        batchProfileTestJob = viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val allProfiles = profiles.value.ifEmpty { settingsRepo.getProfiles() }
            if (allProfiles.isEmpty()) return@launch

            if (wasConnected) {
                vpnController.disconnect(source = app.novavpn.domain.model.StopSource.BATCH_TEST)
                kotlinx.coroutines.delay(800L)
            }

            val netProf = networkProfile.value
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val requestedExitCc = activeProfile.value?.effectiveExitCountry
                .orEmpty()
                .trim().uppercase().takeIf { it.matches(Regex("^[A-Z]{2}$")) }.orEmpty()
            val lastGoodScopedKey = app.novavpn.core.tun.LastGoodConnectionPolicy.networkKey(
                opKey,
                NetworkProfiler.readActiveTransportLabel(appCtx),
                requestedExitCc
            )
            val lastGood = currentSettings.lastGoodConnections[lastGoodScopedKey]
                ?: currentSettings.lastGoodConnections[opKey]

            val unsuitable = mutableSetOf<String>()
            val skippedSlow = mutableSetOf<String>()
            val incomplete = mutableSetOf<String>()
            val errors = mutableMapOf<String, String>()
            data class RealProbeMetrics(val connectMs: Long, val pingMs: Long, val exitCountry: String)
            val successMetrics = mutableMapOf<String, RealProbeMetrics>()

            _profileBatchTestState.value = app.novavpn.ui.diagnostics.ProfileBatchTestState(
                running = true,
                completed = 0,
                total = allProfiles.size,
                previousProfileId = prevActiveId,
                wasConnectedBeforeTest = wasConnected
            )

            var cancelled = false
            try {
                val nonVpnDns = withContext(Dispatchers.IO) {
                    ConnectivityHelper.nonVpnIpv4DnsServers(appCtx)
                }
                val nativeDir = java.io.File(appCtx.applicationInfo.nativeLibraryDir)
                val baseWorkDir = java.io.File(appCtx.cacheDir, "nova_profile_test").apply { mkdirs() }
                val mainCoreDir = java.io.File(appCtx.filesDir, "nova_core")
                val sharedIdentityDir = java.io.File(baseWorkDir, "_shared_identity").apply { mkdirs() }
                val identityFiles = listOf("aether-masque.toml", "aether.toml", "aether-masque-gool.toml")

                fun seedIdentityFilesInto(targetDir: java.io.File) {
                    identityFiles.forEach { fileName ->
                        val dst = java.io.File(targetDir, fileName)
                        if (dst.exists() && dst.length() > 0L) return@forEach
                        val srcMain = java.io.File(mainCoreDir, fileName)
                        val srcShared = java.io.File(sharedIdentityDir, fileName)
                        val src = when {
                            srcMain.exists() && srcMain.length() > 0L -> srcMain
                            srcShared.exists() && srcShared.length() > 0L -> srcShared
                            else -> null
                        }
                        if (src != null) {
                            runCatching { src.copyTo(dst, overwrite = true) }
                        }
                    }
                }

                fun captureNewIdentityFilesFrom(sourceDir: java.io.File) {
                    identityFiles.forEach { fileName ->
                        val src = java.io.File(sourceDir, fileName)
                        val dstShared = java.io.File(sharedIdentityDir, fileName)
                        if (src.exists() && src.length() > 0L && (!dstShared.exists() || dstShared.length() == 0L)) {
                            runCatching { src.copyTo(dstShared, overwrite = true) }
                        }
                    }
                }

                val slowSkippedRoutes = setOf(
                    RouteChain.TOR_ONLY,
                    RouteChain.AETHER_TOR,
                    RouteChain.TOR_REVERSE,
                    RouteChain.PSIPHON_REVERSE
                )

                allProfiles.forEachIndexed { idx, profile ->
                    if (!kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]!!.isActive) {
                        throw kotlinx.coroutines.CancellationException()
                    }
                    val displayName = app.novavpn.domain.model.ProfileNaming.displayTitle(profile)
                    _profileBatchTestState.value = _profileBatchTestState.value.copy(
                        completed = idx,
                        currentProfileName = displayName
                    )

                    val isH3 = profile.routeChain == RouteChain.AETHER &&
                        (profile.aetherProtocol == AetherProtocol.MASQUE ||
                            profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                            profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE) &&
                        !profile.masqueOverH2

                    if (profile.routeChain in slowSkippedRoutes) {
                        skippedSlow += profile.id
                        settingsRepo.saveProfile(
                            profile.copy(
                                lastPingMs = null,
                                lastConnectMs = null,
                                lastExitCountry = "",
                                lastTestAtEpochMs = System.currentTimeMillis(),
                                lastTestNetworkKey = opKey,
                                lastTestError = "skipped_slow"
                            ),
                            setActive = false
                        )
                    } else if (isH3 && netProf?.quicReachable == false) {
                        unsuitable += profile.id
                        settingsRepo.saveProfile(
                            profile.copy(
                                lastPingMs = null,
                                lastConnectMs = null,
                                lastExitCountry = "",
                                lastTestAtEpochMs = System.currentTimeMillis(),
                                lastTestNetworkKey = opKey,
                                lastTestError = ""
                            ),
                            setActive = false
                        )
                    } else {
                        val tempCore = app.novavpn.core.process.CoreProcessManager(
                            context = appCtx,
                            scope = this,
                            onUnexpectedExit = { _, _ -> }
                        )
                        val profileWorkDir = java.io.File(baseWorkDir, profile.id.replace(Regex("[^a-zA-Z0-9_-]"), "_")).apply { mkdirs() }
                        withContext(Dispatchers.IO) { seedIdentityFilesInto(profileWorkDir) }

                        val resolvedRoute = if (profile.routeChain == RouteChain.SMART_AUTO) {
                            if (netProf?.quicReachable == false) RouteChain.AETHER_PSIPHON else RouteChain.AETHER
                        } else profile.routeChain
                        val probeProfile = if (profile.routeChain == RouteChain.SMART_AUTO && netProf?.quicReachable == false) {
                            profile.copy(masqueOverH2 = true)
                        } else profile

                        val isSlowRoute = resolvedRoute == RouteChain.AETHER_PSIPHON ||
                            resolvedRoute == RouteChain.PSIPHON_ONLY ||
                            probeProfile.aetherProtocol == AetherProtocol.WARP_IN_WARP ||
                            probeProfile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                            probeProfile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                        val totalBudgetMs = if (isSlowRoute) 40_000L else 25_000L
                        val readinessBudgetMs = if (isSlowRoute) 32_000L else 18_000L

                        var tempSocks = 0
                        var tempHttp: Int? = null
                        var tempInternal: Int? = null
                        val outcome: Pair<RealProbeMetrics?, String> = try {
                            withContext(Dispatchers.IO) {
                                kotlinx.coroutines.withTimeoutOrNull(totalBudgetMs) {
                                    tempSocks = app.novavpn.core.tun.TunnelStartOrchestrator.allocateRandomLocalPort()
                                    val usedPorts = mutableSetOf(tempSocks)
                                    tempInternal = app.novavpn.core.tun.TunnelStartOrchestrator.allocateRandomLocalPort(usedPorts).also { usedPorts += it }
                                    val tStart = SystemClock.elapsedRealtime()
                                    val planRes = app.novavpn.core.process.AetherCommandBuilder.build(
                                        nativeDir = nativeDir,
                                        workDir = profileWorkDir,
                                        profile = probeProfile,
                                        settings = currentSettings,
                                        resolvedRoute = resolvedRoute,
                                        useFreshScan = false,
                                        sessionAuth = null,
                                        nonVpnDnsServers = nonVpnDns,
                                        psiphonSlot = 0,
                                        readinessTimeoutOverrideMs = readinessBudgetMs,
                                        socksPortOverride = tempSocks,
                                        httpPortOverride = tempHttp,
                                        internalChainPortOverride = tempInternal,
                                        workDirOverride = profileWorkDir,
                                        validateSecsOverride = 12
                                    )
                                    if (planRes.isFailure) {
                                        return@withTimeoutOrNull null to (planRes.exceptionOrNull()?.message ?: "config_error")
                                    }
                                    val startRes = tempCore.startPlan(
                                        plan = planRes.getOrThrow(),
                                        bindHost = "127.0.0.1",
                                        cleanupOrphans = false,
                                        debugConnections = false,
                                        allowAutoReplacePorts = true
                                    )
                                    if (startRes !is app.novavpn.core.process.CoreStartResult.Ready) {
                                        val errReason = when (startRes) {
                                            is app.novavpn.core.process.CoreStartResult.TimedOut -> "timeout"
                                            is app.novavpn.core.process.CoreStartResult.Failed -> startRes.reason
                                            is app.novavpn.core.process.CoreStartResult.MissingBinary -> "missing_binary"
                                            is app.novavpn.core.process.CoreStartResult.PortConflict -> "port_conflict"
                                            else -> "start_failed"
                                        }
                                        return@withTimeoutOrNull null to errReason.take(64)
                                    }
                                    val connectMs = (SystemClock.elapsedRealtime() - tStart).coerceAtLeast(1L)
                                    // Warmup TLS then measure real 2nd traffic probe
                                    val first = diagnosticsEngine.verifyTunnelTraffic(
                                        socksPort = startRes.socksPort,
                                        auth = null,
                                        route = resolvedRoute.name,
                                        maxAttemptsPerEndpoint = 1,
                                        fastFailOnFirstTimeout = true
                                    )
                                    val second = if (first.isSuccess) {
                                        diagnosticsEngine.verifyTunnelTraffic(
                                            socksPort = startRes.socksPort,
                                            auth = null,
                                            route = resolvedRoute.name,
                                            maxAttemptsPerEndpoint = 1,
                                            fastFailOnFirstTimeout = true
                                        )
                                    } else first
                                    if (second.isFailure) {
                                        return@withTimeoutOrNull null to (second.exceptionOrNull()?.message?.take(64) ?: "traffic_fail")
                                    }
                                    val pingMs = second.getOrNull()?.toLong()?.coerceAtLeast(1L) ?: 1L
                                    val exitCc = startRes.detectedExitCountry.orEmpty().trim().uppercase()
                                    RealProbeMetrics(connectMs = connectMs, pingMs = pingMs, exitCountry = exitCc) to ""
                                } ?: (null to "timeout")
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            null to (t.javaClass.simpleName.ifBlank { "error" })
                        } finally {
                            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                runCatching { tempCore.stopAll(killOrphans = false) }
                                captureNewIdentityFilesFrom(profileWorkDir)
                            }
                        }

                        val (metrics, err) = outcome
                        if (metrics != null) {
                            successMetrics[profile.id] = metrics
                            settingsRepo.saveProfile(
                                profile.copy(
                                    lastPingMs = metrics.pingMs,
                                    lastConnectMs = metrics.connectMs,
                                    lastExitCountry = metrics.exitCountry,
                                    lastTestAtEpochMs = System.currentTimeMillis(),
                                    lastTestNetworkKey = opKey,
                                    lastTestError = ""
                                ),
                                setActive = false
                            )
                        } else if (err == "timeout") {
                            // V3: timeout = incomplete ("ناتمام"), NOT failed ("ناموفق")
                            incomplete += profile.id
                            settingsRepo.saveProfile(
                                profile.copy(
                                    lastPingMs = null,
                                    lastConnectMs = null,
                                    lastExitCountry = "",
                                    lastTestAtEpochMs = System.currentTimeMillis(),
                                    lastTestNetworkKey = opKey,
                                    lastTestError = "incomplete"
                                ),
                                setActive = false
                            )
                        } else {
                            errors[profile.id] = err.ifBlank { "unreachable" }
                            settingsRepo.saveProfile(
                                profile.copy(
                                    lastPingMs = -1L,
                                    lastConnectMs = null,
                                    lastExitCountry = "",
                                    lastTestAtEpochMs = System.currentTimeMillis(),
                                    lastTestNetworkKey = opKey,
                                    lastTestError = err.ifBlank { "unreachable" }
                                ),
                                setActive = false
                            )
                        }
                    }

                    _profileBatchTestState.value = _profileBatchTestState.value.copy(
                        completed = idx + 1,
                        unsuitableIds = unsuitable.toSet(),
                        skippedSlowIds = skippedSlow.toSet(),
                        incompleteIds = incomplete.toSet(),
                        errorsById = errors.toMap()
                    )
                }

                // Best picker: prioritize profiles matching requested country, then lowest connectMs + pingMs
                val winnerPair = successMetrics.entries
                    .mapNotNull { (id, m) ->
                        val prof = allProfiles.firstOrNull { it.id == id } ?: return@mapNotNull null
                        val matchesReq = requestedExitCc.isNotEmpty() && m.exitCountry.equals(requestedExitCc, true)
                        Triple(prof, m, matchesReq)
                    }
                    .sortedWith(
                        compareByDescending<Triple<VpnProfile, RealProbeMetrics, Boolean>> { it.third }
                            .thenBy { it.second.connectMs + it.second.pingMs }
                    )
                    .firstOrNull()

                val finalWinner = if (winnerPair != null && lastGood != null && requestedExitCc.isEmpty()) {
                    val threshold = (winnerPair.second.connectMs + winnerPair.second.pingMs) * 1.15
                    val lgMatch = successMetrics.entries.firstOrNull { (id, m) ->
                        val p = allProfiles.firstOrNull { it.id == id } ?: return@firstOrNull false
                        p.routeChain == lastGood.route &&
                            p.aetherProtocol == lastGood.protocol &&
                            p.masqueOverH2 == lastGood.masqueOverH2 &&
                            (m.connectMs + m.pingMs) <= threshold
                    }
                    if (lgMatch != null) {
                        val p = allProfiles.first { it.id == lgMatch.key }
                        Triple(p, lgMatch.value, false)
                    } else winnerPair
                } else winnerPair

                if (finalWinner != null) {
                    val (prof, m, _) = finalWinner
                    val name = app.novavpn.domain.model.ProfileNaming.displayTitle(prof)
                    _profileBatchTestState.value = app.novavpn.ui.diagnostics.ProfileBatchTestState(
                        running = false,
                        completed = allProfiles.size,
                        total = allProfiles.size,
                        bestProfileId = prof.id,
                        bestProfileName = name,
                        bestPingMs = m.pingMs,
                        bestConnectMs = m.connectMs,
                        bestExitCountry = m.exitCountry,
                        previousProfileId = prevActiveId,
                        wasConnectedBeforeTest = wasConnected,
                        unsuitableIds = unsuitable.toSet(),
                        skippedSlowIds = skippedSlow.toSet(),
                        incompleteIds = incomplete.toSet(),
                        errorsById = errors.toMap()
                    )
                } else {
                    val msg = appCtx.getString(R.string.profiles_test_all_no_winner)
                    _profileBatchTestState.value = app.novavpn.ui.diagnostics.ProfileBatchTestState(
                        running = false,
                        completed = allProfiles.size,
                        total = allProfiles.size,
                        previousProfileId = prevActiveId,
                        wasConnectedBeforeTest = wasConnected,
                        summaryMessage = msg,
                        unsuitableIds = unsuitable.toSet(),
                        skippedSlowIds = skippedSlow.toSet(),
                        incompleteIds = incomplete.toSet(),
                        errorsById = errors.toMap()
                    )
                    postMessage(msg)
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
                val msg = appCtx.getString(R.string.profiles_test_all_cancelled)
                _profileBatchTestState.value = _profileBatchTestState.value.copy(
                    running = false,
                    summaryMessage = msg
                )
            } finally {
                // U6: restore previous active profile / LastGoodConnection after finish or cancel
                if (wasConnected) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching {
                            settingsRepo.updateSettings { it.copy(activeProfileId = prevActiveId) }
                            vpnController.connect(useFreshScan = false)
                        }
                    }
                } else if (cancelled) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        runCatching {
                            settingsRepo.updateSettings { it.copy(activeProfileId = prevActiveId) }
                        }
                    }
                }
            }
        }
    }

    fun cancelProfileBatchTest() {
        batchProfileTestJob?.cancel()
        batchProfileTestJob = null
        _profileBatchTestState.value = _profileBatchTestState.value.copy(
            running = false,
            summaryMessage = appCtx.getString(R.string.profiles_test_all_cancelled)
        )
    }

    fun connectBestProfile() {
        val bestId = _profileBatchTestState.value.bestProfileId ?: return
        viewModelScope.launch {
            selectProfile(bestId)
            kotlinx.coroutines.delay(150L)
            vpnController.connect(useFreshScan = false)
        }
    }

    /**
     * S3: Bounded-parallel (max 6) DNS resolver scanner over DnsResolverCatalog.PUBLIC_RESOLVERS.
     * Detects 10.10.x.x poisoning on current network DNS and caches top 3 resolvers for 24h.
     */
    fun runDnsScanner() {
        if (dnsScanJob?.isActive == true) return
        dnsScanJob = viewModelScope.launch {
            val resolvers = app.novavpn.core.net.DnsResolverCatalog.PUBLIC_RESOLVERS
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val poisoned = withContext(Dispatchers.IO) {
                val cm = appCtx.getSystemService(android.net.ConnectivityManager::class.java)
                val net = cm?.activeNetwork
                val dnsIps = if (net != null) cm.getLinkProperties(net)?.dnsServers.orEmpty().mapNotNull { it.hostAddress } else emptyList()
                dnsIps.any { it.startsWith("10.10.") && app.novavpn.core.net.DnsResolverCatalog.isSpecialIp(it) }
            }
            _dnsScanState.value = app.novavpn.ui.diagnostics.DnsScanUiState(
                running = true,
                completed = 0,
                total = resolvers.size,
                poisonedWarning = poisoned,
                cachedPool = currentSettings.dnsResolverPoolPerNetwork[opKey]?.takeIf { it.isFresh(System.currentTimeMillis()) }?.resolvers.orEmpty()
            )
            try {
                val sem = kotlinx.coroutines.sync.Semaphore(6)
                val doneCount = java.util.concurrent.atomic.AtomicInteger(0)
                val rawResults = withContext(Dispatchers.IO) {
                    kotlinx.coroutines.coroutineScope {
                        resolvers.map { (ip, label) ->
                            async {
                                sem.acquire()
                                try {
                                    val udpRes = app.novavpn.core.net.DnsResolverCatalog.probeUdp(ip, label, timeoutMs = 2_000)
                                    val finalRes = if (udpRes.reachable) udpRes else app.novavpn.core.net.DnsResolverCatalog.probeTcp(ip, label, timeoutMs = 2_000)
                                    val c = doneCount.incrementAndGet()
                                    _dnsScanState.value = _dnsScanState.value.copy(completed = c)
                                    finalRes
                                } finally {
                                    sem.release()
                                }
                            }
                        }.map { it.await() }
                    }
                }
                val ranked = app.novavpn.core.net.DnsResolverCatalog.rankResults(rawResults, limit = 20)
                val top3 = ranked.filter { it.reachable }.take(3).map { it.ip }
                if (top3.isNotEmpty()) {
                    settingsRepo.updateSettings { cur ->
                        val nextPool = cur.dnsResolverPoolPerNetwork.toMutableMap()
                        nextPool[opKey] = app.novavpn.domain.model.CachedDnsPoolEntry(
                            resolvers = top3,
                            savedAtMs = System.currentTimeMillis()
                        )
                        cur.copy(dnsResolverPoolPerNetwork = nextPool)
                    }
                }
                val msg = if (top3.isEmpty()) appCtx.getString(R.string.udiag_dns_scan_unreachable) else null
                _dnsScanState.value = app.novavpn.ui.diagnostics.DnsScanUiState(
                    running = false,
                    completed = resolvers.size,
                    total = resolvers.size,
                    results = ranked,
                    poisonedWarning = poisoned,
                    cachedPool = top3,
                    message = msg
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                _dnsScanState.value = _dnsScanState.value.copy(running = false)
            }
        }
    }

    fun cancelDnsScanner() {
        dnsScanJob?.cancel()
        dnsScanJob = null
        _dnsScanState.value = _dnsScanState.value.copy(running = false)
    }

    fun applyBestDnsResolver(resolverIp: String) {
        viewModelScope.launch {
            if (app.novavpn.core.net.DnsResolverCatalog.isSpecialIp(resolverIp)) return@launch
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val prof = activeProfile.value ?: settingsRepo.getActiveProfile()
            val backup = prof
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val updated = prof.copy(
                dnsMode = DnsMode.PLAIN,
                customDnsPrimary = resolverIp,
                customDnsSecondary = _dnsScanState.value.cachedPool.getOrNull(1) ?: prof.customDnsSecondary
            )
            val savedOk = runCatching { settingsRepo.saveProfile(updated, setActive = true) }.isSuccess
            if (!savedOk) {
                runCatching { settingsRepo.saveProfile(backup, setActive = true) }
                return@launch
            }
            val cachedCount = (loadedSettings.value ?: currentSettings).dnsResolverPoolPerNetwork[opKey]?.resolvers?.size ?: 1
            val msg = appCtx.getString(R.string.udiag_dns_scan_applied, resolverIp, cachedCount)
            _dnsScanState.value = _dnsScanState.value.copy(message = msg)
            postMessage(msg)
        }
    }

    /**
     * S4: Binary search Path MTU finder using MtuOverhead.findBestPathMtu & effectiveTunnelMtu.
     * Saves per-network override respected by NovaVpnService.resolveFinalizedTunMtu without breaking H3 1280 cap.
     */
    fun runMtuFinder() {
        if (mtuFinderJob?.isActive == true) return
        mtuFinderJob = viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val prof = activeProfile.value ?: settingsRepo.getActiveProfile()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val carrier = app.novavpn.domain.model.ProfileNaming.carrierLabel(prof) ?: "AUTO"
            val cap = if (!prof.masqueOverH2 && (
                    prof.aetherProtocol == AetherProtocol.MASQUE ||
                        prof.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                        prof.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
                    )
            ) {
                app.novavpn.core.net.MtuOverhead.QUIC_H3_CAP_MTU
            } else {
                app.novavpn.core.net.MtuOverhead.MAX_MTU
            }
            _mtuFinderState.value = app.novavpn.ui.diagnostics.MtuFinderUiState(
                running = true,
                carrierLabel = carrier,
                savedNetworkMtu = currentSettings.customMtuPerNetwork[opKey]
            )
            try {
                val baseBest = withContext(Dispatchers.IO) {
                    app.novavpn.core.net.MtuOverhead.findBestPathMtu(
                        low = app.novavpn.core.net.MtuOverhead.MIN_MTU,
                        high = cap
                    ) { candidateMtu ->
                        _mtuFinderState.value = _mtuFinderState.value.copy(currentProbeMtu = candidateMtu)
                        // Real UDP payload probe sized for candidate MTU minus IPv4(20)+UDP(8) headers
                        val payloadSize = (candidateMtu - 28).coerceAtLeast(548)
                        runCatching {
                            val packet = ByteArray(payloadSize)
                            java.net.DatagramSocket().use { sock ->
                                sock.soTimeout = 1_200
                                val addr = java.net.InetAddress.getByName("1.1.1.1")
                                sock.send(java.net.DatagramPacket(packet, packet.size, addr, 53))
                                true
                            }
                        }.getOrDefault(false)
                    }
                }
                val suggested = app.novavpn.core.net.MtuOverhead.effectiveTunnelMtu(
                    baseMtu = baseBest,
                    protocol = prof.aetherProtocol,
                    masqueOverH2 = prof.masqueOverH2
                ).coerceIn(app.novavpn.core.net.MtuOverhead.MIN_MTU, cap)
                _mtuFinderState.value = app.novavpn.ui.diagnostics.MtuFinderUiState(
                    running = false,
                    suggestedMtu = suggested,
                    carrierLabel = carrier,
                    savedNetworkMtu = currentSettings.customMtuPerNetwork[opKey]
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                _mtuFinderState.value = _mtuFinderState.value.copy(running = false)
            }
        }
    }

    fun cancelMtuFinder() {
        mtuFinderJob?.cancel()
        mtuFinderJob = null
        _mtuFinderState.value = _mtuFinderState.value.copy(running = false)
    }

    fun applyFoundMtu(mtu: Int) {
        viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val safe = mtu.coerceIn(
                app.novavpn.core.net.MtuOverhead.MIN_MTU,
                app.novavpn.core.net.MtuOverhead.MAX_MTU
            )
            settingsRepo.updateSettings { cur ->
                val next = cur.customMtuPerNetwork.toMutableMap()
                next[opKey] = safe
                cur.copy(customMtuPerNetwork = next)
            }
            val msg = appCtx.getString(R.string.udiag_mtu_finder_applied, safe)
            _mtuFinderState.value = _mtuFinderState.value.copy(savedNetworkMtu = safe, message = msg)
            postMessage(msg)
        }
    }

    fun resetNetworkMtu() {
        viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            settingsRepo.updateSettings { cur ->
                val next = cur.customMtuPerNetwork.toMutableMap()
                next.remove(opKey)
                cur.copy(customMtuPerNetwork = next)
            }
            val msg = appCtx.getString(R.string.udiag_mtu_finder_reset_done)
            _mtuFinderState.value = _mtuFinderState.value.copy(savedNetworkMtu = null, message = msg)
            postMessage(msg)
        }
    }

    private fun probeCandidateLightweight(
        candidate: app.novavpn.core.net.diag.VerifiedProfileCandidate
    ): app.novavpn.core.net.diag.VerifiedCandidateOutcome {
        val t0 = System.currentTimeMillis()
        val targets = if (candidate.chain == RouteChain.FIREFOX || candidate.chain == RouteChain.AETHER_FIREFOX) {
            listOf("api.accounts.firefox.com", "www.mozilla.org")
        } else {
            val gw = candidate.endpoint.substringBefore(":").takeIf { it.isNotBlank() }
            listOfNotNull(gw, "cp.cloudflare.com", "one.one.one.one").distinct().take(2)
        }
        var okCount = 0
        var lastErr: String? = null
        for (host in targets) {
            val port = candidate.endpoint.substringAfter(":", "").toIntOrNull()
                ?.takeIf { host == candidate.endpoint.substringBefore(":") } ?: 443
            val ok = try {
                java.net.Socket().use { sock ->
                    sock.connect(java.net.InetSocketAddress(host, port), 3_500)
                    sock.soTimeout = 3_500
                    val sniHost = candidate.sni.takeIf { it.isNotBlank() && candidate.protocol != AetherProtocol.WIREGUARD } ?: host
                    val sslFactory = javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory
                    (sslFactory.createSocket(sock, sniHost, port, true) as javax.net.ssl.SSLSocket).use { ssl ->
                        ssl.startHandshake()
                    }
                }
                true
            } catch (t: Throwable) {
                lastErr = t.javaClass.simpleName
                false
            }
            if (ok) okCount += 1
        }
        val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        val ok = okCount >= 1
        val score = app.novavpn.core.net.diag.VerifiedNetworkProfileEngine.scoreOutcome(
            ok = ok,
            connectMs = elapsed,
            httpsOkCount = okCount,
            httpsTargetCount = targets.size
        )
        return app.novavpn.core.net.diag.VerifiedCandidateOutcome(
            candidate = candidate,
            ok = ok,
            connectMs = elapsed,
            httpsOkCount = okCount,
            httpsTargetCount = targets.size,
            score = score,
            error = if (ok) null else (lastErr ?: "unreachable")
        )
    }

    private fun applyAttemptStateToProfile(
        base: VpnProfile,
        state: app.novavpn.core.antifilter.AttemptState
    ): VpnProfile {
        val parsedRoute = runCatching { RouteChain.valueOf(state.routeName) }.getOrNull() ?: base.routeChain
        val effectiveRoute = if (state.usePsiphon && state.masqueOverH2 && parsedRoute == RouteChain.AETHER) {
            RouteChain.AETHER_PSIPHON
        } else {
            parsedRoute
        }
        val parsedProto = runCatching { AetherProtocol.valueOf(state.protocolName) }.getOrNull() ?: base.aetherProtocol
        val resolvedExit = state.exitCountry.ifBlank { base.effectiveExitCountry }
        return base.copy(
            masqueOverH2 = state.masqueOverH2,
            customEndpoint = state.gatewayEndpoint,
            masqueSni = state.sni,
            routeChain = effectiveRoute,
            aetherProtocol = parsedProto,
            dnsMode = if (state.useInTunnelDns) DnsMode.PLAIN else base.dnsMode,
            customDnsPrimary = if (state.useInTunnelDns) "1.1.1.1" else base.customDnsPrimary,
            mtu = state.mtu,
            ipv6Enabled = state.ipv6Enabled,
            exitCountry = resolvedExit,
            psiphonRegion = if (effectiveRoute == RouteChain.AETHER_PSIPHON) resolvedExit.ifBlank { base.psiphonRegion } else base.psiphonRegion
        )
    }

    private fun unifiedFindingFromRemedy(
        index: Int,
        remedy: app.novavpn.core.antifilter.Remedy
    ): app.novavpn.core.net.diag.UnifiedDiagFinding {
        val sev = when (remedy.cause) {
            app.novavpn.core.antifilter.AntiFilterCause.TCP443_CF_BLOCKED,
            app.novavpn.core.antifilter.AntiFilterCause.GATEWAY_FILTERED ->
                app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL
            else -> app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN
        }
        return app.novavpn.core.net.diag.UnifiedDiagFinding(
            id = "rem_${index}_${remedy.kind.name.lowercase()}",
            stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.GATEWAY_SNI_SCAN,
            titleFa = remedyTitleFa(remedy),
            causeFa = remedyCauseFa(remedy.cause),
            evidence = remedy.evidence,
            measuredValue = remedy.params.entries.joinToString(", ") { "${it.key}=${it.value}" },
            severity = sev,
            suggestedFixFa = "با زدن «اعمال» یا «رفع خودکار»، این تغییر موقت امتحان و راستی‌آزمایی می‌شود.",
            remedy = remedy
        )
    }

    private fun remedyTitleFa(remedy: app.novavpn.core.antifilter.Remedy): String = when (remedy.kind) {
        app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON -> "استفاده از H2 به‌جای H3 مسدود"
        app.novavpn.core.antifilter.RemedyKind.SWITCH_GATEWAY -> "تغییر دروازه به ${remedy.params["endpoint"] ?: "دروازه سالم"}"
        app.novavpn.core.antifilter.RemedyKind.SWITCH_SNI -> "جایگزینی SNI با ${remedy.params["sni"] ?: "گزینه سالم"}"
        app.novavpn.core.antifilter.RemedyKind.FALLBACK_ROUTE -> "تغییر مسیر به ${remedy.params["route"] ?: "مسیر جایگزین"}"
        app.novavpn.core.antifilter.RemedyKind.USE_IN_TUNNEL_DNS -> when (remedy.params["dnsMode"]) {
            "DOT" -> "استفاده از DoT (1.1.1.1)"
            "UDP_DIRECT" -> "استفاده از DNS مستقیم UDP (1.1.1.1)"
            else -> "استفاده از DNS درون تونل"
        }
        app.novavpn.core.antifilter.RemedyKind.SET_MTU -> "تنظیم MTU روی ${remedy.params["mtu"] ?: "مقدار ایمن"}"
        app.novavpn.core.antifilter.RemedyKind.DISABLE_IPV6 -> "غیرفعال‌سازی IPv6 معیوب"
        app.novavpn.core.antifilter.RemedyKind.PREFER_H2_V6 -> "ترجیح H2 روی IPv6"
        app.novavpn.core.antifilter.RemedyKind.SKIP_WIREGUARD -> "رد کردن WireGuard روی این شبکه"
        app.novavpn.core.antifilter.RemedyKind.ENABLE_HANDSHAKE_VIA -> "فعال‌سازی First handshake via Psiphon (${remedy.params["country"] ?: "US"})"
    }

    private fun remedyCauseFa(cause: app.novavpn.core.antifilter.AntiFilterCause): String = when (cause) {
        app.novavpn.core.antifilter.AntiFilterCause.H3_BLOCKED -> "ترافیک QUIC/H3 روی این شبکه مسدود یا مختل شده است."
        app.novavpn.core.antifilter.AntiFilterCause.GATEWAY_FILTERED -> "دروازه فعلی فیلتر است اما دروازه‌های جایگزین پاسخ دادند."
        app.novavpn.core.antifilter.AntiFilterCause.SNI_THROTTLED -> "SNI فعلی کند یا مسدود است؛ SNI سالم‌تری پیدا شد."
        app.novavpn.core.antifilter.AntiFilterCause.TCP443_CF_BLOCKED -> "اتصال مستقیم TCP/443 به Cloudflare روی این شبکه مسدود است."
        app.novavpn.core.antifilter.AntiFilterCause.DNS_POISONED -> "DNS سیستم پاسخ جعلی برمی‌گرداند (در ایران طبیعی است؛ پیشنهاد: DNS درون تونل)."
        app.novavpn.core.antifilter.AntiFilterCause.DOH_BLOCKED -> "درخواست‌های DoH روی این شبکه مسدود است."
        app.novavpn.core.antifilter.AntiFilterCause.MTU_BLACK_HOLE -> "بسته‌های بزرگ‌تر در مسیر شبکه افت می‌کنند (MTU Black Hole)."
        app.novavpn.core.antifilter.AntiFilterCause.IPV6_BROKEN -> "IPv6 در این شبکه ناقص است و باعث تأخیر می‌شود."
        app.novavpn.core.antifilter.AntiFilterCause.IPV6_ONLY_WORKS -> "اتصال H2 روی IPv6 در این شبکه بهتر از IPv4 کار می‌کند."
        app.novavpn.core.antifilter.AntiFilterCause.WIREGUARD_DEAD -> "UDP/WireGuard در این شبکه مسدود است."
        app.novavpn.core.antifilter.AntiFilterCause.H3_DATAPLANE_BLOCKED -> "QUIC پاسخ می‌دهد ولی دادهٔ H3 مستقیم عبور نمی‌کند؛ با handshake از طریق Psiphon کار می‌کند"
    }

    private fun recentConnectSummaries(): List<String> {
        val recorded = app.novavpn.core.tun.TunnelStartOrchestrator.recentConnectSummaries()
        if (recorded.isNotEmpty()) return recorded.take(5)
        val currentSettings = loadedSettings.value
        val scoreItems = currentSettings?.smartAutoScores
            ?.values
            ?.flatten()
            ?.filter { it.lastSuccessMs > 0L || it.errorCount > 0 }
            ?.sortedByDescending { it.lastSuccessMs }
            ?.take(5)
            ?.map { sc ->
                val carrier = when (sc.protocol) {
                    AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP -> "WG"
                    else -> if (sc.masqueOverH2) "H2" else "H3"
                }
                val status = if (sc.consecutiveFailures > 0) "fail=${sc.consecutiveFailures}" else "ok"
                "carrier=$carrier route=${sc.route.name} ms=${sc.connectTimeMs} ($status)"
            }.orEmpty()
        if (scoreItems.isNotEmpty()) return scoreItems
        return sessionHistory.value.take(5).map { rec ->
            "carrier=${rec.routeChain.name} route=${rec.profileName} ms=${rec.durationSec * 1000}"
        }
    }

    private fun currentProbedMtu(): Int? =
        _diagnosticReport.value.checks
            .firstOrNull { it.id == DiagnosticCheckId.MTU_PROBE }
            ?.fixValue
            ?.toIntOrNull()

    private fun mappedDiagnosticCheckForFinding(findingId: String): DiagnosticCheckId? = when (findingId) {
        "dns_poisoned", "doh_blocked" -> DiagnosticCheckId.DNS_LEAK
        "mtu_tuning" -> DiagnosticCheckId.MTU_PROBE
        "ipv6_broken" -> DiagnosticCheckId.IPV6_LEAK
        else -> null
    }

    private fun recomputeNetworkFindings(
        profile: NetworkProfile? = networkProfile.value,
        vpnProfile: VpnProfile? = activeProfile.value,
        h3AlreadyBlocked: Boolean = false
    ): List<Finding> {
        val p = profile ?: return emptyList()
        val vp = vpnProfile ?: return emptyList()
        val prevFixed = _networkFindings.value.filter { it.fixed }
        val fresh = DiagnosisPlanner.plan(
            profile = p,
            currentProfile = vp,
            probedMtu = currentProbedMtu(),
            recentConnects = recentConnectSummaries(),
            h3AlreadyBlocked = h3AlreadyBlocked
        )
        return DiagnosisPlanner.mergeVerifiedFixedFindings(
            replanned = fresh,
            newlyApplied = emptyList(),
            previouslyFixed = prevFixed,
            checkPassedById = emptyMap()
        ).also { _networkFindings.value = it }
    }

    fun runAutoNetworkProfile() {
        networkProfileJob?.cancel()
        networkProfileJob = viewModelScope.launch {
            _networkProfileRunning.value = true
            try {
                // Fresh scan clears previously fixed finding badges so checks are re-measured
                _networkFindings.value = _networkFindings.value.filterNot { it.fixed }
                val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
                val prof = activeProfile.value ?: settingsRepo.getActiveProfile()
                val opKey = withContext(Dispatchers.IO) {
                    ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
                }
                val sni = MasqueFallbackLadder.normalizeSniToken(prof.masqueSni)
                val result = networkProfiler.profile(
                    operatorKey = opKey,
                    force = true,
                    masqueSni = sni,
                    includeExtendedDiagnostics = true
                )
                val h3Blocked = LearnedComboPolicy.isH3Blocked(
                    currentSettings.learnedMasqueCombos,
                    opKey,
                    System.currentTimeMillis()
                )
                val findings = recomputeNetworkFindings(profile = result, vpnProfile = prof, h3AlreadyBlocked = h3Blocked)
                findings.forEach { f ->
                    LogRepository.i(NetworkProfiler.LOG_TAG, "finding[${f.id}]: ${f.titleFa} | ${f.actionFa}")
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                LogRepository.w(NetworkProfiler.LOG_TAG, "Auto diagnostics failed: ${t.message}")
            } finally {
                _networkProfileRunning.value = false
            }
        }
    }

    private suspend fun verifyAppliedFindings(
        appliedFindings: List<Finding>,
        updatedProfile: VpnProfile,
        h3BlockedInStore: Boolean
    ): Pair<List<Finding>, Boolean> {
        val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
        val opKey = withContext(Dispatchers.IO) {
            ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
        }
        val checkPassedById = mutableMapOf<String, Boolean>()
        for (f in appliedFindings) {
            val mappedCheck = mappedDiagnosticCheckForFinding(f.id)
            if (mappedCheck != null) {
                val rerunRow = rerunSingleDiagnosticCheckLocked(
                    checkId = mappedCheck,
                    markFixedIfOk = true,
                    beforeSummary = f.causeFa,
                    fixEvidence = f.fix?.summaryFa
                )
                checkPassedById[f.id] = rerunRow == null || rerunRow.status == DiagnosticCheckStatus.OK
            }
        }
        val reprobedProfile = runCatching {
            networkProfiler.profile(
                operatorKey = opKey,
                force = true,
                masqueSni = MasqueFallbackLadder.normalizeSniToken(updatedProfile.masqueSni),
                includeExtendedDiagnostics = true
            )
        }.getOrNull() ?: networkProfile.value
        val replanned = if (reprobedProfile != null) {
            DiagnosisPlanner.plan(
                profile = reprobedProfile,
                currentProfile = updatedProfile,
                probedMtu = currentProbedMtu(),
                recentConnects = recentConnectSummaries(),
                h3AlreadyBlocked = h3BlockedInStore ||
                    LearnedComboPolicy.isH3Blocked(currentSettings.learnedMasqueCombos, opKey, System.currentTimeMillis())
            )
        } else {
            emptyList()
        }
        val merged = DiagnosisPlanner.mergeVerifiedFixedFindings(
            replanned = replanned,
            newlyApplied = appliedFindings,
            previouslyFixed = _networkFindings.value.filter { it.fixed },
            checkPassedById = checkPassedById
        )
        _networkFindings.value = merged
        val allVerified = appliedFindings.all { f -> merged.any { it.id == f.id && it.fixed } }
        return merged to allVerified
    }

    private suspend fun resetNetworkKnowledgeForKey(opKey: String, reason: String = "diag_reset") {
        if (opKey.isBlank()) return
        val transport = NetworkProfiler.readActiveTransportLabel(appCtx)
        val lastGoodKey = app.novavpn.core.tun.LastGoodConnectionPolicy.networkKey(opKey, transport)
        val normOpPrefix = "${opKey.trim().lowercase()}|"
        settingsRepo.updateSettings { s ->
            val nextLastGood = app.novavpn.core.net.diag.NetworkKnowledgeStore.removeLastGood(
                s.lastGoodConnections.filterKeys { k ->
                    !k.equals(opKey, ignoreCase = true) && !k.startsWith(normOpPrefix, ignoreCase = true)
                },
                lastGoodKey
            )
            s.copy(
                learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearKey(
                    existing = s.learnedMasqueCombos,
                    key = opKey,
                    reason = reason,
                    logTag = "AntiFilter"
                ),
                lastGoodConnections = nextLastGood,
                lastKnownGoodEndpoint = if (s.lastKnownGoodEndpointNetworkKey.contains(opKey, ignoreCase = true)) "" else s.lastKnownGoodEndpoint,
                lastKnownGoodEndpointSavedAtMs = if (s.lastKnownGoodEndpointNetworkKey.contains(opKey, ignoreCase = true)) 0L else s.lastKnownGoodEndpointSavedAtMs
            )
        }
        networkProfiler.clearCache(opKey)
        app.novavpn.core.net.H3MultiSampleProbe.clearPreviousRound(opKey)
        NovaVpnService.clearTemporaryDiagnosticsOverride()
        AetherCoreAdapter.clearAetherStateCacheFiles(File(appCtx.filesDir, "nova_core"))
    }

    /**
     * B1-B3: Verifies a temporary remedy override (TTL <= 10m) using dynamic RouteTimeoutBudgets
     * (~35s without country, ~60s with country, extending once up to 90s on handoff/tunnel progress)
     * plus a separate 8s TrafficCheck and exit-country validation.
     * On failure, performs full rollback of the temporary override and logs "Remedy rolled back".
     */
    private suspend fun verifyTemporaryRemedyWithTunnel(
        overrideProfile: VpnProfile,
        remedyLabel: String,
        causeLabel: String = "diag_finding"
    ): Boolean {
        val wasConnected = runtimeStatus.value.state == VpnState.CONNECTED ||
            runtimeStatus.value.state == VpnState.DEGRADED
        val reqCc = app.novavpn.core.tun.CountryFallbackPolicy.normalizeRequestedCountry(
            overrideProfile.effectiveExitCountry
        )
        var budgetMs = app.novavpn.core.tun.RouteTimeoutBudgets.remedyVerifyBudgetMs(
            hasCountry = reqCc.isNotEmpty(),
            route = overrideProfile.routeChain,
            protocol = overrideProfile.aetherProtocol,
            masqueOverH2 = overrideProfile.masqueOverH2,
            hasHandshakeVia = !overrideProfile.masqueOverH2 && reqCc.isNotEmpty()
        )
        var extendedCount = 0
        NovaVpnService.setTemporaryDiagnosticsOverride(overrideProfile, ttlMs = 10L * 60_000L)
        val curState = runtimeStatus.value.state
        if (curState == VpnState.CONNECTED || curState == VpnState.DEGRADED || curState == VpnState.VALIDATING) {
            vpnController.disconnect(source = app.novavpn.domain.model.StopSource.DIAGNOSTICS)
            delay(300L)
        }
        val baselineLogLines = LogRepository.lastLines(40).toHashSet()
        vpnController.connect(useFreshScan = false)
        val startedAt = SystemClock.elapsedRealtime()
        var deadline = startedAt + budgetMs
        val launchGraceMs = 3_500L
        var sawConnectTransition = false
        var connected = false
        var connectFailStage = "connect_timeout"
        while (SystemClock.elapsedRealtime() < deadline) {
            if (extendedCount == 0) {
                val stage = LogRepository.lastLines(40)
                    .asSequence()
                    .filter { it !in baselineLogLines }
                    .mapNotNull { app.novavpn.core.tun.RouteTimeoutBudgets.detectHandoffProgressStage(it) }
                    .firstOrNull()
                if (stage != null) {
                    val (nextBudget, nextExt) = app.novavpn.core.tun.RouteTimeoutBudgets.extendRemedyBudgetIfEligible(
                        currentBudgetMs = budgetMs,
                        extendedCount = extendedCount,
                        progressStage = stage
                    )
                    if (nextExt > extendedCount) {
                        budgetMs = maxOf(nextBudget, budgetMs)
                        extendedCount = nextExt
                        deadline = startedAt + budgetMs
                    }
                }
            }
            val st = runtimeStatus.value.state
            if (st == VpnState.CONNECTED || st == VpnState.DEGRADED) {
                connected = true
                connectFailStage = "none"
                break
            }
            if (st == VpnState.CONNECTING || st == VpnState.VALIDATING) {
                sawConnectTransition = true
            } else if (st == VpnState.ERROR && (sawConnectTransition || SystemClock.elapsedRealtime() - startedAt >= launchGraceMs)) {
                connectFailStage = if (sawConnectTransition) "connect_error" else "launch_error"
                break
            }
            delay(400L)
        }
        var failedAtStage = connectFailStage
        val trafficAndCountryOk = if (connected) {
            val st = runtimeStatus.value
            val fxPort = if (st.isFirefoxSession || RouteChain.isFirefoxRoute(st.activeRoute)) {
                Fx.session?.let { app.novavpn.core.firefox.FirefoxCore.parseUpstreamPort(it.listenAddress) }
            } else null
            val resolved = resolveSpeedTestTunnelProxy(st, vpnController.currentProxyAuth(), firefoxProxyPort = fxPort)
            val port = resolved.first
                ?: st.tunnelSocksPort.takeIf { it in 1..65535 }
                ?: st.socksPort.takeIf { it in 1..65535 }
            if (port == null) {
                failedAtStage = "socks_unavailable"
                false
            } else {
                val httpOk = diagnosticsEngine.verifyRealHttpsConnectivity(
                    port,
                    resolved.second,
                    timeoutMs = app.novavpn.core.tun.RouteTimeoutBudgets.REMEDY_TRAFFIC_VERIFY_MS
                ).isSuccess
                if (!httpOk) {
                    failedAtStage = "traffic_check"
                    false
                } else if (reqCc.isNotEmpty()) {
                    val actualCc = st.exitCountryCode?.trim()?.uppercase().orEmpty().ifBlank {
                        diagnosticsEngine.fetchExitIpInfo(port, resolved.second)?.countryCode?.trim()?.uppercase().orEmpty()
                    }
                    if (actualCc.isNotEmpty() && !actualCc.equals(reqCc, ignoreCase = true)) {
                        failedAtStage = "exit_country_mismatch($actualCc!=$reqCc)"
                        false
                    } else {
                        failedAtStage = "none"
                        true
                    }
                } else {
                    failedAtStage = "none"
                    true
                }
            }
        } else {
            false
        }
        val elapsedMs = SystemClock.elapsedRealtime() - startedAt
        LogRepository.i(
            "AntiFilter",
            app.novavpn.core.tun.RouteTimeoutBudgets.formatRemedyVerifyLog(
                cause = causeLabel,
                remedy = remedyLabel,
                budgetMs = budgetMs,
                extended = extendedCount,
                failedAt = failedAtStage,
                elapsedMs = elapsedMs
            )
        )
        if (connected && trafficAndCountryOk) {
            LogRepository.i("AntiFilter", "Remedy applied=$remedyLabel persisted=knowledge_base lockChanged=false evidence=real_tunnel_ok")
            return true
        }
        NovaVpnService.clearTemporaryDiagnosticsOverride()
        LogRepository.i("AntiFilter", "Remedy rolled back (remedy=$remedyLabel connected=$connected failedAt=$failedAtStage)")
        if (wasConnected) {
            vpnController.connect(useFreshScan = false)
        }
        return false
    }

    fun applyDiagnosticFinding(finding: Finding) {
        val change = finding.fix ?: return
        viewModelScope.launch {
            val currentProf = activeProfile.value ?: settingsRepo.getActiveProfile()
            if (currentProf.id == FirefoxSettings.TRANSIENT_PROFILE_ID) {
                _uiMessage.value = "تغییرات پروفایل روی نشست Firefox اعمال نمی‌شود."
                return@launch
            }
            if (_undoDiagnosticProfile.value == null) {
                _undoDiagnosticProfile.value = currentProf
            }
            val updated = change.modify(currentProf)
            LogRepository.i(NetworkProfiler.LOG_TAG, "applied[${finding.id}]: ${change.summaryFa} evidence=temp_override_pending_tunnel")
            val tunnelVerified = if (updated != currentProf) {
                verifyTemporaryRemedyWithTunnel(updated, finding.id, causeLabel = finding.titleFa)
            } else {
                true
            }
            val (_, verifiedFixed) = if (tunnelVerified) {
                verifyAppliedFindings(
                    appliedFindings = listOf(finding),
                    updatedProfile = updated,
                    h3BlockedInStore = false
                )
            } else {
                _networkFindings.value to false
            }
            _uiMessage.value = if (tunnelVerified && verifiedFixed) {
                appCtx.getString(R.string.diagnostic_applied_summary, change.summaryFa)
            } else {
                appCtx.getString(R.string.diagnostic_fix_reprobe_failed, change.summaryFa)
            }
        }
    }

    fun applyAllDiagnosticFindings() {
        val actionable = _networkFindings.value.filter { it.fix != null }
        if (actionable.isEmpty()) return
        viewModelScope.launch {
            val currentProf = activeProfile.value ?: settingsRepo.getActiveProfile()
            if (currentProf.id == FirefoxSettings.TRANSIENT_PROFILE_ID) {
                _uiMessage.value = "تغییرات پروفایل روی نشست Firefox اعمال نمی‌شود."
                return@launch
            }
            if (_undoDiagnosticProfile.value == null) {
                _undoDiagnosticProfile.value = currentProf
            }
            var nextProf = currentProf
            val summaries = mutableListOf<String>()
            for (finding in actionable) {
                val change = finding.fix ?: continue
                nextProf = change.modify(nextProf)
                summaries.add(change.summaryFa)
                LogRepository.i(NetworkProfiler.LOG_TAG, "applied[${finding.id}]: ${change.summaryFa} evidence=temp_override_pending_tunnel")
            }
            // R1/R7: NEVER persist markH3Blocked or mutate VpnProfile from diagnostics!
            val tunnelVerified = if (nextProf != currentProf) {
                verifyTemporaryRemedyWithTunnel(nextProf, "batch(${actionable.size})")
            } else {
                true
            }
            val (_, allVerified) = if (tunnelVerified) {
                verifyAppliedFindings(
                    appliedFindings = actionable,
                    updatedProfile = nextProf,
                    h3BlockedInStore = false
                )
            } else {
                _networkFindings.value to false
            }
            val combinedSummary = summaries.joinToString(" · ")
            val note = if (tunnelVerified && allVerified) {
                appCtx.getString(R.string.diagnostic_applied_summary, combinedSummary)
            } else {
                appCtx.getString(R.string.diagnostic_fix_reprobe_failed, combinedSummary)
            }
            _diagnosticReport.value = _diagnosticReport.value.copy(safeFixAppliedNote = note)
            _uiMessage.value = note
        }
    }

    fun hasSelectedExitCountry(): Boolean {
        val prof = activeProfile.value ?: return false
        val code = app.novavpn.domain.validation.InputValidators.normalizeExitCountry(prof.effectiveExitCountry)
        return MasqueFallbackLadder.isTwoLetterCountryCode(code) &&
            app.novavpn.domain.model.ExitCountryCatalog.isCountrySupported(code, appCtx)
    }

    fun buildNetworkProfileReportText(p: NetworkProfile): String {
        val base = NetworkProfiler.formatPlainTextReport(p, hasCountry = hasSelectedExitCountry())
        val findings = _networkFindings.value.ifEmpty {
            recomputeNetworkFindings(profile = p)
        }
        val appendix = DiagnosisPlanner.formatReportAppendix(
            findings = findings,
            recentConnects = recentConnectSummaries(),
            engineDecisions = currentEngineDecisionLines()
        )
        return if (appendix.isBlank()) base else "$base\n$appendix"
    }

    fun retryH3AfterProfile() {
        viewModelScope.launch {
            val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
            val opKey = withContext(Dispatchers.IO) {
                ConnectivityHelper.currentNetworkOperatorKey(appCtx, currentSettings.manualOperatorOverride)
            }
            val latestOpKey = networkProfile.value?.operatorKey
            networkProfiler.clearCache(opKey)
            if (!latestOpKey.isNullOrBlank() && latestOpKey != opKey) {
                networkProfiler.clearCache(latestOpKey)
            }
            settingsRepo.updateSettings { s ->
                var updated = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearH3Blocked(
                    existing = s.learnedMasqueCombos,
                    key = opKey,
                    reason = app.novavpn.core.net.diag.NetworkKnowledgeStore.REASON_DIAG_RESET
                )
                if (!latestOpKey.isNullOrBlank() && latestOpKey != opKey) {
                    updated = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearH3Blocked(
                        existing = updated,
                        key = latestOpKey,
                        reason = app.novavpn.core.net.diag.NetworkKnowledgeStore.REASON_DIAG_RESET
                    )
                }
                s.copy(learnedMasqueCombos = updated)
            }
            _uiMessage.value = appCtx.getString(R.string.stats_diag_auto_network_retry_h3_done)
        }
    }

    fun dismissTvBuildHint() {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(tvBuildHintDismissed = true) }
        }
    }

    fun toggleSettingsSection(sectionId: String) {
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                val next = s.expandedSettingsSections.toMutableSet()
                if (!next.add(sectionId)) next.remove(sectionId)
                s.copy(expandedSettingsSections = next)
            }
        }
    }

    fun setAllSettingsSectionsExpanded(expandAll: Boolean) {
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                s.copy(
                    expandedSettingsSections = if (expandAll) {
                        ALL_SETTINGS_SECTION_KEYS.toSet()
                    } else {
                        emptySet()
                    }
                )
            }
        }
    }

    fun refreshBatteryOptimizationCheckIfPresent() {
        refreshBatteryOptimizationState()
        if (_diagnosticReport.value.checks.any { it.id == DiagnosticCheckId.DEVICE_BATTERY }) {
            viewModelScope.launch {
                rerunSingleDiagnosticCheckLocked(DiagnosticCheckId.DEVICE_BATTERY, markFixedIfOk = true)
            }
        }
    }

    fun refreshNotificationsCheckIfPresent() {
        if (_diagnosticReport.value.checks.any { it.id == DiagnosticCheckId.DEVICE_NOTIFICATIONS }) {
            viewModelScope.launch {
                rerunSingleDiagnosticCheckLocked(DiagnosticCheckId.DEVICE_NOTIFICATIONS, markFixedIfOk = true)
            }
        }
    }

    private suspend fun rerunSingleDiagnosticCheckLocked(
        checkId: DiagnosticCheckId,
        markFixedIfOk: Boolean = true,
        beforeSummary: String? = null,
        fixEvidence: String? = null
    ): DiagnosticCheckRow? {
        val status = runtimeStatus.value
        val prof = if (status.isFirefoxSession && status.state != VpnState.DISCONNECTED) {
            firefoxSettings.value.toTransientProfile()
        } else {
            settingsRepo.getActiveProfile()
        }
        val currentSettings = loadedSettings.value ?: settingsRepo.getSettings()
        val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
        val port = if (isConnected) status.tunnelSocksPort.takeIf { it in 1..65535 } else null
        val auth = if (isConnected && status.tunnelSocksUsesAuth) vpnController.currentProxyAuth() else null
        val updated = diagnosticsEngine.runSingleDiagnosticCheck(
            checkId = checkId,
            context = appCtx,
            profile = prof,
            appSettings = currentSettings,
            runtimeStatus = status,
            geoRepo = geoResourceRepo,
            socksPort = port,
            auth = auth,
            vpnConnected = isConnected,
            languageCode = resolveLanguageCode(currentSettings.language),
            currentReport = _diagnosticReport.value,
            markFixedIfOk = markFixedIfOk,
            beforeSummary = beforeSummary,
            fixEvidence = fixEvidence
        )
        _diagnosticReport.value = updated
        return updated.checks.firstOrNull { it.id == checkId }
    }

    fun applyDiagnosticFix(
        row: DiagnosticCheckRow,
        onRequestNotifications: () -> Unit = {},
        onRequestBatteryExempt: () -> Unit = {},
        onOpenVpnSettings: () -> Unit = { openVpnSystemSettings() },
        onOpenDateSettings: () -> Unit = { openSystemDateSettings() }
    ) {
        val isFa = activeLanguageCode().startsWith("fa")
        when (row.fixAction) {
            DiagnosticFixAction.REQUEST_BATTERY_EXEMPT -> {
                onRequestBatteryExempt()
                return
            }
            DiagnosticFixAction.REQUEST_NOTIFICATIONS -> {
                onRequestNotifications()
                return
            }
            DiagnosticFixAction.OPEN_VPN_SETTINGS -> {
                onOpenVpnSettings()
                return
            }
            DiagnosticFixAction.OPEN_DATE_SETTINGS -> {
                onOpenDateSettings()
                return
            }
            DiagnosticFixAction.EXPLAIN_MISSING_BINARY, DiagnosticFixAction.MANUAL, DiagnosticFixAction.NONE -> {
                val hint = row.suggestedFix ?: row.explanation
                if (hint.isNotBlank()) _uiMessage.value = hint
                return
            }
            else -> Unit
        }

        viewModelScope.launch {
            val prof = settingsRepo.getActiveProfile()
            val fixedResult = applySingleSafeFixToState(prof, row.fixAction, row.fixValue, isFa)
            if (fixedResult.changed) {
                val refreshed = rerunSingleDiagnosticCheckLocked(
                    checkId = row.id,
                    markFixedIfOk = true,
                    beforeSummary = row.summary,
                    fixEvidence = fixedResult.logSummary
                )
                val message = if (refreshed?.status == DiagnosticCheckStatus.OK && refreshed.fixApplied) {
                    fixedResult.logSummary
                } else {
                    val err = refreshed?.fixError?.takeIf { it.isNotBlank() }
                    if (isFa) {
                        "تغییر اعمال شد اما مشکل هنوز باقی است${err?.let { ": $it" } ?: ""}"
                    } else {
                        "Change applied, but issue persists after re-probe${err?.let { ": $it" } ?: ""}"
                    }
                }
                _diagnosticReport.value = _diagnosticReport.value.copy(safeFixAppliedNote = message)
                _uiMessage.value = message
            }
        }
    }

    fun applyAllSafeDiagnosticFixes(
        onRequestNotifications: () -> Unit = {},
        onRequestBatteryExempt: () -> Unit = {}
    ) {
        viewModelScope.launch {
            val isFa = activeLanguageCode().startsWith("fa")
            val rows = _diagnosticReport.value.checks.filter {
                it.status == DiagnosticCheckStatus.FAIL || it.status == DiagnosticCheckStatus.WARNING
            }
            var fixedCount = 0
            var manualCount = 0

            for (row in rows) {
                if (isSafeAutomaticDiagnosticFix(row.fixAction)) {
                    val currentProf = settingsRepo.getActiveProfile()
                    val res = applySingleSafeFixToState(currentProf, row.fixAction, row.fixValue, isFa)
                    if (res.changed) {
                        val refreshed = rerunSingleDiagnosticCheckLocked(
                            checkId = row.id,
                            markFixedIfOk = true,
                            beforeSummary = row.summary,
                            fixEvidence = res.logSummary
                        )
                        if (refreshed?.status == DiagnosticCheckStatus.OK && refreshed.fixApplied) {
                            fixedCount++
                        } else {
                            manualCount++
                        }
                    } else {
                        manualCount++
                    }
                } else {
                    manualCount++
                }
            }

            val summary = formatFixAllSummary(fixedCount, manualCount, isFa)
            _diagnosticReport.value = _diagnosticReport.value.copy(safeFixAppliedNote = summary)
            _uiMessage.value = summary
            LogRepository.i("DiagnosticsFix", summary)
        }
    }

    fun undoDiagnosticProfileChange() {
        val snapshot = _undoDiagnosticProfile.value ?: return
        viewModelScope.launch {
            val isFa = activeLanguageCode().startsWith("fa")
            settingsRepo.saveProfile(snapshot, setActive = true)
            _undoDiagnosticProfile.value = null
            _networkFindings.value = _networkFindings.value.filterNot { it.fixed }
            val note = if (isFa) "تغییرات پروفایل به حالت قبل بازگردانده شد." else "Reverted diagnostic profile changes."
            LogRepository.i("DiagnosticsFix", note)
            LogRepository.i(NetworkProfiler.LOG_TAG, note)
            _diagnosticReport.value = _diagnosticReport.value.copy(safeFixAppliedNote = note)
            _uiMessage.value = note
            recomputeNetworkFindings(vpnProfile = snapshot)
            val idsToRefresh = listOf(
                DiagnosticCheckId.MASQUE_SNI,
                DiagnosticCheckId.ROUTING_GEO,
                DiagnosticCheckId.DNS_LEAK,
                DiagnosticCheckId.IPV6_LEAK,
                DiagnosticCheckId.MTU_PROBE
            ).filter { id -> _diagnosticReport.value.checks.any { it.id == id } }
            for (id in idsToRefresh) {
                rerunSingleDiagnosticCheckLocked(id, markFixedIfOk = false)
            }
        }
    }

    private data class SingleFixApplyOutcome(
        val changed: Boolean,
        val logSummary: String
    )

    private suspend fun applySingleSafeFixToState(
        prof: VpnProfile,
        action: DiagnosticFixAction,
        fixValue: String?,
        isFa: Boolean
    ): SingleFixApplyOutcome {
        return when (action) {
            DiagnosticFixAction.CLEAR_STALE_GATEWAY_RECONNECT -> {
                settingsRepo.updateSettings { s ->
                    s.copy(
                        lastKnownGoodEndpoint = "",
                        lastKnownGoodEndpointSavedAtMs = 0L,
                        lastConnectFailed = false,
                        lastConnectError = ""
                    )
                }
                AetherCoreAdapter.clearAetherStateCacheFiles(File(appCtx.filesDir, "nova_core"))
                val msg = if (isFa) {
                    "دروازه ذخیره‌شده پاک شد و اسکن تازه آغاز می‌شود."
                } else {
                    "Cleared saved gateway cache and triggered fresh scan."
                }
                LogRepository.i("DiagnosticsFix", "CLEAR_STALE_GATEWAY_RECONNECT: cleared cached endpoint")
                val state = runtimeStatus.value.state
                if (state == VpnState.CONNECTED ||
                    state == VpnState.VALIDATING ||
                    state == VpnState.DEGRADED ||
                    state == VpnState.RECONNECTING ||
                    state == VpnState.RECOVERING
                ) {
                    vpnController.reconnectFreshScan()
                }
                SingleFixApplyOutcome(true, msg)
            }
            else -> {
                if (prof.id == FirefoxSettings.TRANSIENT_PROFILE_ID) {
                    val msg = if (isFa) {
                        "تغییرات پروفایل روی نشست Firefox اعمال نمی‌شود."
                    } else {
                        "Profile fixes do not apply to an active Firefox session."
                    }
                    return SingleFixApplyOutcome(false, msg)
                }
                val (updated, desc) = applyProfileFixForFinding(prof, action, fixValue, isFa)
                    ?: return SingleFixApplyOutcome(false, "")
                if (_undoDiagnosticProfile.value == null) {
                    _undoDiagnosticProfile.value = prof
                }
                settingsRepo.saveProfile(updated, setActive = true)
                if (action == DiagnosticFixAction.APPLY_IRAN_DAT_PRESET) {
                    runCatching { geoResourceRepo.compileRulesForProfile(updated) }
                }
                if (action == DiagnosticFixAction.REPLACE_BLOCKED_SNI) {
                    val networkOpKey = runCatching { ConnectivityHelper.currentNetworkOperatorKey(appCtx) }.getOrNull().orEmpty()
                    if (networkOpKey.isNotBlank()) {
                        settingsRepo.updateSettings { s ->
                            val nextCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordSuccess(
                                existing = s.learnedMasqueCombos,
                                key = networkOpKey,
                                spec = MasqueAttemptSpec(
                                    sni = updated.masqueSni,
                                    masqueOverH2 = updated.masqueOverH2,
                                    ipVersion = MasqueFallbackLadder.baseIpVersion(updated)
                                ),
                                nowMs = System.currentTimeMillis()
                            )
                            s.copy(learnedMasqueCombos = nextCombos)
                        }
                    }
                }
                LogRepository.i("DiagnosticsFix", desc)
                SingleFixApplyOutcome(true, desc)
            }
        }
    }

    fun applySafeConnectionFix() {
        applyAllSafeDiagnosticFixes()
    }

    fun resetLocalPorts() {
        viewModelScope.launch {
            val (newSocks, newHttp) = SettingsMigrator.generateRandomPorts()
            settingsRepo.updateSettings {
                it.copy(
                    localSocksPort = newSocks,
                    localHttpPort = newHttp,
                    portsInitialized = true,
                    customPortsFixed = false
                )
            }
            vpnController.clearError()
            _uiMessage.value = "Reset local ports to $newSocks / $newHttp"
        }
    }

    fun updateSniFallbackList(list: List<String>) {
        updateSettings { it.copy(sniFallbackList = list) }
        _uiMessage.value = appCtx.getString(R.string.msg_sni_fallback_updated)
    }

    fun resetLearnedSettings() {
        viewModelScope.launch {
            settingsRepo.updateSettings { s ->
                app.novavpn.core.net.diag.NetworkKnowledgeStore.resetAll(s)
            }
            AetherCoreAdapter.clearAetherStateCacheFiles(File(appCtx.filesDir, "nova_core"))
            _uiMessage.value = appCtx.getString(R.string.msg_learned_settings_reset)
        }
    }

    fun switchToHevTunFallback() {
        viewModelScope.launch {
            settingsRepo.updateSettings {
                it.copy(tunEnginePreference = TunEnginePreference.HEV_SOCKS5_ONLY)
            }
            vpnController.clearError()
            _uiMessage.value = "Switched TUN engine to hev-socks5-tunnel"
            reconnectIfActive(forceFreshTunRebuild = true, useFreshScan = false)
        }
    }

    fun loadInstalledApps() {
        if (_installedApps.value.isNotEmpty()) return
        if (!appsLoading.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val pm = appCtx.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolved = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
                val list = resolved
                    .mapNotNull { info ->
                        val appInfo = info.activityInfo?.applicationInfo ?: return@mapNotNull null
                        val pkg = appInfo.packageName
                        if (pkg == appCtx.packageName) return@mapNotNull null
                        val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val label = pm.getApplicationLabel(appInfo).toString()
                        InstalledAppInfo(pkg, label, isSys)
                    }
                    .distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
                _installedApps.value = list
            } finally {
                appsLoading.set(false)
            }
        }
    }

    fun exportBackupJson(onReady: (String) -> Unit) {
        viewModelScope.launch {
            val raw = settingsRepo.exportBackupJson()
            onReady(raw)
        }
    }

    fun importBackupJson(raw: String) {
        viewModelScope.launch {
            settingsRepo.importBackupJson(raw)
                .onSuccess { _uiMessage.value = "Backup restored successfully" }
                .onFailure { _uiMessage.value = "Invalid backup JSON: ${it.message}" }
        }
    }

    fun checkForUpdates(currentVersion: String) {
        if (!updateCheckInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                _updateInfo.value = UpdateInfo(checking = true)
                val info = diagnosticsEngine.checkForUpdates(
                    currentVersion = currentVersion,
                    isTv = DevicePlatform.isTv(appCtx),
                    languageCode = activeLanguageCode()
                )
                settingsRepo.updateSettings {
                    it.copy(lastAutoUpdateCheckMs = System.currentTimeMillis())
                }
                _updateInfo.value = info
            } finally {
                updateCheckInFlight.set(false)
            }
        }
    }

    fun maybeAutoCheckUpdates3Days(currentVersion: String) {
        if (!autoUpdateCheckedThisLaunch.compareAndSet(false, true)) return
        if (!updateCheckInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(startupExceptionHandler) {
            try {
                val s = settingsRepo.getSettings()
                val now = System.currentTimeMillis()
                val intervalMs = 3L * 24 * 60 * 60 * 1000L
                if (now - s.lastAutoUpdateCheckMs < intervalMs) {
                    return@launch
                }
                settingsRepo.updateSettings { it.copy(lastAutoUpdateCheckMs = now) }
                val info = diagnosticsEngine.checkForUpdates(
                    currentVersion = currentVersion,
                    isTv = DevicePlatform.isTv(appCtx),
                    languageCode = resolveLanguageCode(s.language)
                )
                val snoozedForThisTag = info.latestTag != null &&
                    info.latestTag == s.snoozedUpdateTag &&
                    now < s.snoozedUpdateUntilMs
                if (info.updateAvailable && info.error == null && !snoozedForThisTag) {
                    _updateInfo.value = info.copy(isAutoPrompt = true)
                }
            } finally {
                updateCheckInFlight.set(false)
            }
        }
    }

    fun snoozeUpdatePrompt() {
        val current = _updateInfo.value
        val tag = current.latestTag
        val until = System.currentTimeMillis() + (3L * 24 * 60 * 60 * 1000L)
        _updateInfo.value = current.copy(isAutoPrompt = false)
        viewModelScope.launch {
            settingsRepo.updateSettings {
                it.copy(snoozedUpdateTag = tag, snoozedUpdateUntilMs = until)
            }
        }
    }

    fun dismissUpdatePrompt() {
        _updateInfo.value = _updateInfo.value.copy(isAutoPrompt = false)
    }

    fun downloadAndInstallUpdate() {
        val current = _updateInfo.value
        val url = current.apkDownloadUrl ?: return
        val name = current.apkAssetName ?: "nova-update.apk"
        if (!updateDownloadInFlight.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                _updateInfo.value = _updateInfo.value.copy(
                    downloading = true,
                    downloadProgress = 0f,
                    downloadError = null,
                    needsInstallPermission = false
                )
                val result = GitHubUpdater.downloadApk(
                    context = appCtx,
                    downloadUrl = url,
                    assetName = name,
                    expectedSizeBytes = current.apkSizeBytes,
                    expectedSha256 = current.expectedSha256,
                    onProgress = { pct ->
                        _updateInfo.value = _updateInfo.value.copy(downloadProgress = pct)
                    }
                )
                result.onSuccess { file ->
                    val launched = runCatching {
                        GitHubUpdater.launchInstallOrRequestPermission(appCtx, file)
                    }.getOrElse { err ->
                        val releaseLink = current.releaseUrl ?: GitHubUpdater.REPO_HTML_URL
                        val msg = "${err.message ?: "Failed to launch installer"} · $releaseLink"
                        _updateInfo.value = _updateInfo.value.copy(
                            downloading = false,
                            downloadedApkPath = file.absolutePath,
                            downloadError = msg
                        )
                        _uiMessage.value = msg
                        return@launch
                    }
                    _updateInfo.value = _updateInfo.value.copy(
                        downloading = false,
                        downloadProgress = 1f,
                        downloadedApkPath = file.absolutePath,
                        needsInstallPermission = !launched,
                        downloadError = null
                    )
                }.onFailure { err ->
                    _updateInfo.value = _updateInfo.value.copy(
                        downloading = false,
                        downloadError = err.message ?: "Download failed"
                    )
                }
            } finally {
                updateDownloadInFlight.set(false)
            }
        }
    }

    fun retryInstallDownloadedApk() {
        val current = _updateInfo.value
        val path = current.downloadedApkPath ?: return
        val file = File(path)
        if (!file.exists()) {
            _updateInfo.value = _updateInfo.value.copy(downloadedApkPath = null)
            return
        }
        val launched = runCatching {
            GitHubUpdater.launchInstallOrRequestPermission(appCtx, file)
        }.getOrElse { err ->
            val releaseLink = current.releaseUrl ?: GitHubUpdater.REPO_HTML_URL
            val msg = "${err.message ?: "Failed to launch installer"} · $releaseLink"
            _updateInfo.value = _updateInfo.value.copy(downloadError = msg)
            _uiMessage.value = msg
            return
        }
        _updateInfo.value = _updateInfo.value.copy(needsInstallPermission = !launched)
    }

    fun clearLogs() {
        LogRepository.clear()
    }

    fun clearUsageStats() {
        viewModelScope.launch {
            statsRepo.clearAll()
            _uiMessage.value = "Usage statistics cleared"
        }
    }

    fun prepareVpnIntent(): Intent? {
        val currentSettings = loadedSettings.value ?: settings.value
        return if (currentSettings.vpnMode == VpnMode.VPN) {
            runCatching { VpnService.prepare(appCtx) }.getOrNull()
        } else {
            null
        }
    }

    fun openVpnSystemSettings() {
        val launched = DevicePlatform.safeStartActivity(appCtx, Intent(Settings.ACTION_VPN_SETTINGS))
        if (!launched) {
            _uiMessage.value = appCtx.getString(R.string.msg_system_settings_unavailable)
        }
    }

    fun openSystemDateSettings() {
        val launched = DevicePlatform.safeStartActivity(appCtx, Intent(Settings.ACTION_DATE_SETTINGS))
        if (!launched) {
            _uiMessage.value = appCtx.getString(R.string.msg_system_settings_unavailable)
        }
    }

    fun openBatteryOptimizationSettings() {
        if (BatteryOptimizationPlanner.isIgnoringBatteryOptimizations(appCtx)) {
            _batteryOptimizationIgnored.value = true
            _uiMessage.value = appCtx.getString(R.string.msg_battery_already_exempt)
            return
        }
        val pkgUri = Uri.parse("package:${appCtx.packageName}")
        val intents = BatteryOptimizationPlanner.buildCandidateIntents(appCtx)
        for (intent in intents) {
            if (DevicePlatform.safeStartActivity(appCtx, intent)) return
        }
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
        if (!DevicePlatform.safeStartActivity(appCtx, fallback)) {
            _uiMessage.value = appCtx.getString(R.string.msg_battery_settings_unavailable)
        }
    }

    fun verifyBatteryOptimizationStatus() {
        val ignored = BatteryOptimizationPlanner.isIgnoringBatteryOptimizations(appCtx)
        _batteryOptimizationIgnored.value = ignored
        refreshBatteryOptimizationCheckIfPresent()
        val isXiaomi = BatteryOptimizationPlanner.isXiaomiOrHyperOs()
        val msgRes = when {
            ignored -> R.string.settings_battery_verify_ok
            isXiaomi && settings.value.xiaomiBatteryConfirmed -> R.string.settings_battery_verify_xiaomi_confirmed_ok
            isXiaomi -> R.string.settings_battery_verify_xiaomi_unknown
            else -> R.string.settings_battery_verify_failed
        }
        _uiMessage.value = appCtx.getString(msgRes)
    }

    fun confirmXiaomiBatterySteps() {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(xiaomiBatteryConfirmed = true) }
            refreshBatteryOptimizationCheckIfPresent()
            _uiMessage.value = appCtx.getString(R.string.msg_battery_xiaomi_confirmed_saved)
        }
    }

    fun openXiaomiAutoStartSettings() {
        val intents = BatteryOptimizationPlanner.resolveXiaomiAutoStartIntents(appCtx)
        for (intent in intents) {
            if (DevicePlatform.safeStartActivity(appCtx, intent)) return
        }
        _uiMessage.value = appCtx.getString(R.string.msg_battery_settings_unavailable)
    }

    fun openXiaomiPowerKeeperSettings() {
        val intents = BatteryOptimizationPlanner.resolveXiaomiBatterySaverIntents(appCtx)
        for (intent in intents) {
            if (DevicePlatform.safeStartActivity(appCtx, intent)) return
        }
        _uiMessage.value = appCtx.getString(R.string.msg_battery_settings_unavailable)
    }

    fun openAppBatteryDetailsSettings() {
        val intents = BatteryOptimizationPlanner.resolveXiaomiAppBatteryIntents(appCtx)
        for (intent in intents) {
            if (DevicePlatform.safeStartActivity(appCtx, intent)) return
        }
        _uiMessage.value = appCtx.getString(R.string.msg_battery_settings_unavailable)
    }

    fun openOemBackgroundSettings() {
        val intents = BatteryOptimizationPlanner.buildOemBackgroundIntents(appCtx)
        for (intent in intents) {
            if (DevicePlatform.safeStartActivity(appCtx, intent)) return
        }
        _uiMessage.value = appCtx.getString(R.string.msg_battery_settings_unavailable)
    }

    fun saveAutoConnectSettings(updated: AutoConnectSettings) {
        viewModelScope.launch {
            settingsRepo.updateSettings { it.copy(autoConnect = updated) }
            LogRepository.i(
                "AutoConnect",
                "AutoConnect settings saved: cellular=${updated.onCellular} wifi=${updated.onWifi} anyNetwork=${updated.onAnyNetwork} appLaunch=${updated.onAppLaunchEnabled} boot=${updated.startOnBoot}"
            )
            app.novavpn.service.AutoConnectCoordinator.sync(appCtx, updated)
            val readBack = settingsRepo.getSettings().autoConnect
            if (readBack != updated) {
                LogRepository.w("AutoConnect", "AutoConnect settings readback mismatch! Saved=$updated ReadBack=$readBack")
            }
            vpnController.checkAutoConnectRules()
        }
    }

    fun userStoppedAtMs(): Long = vpnController.userStoppedAtMs

    suspend fun testAutoConnectRules(draft: AutoConnectSettings): app.novavpn.service.AutoConnectDecision {
        return vpnController.evaluateAutoConnectPreview(draft)
    }

    fun retryPreferredRouteAfterUnstable() {
        vpnController.retryPreferredRouteAfterUnstable()
    }

    companion object {
        val ALL_SETTINGS_SECTION_KEYS = listOf(
            "connection",
            "network",
            "appearance",
            "privacy",
            "updates",
            "about"
        )

        internal fun isSafeAutomaticDiagnosticFix(action: DiagnosticFixAction): Boolean =
            action in setOf(
                DiagnosticFixAction.APPLY_IRAN_DAT_PRESET,
                DiagnosticFixAction.ENFORCE_IPV6_DROP,
                DiagnosticFixAction.SWITCH_DNS_DOH,
                DiagnosticFixAction.APPLY_PROBED_MTU,
                DiagnosticFixAction.CLEAR_STALE_GATEWAY_RECONNECT,
                DiagnosticFixAction.REPLACE_BLOCKED_SNI
            )

        internal fun applyProfileFixForFinding(
            profile: VpnProfile,
            action: DiagnosticFixAction,
            fixValue: String?,
            isFa: Boolean = false
        ): Pair<VpnProfile, String>? = when (action) {
            DiagnosticFixAction.APPLY_IRAN_DAT_PRESET -> {
                val updated = GeoResourceRepository.applyIranDatSuggestionToProfile(profile)
                val msg = if (isFa) {
                    "قوانین iran.dat اعمال شد (block: geosite:ads، direct: geosite:ir, geosite:other)."
                } else {
                    "Applied iran.dat preset (block: geosite:ads, direct: geosite:ir, geosite:other)."
                }
                updated to msg
            }
            DiagnosticFixAction.ENFORCE_IPV6_DROP -> {
                val updated = profile.copy(ipv6Enabled = false)
                val msg = if (isFa) {
                    "IPv6 روی پروفایل خاموش شد؛ TUN مسیر ::/0 را گرفته و در موتور مسدود می‌کند."
                } else {
                    "Disabled IPv6 egress so TUN captures ::/0 and drops IPv6 inside the engine."
                }
                updated to msg
            }
            DiagnosticFixAction.SWITCH_DNS_DOH -> {
                val updated = profile.copy(
                    dnsMode = DnsMode.DOH,
                    customDnsPrimary = "https://cloudflare-dns.com/dns-query",
                    customDnsSecondary = "1.1.1.1"
                )
                val msg = if (isFa) {
                    "حالت DNS به DoH کلودفلر تغییر یافت."
                } else {
                    "Switched DNS mode to Cloudflare DoH."
                }
                updated to msg
            }
            DiagnosticFixAction.APPLY_PROBED_MTU -> {
                val parsedMtu = fixValue?.toIntOrNull()?.coerceIn(576, 1500) ?: 1280
                val updated = profile.copy(mtu = parsedMtu)
                val msg = if (isFa) {
                    "مقدار MTU پروفایل به $parsedMtu تغییر یافت."
                } else {
                    "Updated profile MTU to $parsedMtu."
                }
                updated to msg
            }
            DiagnosticFixAction.REPLACE_BLOCKED_SNI -> {
                val newSni = fixValue?.trim()?.takeIf { it.isNotEmpty() } ?: VpnProfile.DEFAULT_MASQUE_SNI
                val updated = profile.copy(masqueSni = newSni)
                val msg = if (isFa) {
                    "SNI فعال برای این شبکه: $newSni — جایگزین شد"
                } else {
                    "Active SNI for this network: $newSni — replaced"
                }
                updated to msg
            }
            else -> null
        }

        internal fun formatFixAllSummary(fixedCount: Int, manualCount: Int, isFa: Boolean): String =
            if (isFa) {
                "$fixedCount مورد رفع شد، $manualCount مورد نیاز به اقدام دستی دارد"
            } else {
                "$fixedCount fixed, $manualCount need manual action"
            }

        internal fun resolveSpeedTestTunnelProxy(
            status: VpnRuntimeStatus,
            controllerAuth: SessionProxyAuth?,
            firefoxProxyPort: Int? = null
        ): Pair<Int?, SessionProxyAuth?> {
            val isConnected = status.state == VpnState.CONNECTED || status.state == VpnState.DEGRADED
            if (!isConnected) return null to null
            val isFx = status.isFirefoxSession || RouteChain.isFirefoxRoute(status.activeRoute)
            val port = if (isFx) {
                firefoxProxyPort?.takeIf { it in 1..65535 }
                    ?: status.tunnelSocksPort.takeIf { it in 1..65535 }
                    ?: status.socksPort.takeIf { it in 1..65535 }
            } else {
                status.tunnelSocksPort.takeIf { it in 1..65535 }
                    ?: status.socksPort.takeIf { it in 1..65535 }
            }
            val auth = if (port != null && !isFx && status.tunnelSocksUsesAuth) {
                controllerAuth ?: run {
                    val user = status.sessionProxyUser?.takeIf { it.isNotBlank() }
                    val pass = status.sessionProxyPass?.takeIf { it.isNotBlank() }
                    if (user != null && pass != null) SessionProxyAuth(user, pass) else null
                }
            } else {
                null
            }
            return port to auth
        }
    }
}
