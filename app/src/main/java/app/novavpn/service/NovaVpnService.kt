package app.novavpn.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.novavpn.NovaVpnApplication
import app.novavpn.ServiceLocator
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.reconnect.ReconnectActionType
import app.novavpn.core.reconnect.ReconnectDecision
import app.novavpn.core.reconnect.ReconnectStateMachine
import app.novavpn.core.runCatchingCancellable
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.SingBoxWatchdog
import app.novavpn.core.tun.SmartAutoCandidate
import app.novavpn.core.tun.SmartAutoScorer
import app.novavpn.core.tun.SplitTunnelPlanner
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.shortTag
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnState
import app.novavpn.domain.routing.GeoDatParser
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class NovaVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var coreManager: CoreProcessManager
    private lateinit var tunManager: TunEngineManager
    private lateinit var coordinator: TunnelLifecycleCoordinator
    private val reconnectMachine = ReconnectStateMachine()
    private val singBoxWatchdog = SingBoxWatchdog()

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var sessionStartMs: Long = 0L

    @Volatile
    private var connectStartedElapsedMs: Long = 0L

    @Volatile
    private var latestCompiledGeo: GeoDatParser.CompiledProfileGeoRules = GeoDatParser.CompiledProfileGeoRules()

    @Volatile
    private var latestProbeReady: CoreProbeOutcome.Ready? = null

    @Volatile
    private var currentConnectedRoute: RouteChain? = null

    @Volatile
    private var currentConnectedTunEngine: TunEngineType = TunEngineType.NONE

    @Volatile
    private var pendingFailoverExcludedRoutes: Set<RouteChain> = emptySet()

    @Volatile
    private var activePhysicalNetwork: Network? = null

    private var telemetryJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var pauseAutoStopJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var pausedNetworkGuard: PausedNetworkMonitorController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val openPendingIntent: PendingIntent by lazy {
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val disconnectPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            1,
            Intent(this, NovaVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val pausePendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            2,
            Intent(this, NovaVpnService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private val resumePendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            3,
            Intent(this, NovaVpnService::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onCreate() {
        super.onCreate()
        ServiceLocator.init(applicationContext)
        NovaVpnApplication.createNotificationChannels(this)
        tunManager = TunEngineManager(applicationContext).apply {
            setSingBoxFatalErrorListener { reason -> singBoxWatchdog.reportFailure(reason) }
        }
        coreManager = CoreProcessManager(
            context = applicationContext,
            scope = serviceScope,
            onUnexpectedExit = { exitCode, binaryName ->
                if (!coordinator.isUserStopping) {
                    if (coordinator.isPaused) {
                        LogRepository.i("NovaVpnService", "Paused core $binaryName exited ($exitCode); stopping service")
                        serviceScope.launch {
                            coordinator.stop(DropReason.CORE_EXITED, errorMessage = null, stopService = true)
                        }
                    } else if (coordinator.state == VpnState.CONNECTED) {
                        LogRepository.w("NovaVpnService", "Unexpected exit of $binaryName ($exitCode)")
                        val decision = reconnectMachine.onCoreDied()
                        serviceScope.launch { handleReconnectDecision(decision) }
                    }
                }
            },
            onFatalTunnelError = { summary ->
                if (!coordinator.isUserStopping) {
                    if (coordinator.isPaused) {
                        LogRepository.i("NovaVpnService", "Paused core fatal error ($summary); stopping service")
                        serviceScope.launch {
                            coordinator.stop(DropReason.CORE_EXITED, errorMessage = null, stopService = true)
                        }
                    } else if (coordinator.state == VpnState.CONNECTED) {
                        LogRepository.w("NovaVpnService", "Fatal tunnel error ($summary); triggering immediate reconnect")
                        // The cached gateway/endpoint just died: make the next connect skip the stale cache.
                        serviceScope.launch {
                            runCatching {
                                val redacted = app.novavpn.domain.validation.InputValidators.redactSensitiveForLog(summary)
                                ServiceLocator.settingsRepository.updateSettings {
                                    it.copy(lastConnectFailed = true, lastConnectError = redacted)
                                }
                            }
                        }
                        val decision = reconnectMachine.onCoreDied()
                        serviceScope.launch { handleReconnectDecision(decision) }
                    }
                }
            }
        )
        coordinator = TunnelLifecycleCoordinator(createLifecycleOps())
        pausedNetworkGuard = PausedNetworkMonitorController(
            scope = serviceScope,
            snapshotProvider = {
                PausedNetworkPolicy.capturePhysicalNetworkSnapshot(
                    getSystemService(ConnectivityManager::class.java)
                )
            },
            onConfirmedNetworkChange = { reason ->
                stopPausedCoreOnNetworkChange(reason)
            }
        )
        registerDefaultPhysicalNetworkCallback()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat(buildNotification(getString(R.string.status_connecting), isPaused = false))

        when (intent?.action) {
            ACTION_START -> {
                val fresh = intent.getBooleanExtra(EXTRA_FRESH_SCAN, false)
                val forceFreshTun = intent.getBooleanExtra(EXTRA_FORCE_FRESH_TUN, false)
                pendingFailoverExcludedRoutes = emptySet()
                reconnectJob?.cancel()
                reconnectJob = null
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    when {
                        coordinator.state == VpnState.CONNECTED ||
                            coordinator.state == VpnState.RECONNECTING ||
                            (forceFreshTun && (coordinator.state == VpnState.PAUSED || coordinator.state == VpnState.CONNECTING)) -> {
                            coordinator.reconnect(
                                useFreshScan = fresh,
                                keepTunOpen = !forceFreshTun && settings.keepTunOnReconnect,
                                forceFreshStart = forceFreshTun
                            )
                        }
                        coordinator.state != VpnState.CONNECTING -> {
                            coordinator.start(useFreshScan = fresh)
                        }
                    }
                }
            }
            ACTION_STOP -> {
                cancelBackgroundJobs()
                coordinator.requestStop()
                coreManager.forceAbort()
                serviceScope.launch {
                    coordinator.stop(DropReason.USER_DISCONNECTED, errorMessage = null, stopService = true)
                }
            }
            ACTION_PAUSE -> {
                reconnectJob?.cancel()
                reconnectJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                serviceScope.launch {
                    coordinator.pause()
                }
            }
            ACTION_RESUME -> {
                serviceScope.launch {
                    coordinator.resume()
                }
            }
            null -> {
                // Service restarted by OS (START_STICKY)
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (settings.wasVpnActiveBeforeKill) {
                        LogRepository.i("NovaVpnService", "Restoring tunnel after process kill")
                        coordinator.start(useFreshScan = false)
                    } else {
                        stopForegroundAndSelf()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        super.onRevoke()
        LogRepository.w("NovaVpnService", "VPN permission revoked by system")
        cancelBackgroundJobs()
        coordinator.requestStop()
        coreManager.forceAbort()
        serviceScope.launch {
            coordinator.stop(
                reason = DropReason.VPN_REVOKED,
                errorMessage = "VPN permission was revoked or replaced by another VPN app.",
                suggestedFix = SuggestedFixAction.GRANT_VPN_PERMISSION,
                stopService = true
            )
        }
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        cancelBackgroundJobs()
        releaseLocks()
        val fdToClose = tunInterface
        tunInterface = null
        serviceScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                runCatchingCancellable { tunManager.stopTun() }
                runCatchingCancellable { fdToClose?.close() }
                runCatchingCancellable { coreManager.stopAll() }
            }
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    private fun acquireConnectingLocks() {
        if (wakeLock?.isHeld != true) {
            runCatching {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaVpn:CoreWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire(120_000L)
                }
            }
        }
        if (wifiLock?.isHeld != true) {
            runCatching {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "NovaVpn:WifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWakeLockOnly() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun releaseLocks() {
        releaseWakeLockOnly()
        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }
        wifiLock = null
    }

    private fun cancelBackgroundJobs() {
        singBoxWatchdog.cancel()
        pauseAutoStopJob?.cancel()
        pauseAutoStopJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        networkDebounceJob?.cancel()
        networkDebounceJob = null
        if (::pausedNetworkGuard.isInitialized) {
            pausedNetworkGuard.onResumedOrStopped()
        }
    }

    private fun createLifecycleOps(): TunnelLifecycleCoordinator.Ops {
        val controller = ServiceLocator.vpnController
        val settingsRepo = ServiceLocator.settingsRepository
        val orchestrator = ServiceLocator.tunnelOrchestrator

        return object : TunnelLifecycleCoordinator.Ops {
            override suspend fun onConnecting() {
                singBoxWatchdog.resetForConnect()
                pauseAutoStopJob?.cancel()
                pauseAutoStopJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                connectStartedElapsedMs = SystemClock.elapsedRealtime()
                latestProbeReady = null
                acquireConnectingLocks()
                val settings = settingsRepo.getSettings()
                val profile = settingsRepo.getActiveProfile()
                reconnectMachine.updateConfig(settings.preferLastGoodGateway, profile.pingFailureLimit)

                controller.updateSessionProxyAuth(null)
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.CONNECTING,
                        activeProfileName = profile.name,
                        activeRoute = profile.routeChain,
                        activeProtocol = profile.aetherProtocol,
                        errorMessage = null,
                        suggestedFix = SuggestedFixAction.NONE,
                        smartAutoDecisionReason = null,
                        sessionProxyUser = null,
                        sessionProxyPass = null
                    )
                }
                updateNotification(getString(R.string.status_connecting), isPaused = false)
            }

            override suspend fun startCoreAndProbe(
                useFreshScan: Boolean,
                isUserStopping: () -> Boolean
            ): TunnelLifecycleCoordinator.CoreStepResult {
                val settings = settingsRepo.getSettings()
                val profile = settingsRepo.getActiveProfile()
                val networkKey = ConnectivityHelper.currentNetworkKey(applicationContext)

                val excluded = pendingFailoverExcludedRoutes
                val outcome = orchestrator.startCoreAndProbe(
                    coreManager = coreManager,
                    settings = settings,
                    profile = profile,
                    networkKey = networkKey,
                    useFreshScan = useFreshScan,
                    isCancelled = isUserStopping,
                    onProbeProgress = { label -> controller.updateSmartProbeStatus(label) },
                    verifyHttpsAfterCoreStart = true,
                    allowCrossRouteFallback = excluded.isNotEmpty(),
                    excludedRoutesOnFailover = excluded
                )

                return when (outcome) {
                    is CoreProbeOutcome.Ready -> {
                        latestCompiledGeo = outcome.compiledGeoRules
                        latestProbeReady = outcome
                        TunnelLifecycleCoordinator.CoreStepResult.Ready(
                            route = outcome.route,
                            socksPort = outcome.socksPort,
                            httpPort = outcome.httpPort,
                            auth = outcome.auth,
                            pingMs = outcome.initialPingMs
                        )
                    }
                    is CoreProbeOutcome.Failure -> {
                        latestCompiledGeo = GeoDatParser.CompiledProfileGeoRules()
                        latestProbeReady = null
                        TunnelLifecycleCoordinator.CoreStepResult.Failed(
                            reason = outcome.dropReason,
                            errorMessage = outcome.errorMessage,
                            suggestedFix = outcome.suggestedFix
                        )
                    }
                }
            }

            override suspend fun hasTunOpen(): Boolean = tunInterface != null

            override suspend fun probeCoreAlive(socksPort: Int, auth: SessionProxyAuth?): Boolean {
                val ok = ServiceLocator.diagnosticsEngine
                    .verifyRealHttpsConnectivity(socksPort, auth, timeoutMs = 2_000L)
                    .isSuccess
                if (!ok) {
                    LogRepository.i("NovaVpnService", "Paused core SOCKS probe failed; starting fresh")
                }
                return ok
            }

            override suspend fun openAndStartTun(
                socksPort: Int,
                auth: SessionProxyAuth?
            ): TunnelLifecycleCoordinator.TunStepResult {
                val settings = settingsRepo.getSettings()
                val profile = settingsRepo.getActiveProfile()

                var pfd = tunInterface
                var createdHere = false
                if (pfd == null) {
                    val builtResult = buildVpnInterface(settings, profile)
                    if (builtResult.isFailure) {
                        val err = builtResult.exceptionOrNull()
                        val reason = if (err is IllegalArgumentException) DropReason.INVALID_CONFIG else DropReason.TUN_START_FAILED
                        val fix = if (err is IllegalArgumentException) SuggestedFixAction.NONE else SuggestedFixAction.GRANT_VPN_PERMISSION
                        return TunnelLifecycleCoordinator.TunStepResult.Failed(
                            reason = reason,
                            errorMessage = err?.message ?: "Failed to establish VpnService interface",
                            suggestedFix = fix
                        )
                    }
                    pfd = builtResult.getOrThrow()
                    tunInterface = pfd
                    createdHere = true
                    refreshUnderlyingNetworks()
                }

                val tunStartMs = SystemClock.elapsedRealtime()
                val geo = latestCompiledGeo
                val effectiveRoute = latestProbeReady?.route ?: profile.routeChain
                val tunRes = tunManager.startTun(
                    tunInterface = pfd,
                    socksPort = socksPort,
                    auth = auth,
                    profile = profile,
                    preference = settings.tunEnginePreference,
                    extraDirectCidrs = geo.directCidrs,
                    extraDirectDomains = geo.directDomains,
                    extraBlockCidrs = geo.blockCidrs,
                    extraBlockDomains = geo.blockDomains,
                    settings = settings,
                    effectiveRoute = effectiveRoute,
                    debugConnections = settings.debugConnections,
                    protectFd = ::protect
                )
                if (tunRes.isFailure) {
                    if (createdHere) {
                        runCatching { pfd.close() }
                        tunInterface = null
                    }
                    return TunnelLifecycleCoordinator.TunStepResult.Failed(
                        reason = DropReason.TUN_START_FAILED,
                        errorMessage = tunRes.exceptionOrNull()?.message ?: "TUN engine failed",
                        suggestedFix = SuggestedFixAction.SWITCH_TO_HEV_TUN
                    )
                }

                val tunEngine = tunRes.getOrThrow()
                val startDetails = tunManager.lastStartDetails
                if (startDetails?.fellBackFromSingBox == true) {
                    singBoxWatchdog.markFallbackAlreadyHandled()
                    controller.emitUserNotice(getString(R.string.tun_singbox_fallback_notice))
                }
                LogRepository.i("Timing", "TUN ($tunEngine) started in ${SystemClock.elapsedRealtime() - tunStartMs}ms")
                return TunnelLifecycleCoordinator.TunStepResult.Ready(tunEngine)
            }

            override suspend fun stopTunOnly(closeTunFd: Boolean) {
                singBoxWatchdog.cancel()
                runCatchingCancellable { tunManager.stopTun() }
                if (closeTunFd) {
                    val fd = tunInterface
                    tunInterface = null
                    runCatching { fd?.close() }
                }
            }

            override suspend fun stopAllCoreAndTun() {
                singBoxWatchdog.cancel()
                runCatchingCancellable { tunManager.stopTun() }
                val fd = tunInterface
                tunInterface = null
                runCatching { fd?.close() }
                runCatchingCancellable { coreManager.stopAll() }
            }

            override suspend fun onConnected(
                route: RouteChain,
                tunEngine: TunEngineType,
                socksPort: Int,
                httpPort: Int?,
                auth: SessionProxyAuth?,
                pingMs: Int?,
                resumed: Boolean
            ) {
                pauseAutoStopJob?.cancel()
                pauseAutoStopJob = null
                pausedNetworkGuard.onResumedOrStopped()
                releaseWakeLockOnly()
                val settings = settingsRepo.getSettings()
                val profile = settingsRepo.getActiveProfile()
                val totalStart = connectStartedElapsedMs
                connectStartedElapsedMs = 0L
                val probeMeta = latestProbeReady
                latestProbeReady = null
                if (!resumed && totalStart > 0L) {
                    val elapsedMs = SystemClock.elapsedRealtime() - totalStart
                    val summary = app.novavpn.core.tun.TunnelStartOrchestrator.formatConnectSummary(
                        route = route,
                        carrier = probeMeta?.carrierLabel?.ifBlank { profile.aetherProtocol.name } ?: profile.aetherProtocol.name,
                        usedSavedEndpoint = probeMeta?.usedSavedEndpoint ?: false,
                        usedQuickCache = probeMeta?.usedQuickCache ?: false,
                        winningCandidate = probeMeta?.winningCandidate ?: route.name,
                        timeToConnectedMs = elapsedMs
                    )
                    LogRepository.i("ConnectSummary", summary)
                }
                val startDetails = tunManager.lastStartDetails
                val fallbackPart = if (startDetails?.fellBackFromSingBox == true) {
                    ", fallbackFrom=singbox, reason=${startDetails.fallbackReason ?: "unavailable"}"
                } else {
                    ""
                }
                LogRepository.i(
                    "ConnectBreakdown",
                    "engine=${tunEngine.shortTag()}, engineStartMs=${startDetails?.startDurationMs ?: 0L}$fallbackPart"
                )
                if (!resumed && sessionStartMs > 0L) {
                    // Preserve completed segment stats when switching cores/engines mid-session
                    recordActiveSessionIfNeeded(DropReason.NETWORK_SWITCHED)
                }
                settingsRepo.setVpnActiveState(true)
                reconnectMachine.reset()
                if (!resumed || sessionStartMs == 0L) {
                    sessionStartMs = System.currentTimeMillis()
                }
                currentConnectedRoute = route
                currentConnectedTunEngine = tunEngine
                refreshUnderlyingNetworks()
                controller.updateSessionProxyAuth(auth)
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.CONNECTED,
                        activeProfileName = profile.name,
                        activeRoute = route,
                        activeProtocol = profile.aetherProtocol,
                        activeTunEngine = tunEngine,
                        pingMs = pingMs ?: it.pingMs,
                        smartProbeStatus = null,
                        smartAutoDecisionReason = probeMeta?.smartAutoDecisionReason ?: it.smartAutoDecisionReason,
                        reconnectAttempt = 0,
                        socksPort = socksPort,
                        httpPort = httpPort,
                        lanShareActive = settings.shareProxyOnLan,
                        sessionProxyUser = auth?.username,
                        sessionProxyPass = auth?.password,
                        errorMessage = null,
                        suggestedFix = SuggestedFixAction.NONE
                    )
                }
                val isSlowRoute = route in setOf(
                    RouteChain.PSIPHON_ONLY,
                    RouteChain.AETHER_PSIPHON,
                    RouteChain.TOR_ONLY,
                    RouteChain.AETHER_TOR
                )
                val effectivePingLimit = if (isSlowRoute) maxOf(profile.pingFailureLimit, 5) else profile.pingFailureLimit
                reconnectMachine.updateConfig(settings.preferLastGoodGateway, effectivePingLimit)
                updateNotification(getString(R.string.status_connected) + " · ${route.name}", isPaused = false)
                startTelemetryLoop(profile, socksPort, auth, tunEngine, route)
                if (tunEngine == TunEngineType.SING_BOX_LIBBOX && !singBoxWatchdog.hasAttemptedFallback()) {
                    singBoxWatchdog.start(serviceScope) { reason ->
                        if (coordinator.state != VpnState.CONNECTED ||
                            coordinator.isUserStopping ||
                            coordinator.isPaused ||
                            tunManager.activeEngineType != TunEngineType.SING_BOX_LIBBOX
                        ) {
                            return@start
                        }
                        val fd = tunInterface?.fd ?: -1
                        if (fd < 0) return@start
                        val switchRes = tunManager.switchFromSingBoxToHev(
                            tunFd = fd,
                            socksPort = socksPort,
                            auth = auth,
                            profile = profile,
                            effectiveRoute = route,
                            settings = settings,
                            debugConnections = settings.debugConnections,
                            reason = reason,
                            extraDirectCidrs = latestCompiledGeo.directCidrs,
                            extraDirectDomains = latestCompiledGeo.directDomains,
                            extraBlockCidrs = latestCompiledGeo.blockCidrs,
                            extraBlockDomains = latestCompiledGeo.blockDomains,
                            protectFd = ::protect
                        )
                        switchRes.onSuccess { hevDetails ->
                            currentConnectedTunEngine = TunEngineType.HEV_SOCKS5_TUNNEL
                            LogRepository.i(
                                "ConnectBreakdown",
                                "engine=hev, engineStartMs=${hevDetails.startDurationMs}, fallbackFrom=singbox, reason=${hevDetails.fallbackReason ?: reason}"
                            )
                            controller.updateRuntimeStatus { it.copy(activeTunEngine = TunEngineType.HEV_SOCKS5_TUNNEL) }
                            controller.emitUserNotice(getString(R.string.tun_singbox_fallback_notice))
                            startTelemetryLoop(profile, socksPort, auth, TunEngineType.HEV_SOCKS5_TUNNEL, route)
                        }.onFailure { err ->
                            LogRepository.e("NovaVpnService", "Watchdog fallback to hev failed: ${err.message}")
                            val decision = reconnectMachine.onRouteStalled(DropReason.TUN_START_FAILED)
                            handleReconnectDecision(decision)
                        }
                    }
                }
                LogRepository.i("NovaVpnService", if (resumed) "TUN interface resumed" else "VPN connected via $route ($tunEngine)")
            }

            override suspend fun onPaused() {
                singBoxWatchdog.cancel()
                releaseLocks()
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.PAUSED,
                        activeTunEngine = TunEngineType.NONE,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L
                    )
                }
                updateNotification(getString(R.string.status_paused_tap_to_resume), isPaused = true)
                pausedNetworkGuard.onPauseStarted(
                    PausedNetworkPolicy.capturePhysicalNetworkSnapshot(
                        getSystemService(ConnectivityManager::class.java)
                    )
                )
                LogRepository.i("NovaVpnService", "TUN interface paused (direct traffic bypass active; core kept alive)")
                pauseAutoStopJob?.cancel()
                val timeoutMinutes = settingsRepo.getSettings().pauseAutoStopMinutes
                if (timeoutMinutes > 0) {
                    pauseAutoStopJob = serviceScope.launch {
                        delay(timeoutMinutes * 60_000L)
                        if (coordinator.isPaused && !coordinator.isUserStopping) {
                            LogRepository.i("NovaVpnService", "Paused core auto-stopped after $timeoutMinutes min")
                            coordinator.stop(DropReason.USER_DISCONNECTED, errorMessage = null, stopService = true)
                        }
                    }
                }
            }

            override suspend fun onStopped(
                reason: DropReason,
                errorMessage: String?,
                suggestedFix: SuggestedFixAction,
                stopService: Boolean
            ) {
                singBoxWatchdog.cancel()
                pauseAutoStopJob?.cancel()
                pauseAutoStopJob = null
                pausedNetworkGuard.onResumedOrStopped()
                releaseLocks()
                connectStartedElapsedMs = 0L
                latestProbeReady = null
                latestCompiledGeo = GeoDatParser.CompiledProfileGeoRules()
                settingsRepo.setVpnActiveState(false)
                controller.updateSessionProxyAuth(null)

                recordActiveSessionIfNeeded(reason)
                currentConnectedRoute = null
                currentConnectedTunEngine = TunEngineType.NONE

                controller.updateRuntimeStatus {
                    it.copy(
                        state = if (errorMessage != null) VpnState.ERROR else VpnState.DISCONNECTED,
                        activeTunEngine = TunEngineType.NONE,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L,
                        smartProbeStatus = null,
                        lastDropReason = reason,
                        errorMessage = errorMessage,
                        suggestedFix = suggestedFix,
                        sessionProxyUser = null,
                        sessionProxyPass = null
                    )
                }
                if (stopService) {
                    stopForegroundAndSelf()
                }
            }
        }
    }

    private fun startTelemetryLoop(
        profile: VpnProfile,
        socksPort: Int,
        auth: SessionProxyAuth?,
        tunEngine: TunEngineType,
        resolvedRoute: RouteChain
    ) {
        telemetryJob?.cancel()
        val controller = ServiceLocator.vpnController
        val diagnostics = ServiceLocator.diagnosticsEngine
        val isSlowRoute = resolvedRoute in setOf(
            RouteChain.PSIPHON_ONLY,
            RouteChain.AETHER_PSIPHON,
            RouteChain.TOR_ONLY,
            RouteChain.AETHER_TOR
        )
        val probeTimeoutMs = if (isSlowRoute) 25_000L else 9_000L
        val aliveDataWindowMs = if (isSlowRoute) 20_000L else 5_000L

        telemetryJob = serviceScope.launch {
            var lastUidRx = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
            var lastUidTx = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
            val startUidRx = lastUidRx
            val startUidTx = lastUidTx

            var lastHevRx = -1L
            var lastHevTx = -1L
            var totalHevDown = 0L
            var totalHevUp = 0L
            var stallSince = 0L
            var stallTicks = 0
            var lastRecycle = 0L
            var hevRecycledOnce = false
            var tunSwitchAttempted = false
            var lastRxAtMs = SystemClock.elapsedRealtime()
            var tick = 0

            // Fetch exit IP asynchronously (with retries for slow Psiphon/Tor links)
            launch {
                val maxAttempts = if (isSlowRoute) 3 else 1
                for (attempt in 1..maxAttempts) {
                    val geo = diagnostics.fetchExitIpInfo(socksPort, auth)
                    if (geo != null) {
                        controller.updateRuntimeStatus {
                            it.copy(exitIp = geo.ip, exitCountryCode = geo.countryCode, exitCity = geo.city)
                        }
                        break
                    }
                    if (attempt < maxAttempts) delay(3_000L)
                }
            }

            var latestDownBps = 0L
            var latestRxAtMs = lastRxAtMs
            var pingProbeJob: Job? = null
            val powerManager = getSystemService(PowerManager::class.java)

            while (isActive && !coordinator.isPaused && !coordinator.isUserStopping) {
                delay(1000)
                tick++
                val now = SystemClock.elapsedRealtime()

                val hevStats = if (tunEngine == TunEngineType.HEV_SOCKS5_TUNNEL) {
                    tunManager.getHevStats()?.takeIf { it.size >= 4 }
                } else null

                val downBps: Long
                val upBps: Long
                val totalDown: Long
                val totalUp: Long

                if (hevStats != null) {
                    val rawTx = hevStats[1].coerceAtLeast(0L)
                    val rawRx = hevStats[3].coerceAtLeast(0L)
                    if (lastHevTx < 0L || rawTx < lastHevTx || rawRx < lastHevRx) {
                        lastHevTx = rawTx
                        lastHevRx = rawRx
                    }
                    upBps = (rawTx - lastHevTx).coerceAtLeast(0L)
                    downBps = (rawRx - lastHevRx).coerceAtLeast(0L)
                    lastHevTx = rawTx
                    lastHevRx = rawRx
                    totalHevDown += downBps
                    totalHevUp += upBps
                    totalDown = totalHevDown
                    totalUp = totalHevUp
                } else {
                    val nowRx = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
                    val nowTx = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
                    downBps = (nowRx - lastUidRx).coerceAtLeast(0L)
                    upBps = (nowTx - lastUidTx).coerceAtLeast(0L)
                    lastUidRx = nowRx
                    lastUidTx = nowTx
                    totalDown = (nowRx - startUidRx).coerceAtLeast(0L)
                    totalUp = (nowTx - startUidTx).coerceAtLeast(0L)
                }
                latestDownBps = downBps

                if (downBps > 0L) {
                    lastRxAtMs = now
                    latestRxAtMs = now
                    stallSince = 0L
                    stallTicks = 0
                } else if (upBps > 0L && coordinator.state == VpnState.CONNECTED) {
                    if (stallSince == 0L) stallSince = now
                    stallTicks++
                }

                // Mid-session TUN / core stall recovery for BOTH hev and sing-box
                if (stallSince != 0L && now - stallSince >= 9_000L && stallTicks >= 5 && pingProbeJob?.isActive != true) {
                    refreshUnderlyingNetworks()
                    pingProbeJob = launch {
                        val result = diagnostics.verifyRealHttpsConnectivity(socksPort, auth, probeTimeoutMs)
                        if (coordinator.isPaused || coordinator.isUserStopping) return@launch
                        if (result.isSuccess) {
                            reconnectMachine.onPingSucceeded()
                            controller.updateRuntimeStatus { it.copy(pingMs = result.getOrNull()) }
                            if (tunEngine == TunEngineType.HEV_SOCKS5_TUNNEL && !hevRecycledOnce && now - stallSince >= 12_000L) {
                                val fd = tunInterface?.fd ?: -1
                                if (fd >= 0 && tunManager.recycleHevIfActive(fd)) {
                                    hevRecycledOnce = true
                                    lastHevTx = -1L
                                    lastHevRx = -1L
                                    lastRecycle = SystemClock.elapsedRealtime()
                                    stallSince = 0L
                                    stallTicks = 0
                                }
                            }
                        } else {
                            val decision = reconnectMachine.onRouteStalled(DropReason.PING_TIMEOUT)
                            serviceScope.launch { handleReconnectDecision(decision) }
                            telemetryJob?.cancel()
                        }
                    }
                } else if (stallSince != 0L &&
                    now - stallSince >= 16_000L &&
                    stallTicks >= 8 &&
                    now - lastRecycle >= 45_000L
                ) {
                    val fd = tunInterface?.fd ?: -1
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (tunEngine == TunEngineType.HEV_SOCKS5_TUNNEL && fd >= 0) {
                        if (!hevRecycledOnce) {
                            LogRepository.w(
                                "NovaVpnService",
                                "hev TUN data stall (${(now - stallSince) / 1000}s TX with 0 RX); hot-recycling hev-socks5-tunnel"
                            )
                            lastRecycle = now
                            hevRecycledOnce = true
                            stallSince = 0L
                            stallTicks = 0
                            if (tunManager.recycleHevIfActive(fd)) {
                                lastHevTx = -1L
                                lastHevRx = -1L
                            }
                        } else if (!tunSwitchAttempted && SingBoxTunEngine.isAvailable()) {
                            tunSwitchAttempted = true
                            lastRecycle = now
                            stallSince = 0L
                            stallTicks = 0
                            val promoted = tunManager.switchFromHevToSingBox(
                                tunFd = fd,
                                socksPort = socksPort,
                                auth = auth,
                                profile = profile,
                                effectiveRoute = resolvedRoute,
                                settings = settings,
                                debugConnections = settings.debugConnections,
                                reason = "hev persistent stall after recycle",
                                extraDirectCidrs = latestCompiledGeo.directCidrs,
                                extraDirectDomains = latestCompiledGeo.directDomains,
                                extraBlockCidrs = latestCompiledGeo.blockCidrs,
                                extraBlockDomains = latestCompiledGeo.blockDomains,
                                protectFd = ::protect
                            )
                            if (promoted.isSuccess) {
                                currentConnectedTunEngine = TunEngineType.SING_BOX_LIBBOX
                                controller.updateRuntimeStatus { it.copy(activeTunEngine = TunEngineType.SING_BOX_LIBBOX) }
                                controller.emitUserNotice(getString(R.string.tun_hev_fallback_singbox_notice))
                                startTelemetryLoop(profile, socksPort, auth, TunEngineType.SING_BOX_LIBBOX, resolvedRoute)
                                return@launch
                            } else {
                                val decision = reconnectMachine.onRouteStalled(DropReason.PING_TIMEOUT)
                                serviceScope.launch { handleReconnectDecision(decision) }
                                return@launch
                            }
                        } else {
                            val decision = reconnectMachine.onRouteStalled(DropReason.PING_TIMEOUT)
                            serviceScope.launch { handleReconnectDecision(decision) }
                            return@launch
                        }
                    } else if (tunEngine == TunEngineType.SING_BOX_LIBBOX && fd >= 0) {
                        val reason = "sing-box data stall (${(now - stallSince) / 1000}s TX with 0 RX)"
                        LogRepository.w("NovaVpnService", reason)
                        lastRecycle = now
                        stallSince = 0L
                        stallTicks = 0
                        if (!singBoxWatchdog.hasAttemptedFallback()) {
                            singBoxWatchdog.reportFailure(reason)
                            return@launch
                        } else {
                            val decision = reconnectMachine.onRouteStalled(DropReason.PING_TIMEOUT)
                            serviceScope.launch { handleReconnectDecision(decision) }
                            return@launch
                        }
                    }
                }

                val uptime = if (sessionStartMs > 0L) (System.currentTimeMillis() - sessionStartMs) / 1000L else 0L

                controller.pushSpeedSample(downBps, upBps)
                controller.updateRuntimeStatus {
                    it.copy(
                        uptimeSeconds = uptime,
                        downSpeedBps = downBps,
                        upSpeedBps = upBps,
                        sessionDownBytes = totalDown,
                        sessionUpBytes = totalUp
                    )
                }

                if (tick % 4 == 0 && powerManager?.isInteractive != false) {
                    val speedSummary = "↓ ${formatCompactRate(downBps)} · ↑ ${formatCompactRate(upBps)}"
                    updateNotification(speedSummary, isPaused = false)
                }

                val effectiveInterval = if (isSlowRoute) {
                    maxOf(profile.pingIntervalSec, 15).coerceIn(5, 120)
                } else {
                    profile.pingIntervalSec.coerceIn(5, 120)
                }
                if (tick % effectiveInterval == 0 && pingProbeJob?.isActive != true) {
                    pingProbeJob = launch {
                        val result = diagnostics.verifyRealHttpsConnectivity(socksPort, auth, probeTimeoutMs)
                        if (coordinator.isPaused || coordinator.isUserStopping) return@launch
                        val nowAfterProbe = SystemClock.elapsedRealtime()
                        val recentData = latestDownBps > 0L || (nowAfterProbe - latestRxAtMs < aliveDataWindowMs)
                        val stalledNow = stallSince != 0L && latestDownBps == 0L
                        if (result.isSuccess) {
                            reconnectMachine.onPingSucceeded()
                            controller.updateRuntimeStatus { it.copy(pingMs = result.getOrNull()) }
                        } else if (recentData && !stalledNow) {
                            // Active downlink traffic is flowing; probe timeout is likely link saturation rather than a dead tunnel
                            reconnectMachine.onPingSucceeded()
                            controller.updateRuntimeStatus { it.copy(pingMs = null) }
                        } else {
                            val decision = reconnectMachine.onPingFailed()
                            if (decision.action != ReconnectActionType.NONE) {
                                // Never run stop/reconnect inside telemetryJob (it cancels telemetryJob).
                                // Dispatch to a sibling job on serviceScope and cancel telemetry cleanly.
                                serviceScope.launch { handleReconnectDecision(decision) }
                                telemetryJob?.cancel()
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun recordActiveSessionIfNeeded(reason: DropReason) {
        val startMs = sessionStartMs
        if (startMs <= 0L) return
        sessionStartMs = 0L
        val prev = ServiceLocator.vpnController.status.value
        val elapsedWallSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
        val durationSec = maxOf(prev.uptimeSeconds, elapsedWallSec)
        val hasTraffic = prev.sessionDownBytes > 0L || prev.sessionUpBytes > 0L
        if (durationSec >= 1L || hasTraffic) {
            val engine = prev.activeTunEngine.takeIf { it != TunEngineType.NONE } ?: currentConnectedTunEngine
            val route = currentConnectedRoute ?: prev.activeRoute
            ServiceLocator.statsRepository.recordSession(
                SessionRecord(
                    id = UUID.randomUUID().toString(),
                    profileName = prev.activeProfileName.ifBlank { "Nova" },
                    routeChain = route,
                    tunEngine = engine,
                    startedAtMs = startMs,
                    durationSec = durationSec.coerceAtLeast(1L),
                    downloadBytes = prev.sessionDownBytes,
                    uploadBytes = prev.sessionUpBytes,
                    exitCountryCode = prev.exitCountryCode,
                    dropReason = reason
                )
            )
        }
    }

    private suspend fun demoteFailingRouteForSwitch() {
        val failingRoute = currentConnectedRoute ?: ServiceLocator.vpnController.status.value.activeRoute
        pendingFailoverExcludedRoutes = (pendingFailoverExcludedRoutes + failingRoute).let { set ->
            if (set.size >= ReconnectStateMachine.SMART_AUTO_FALLBACK_ORDER.size) setOf(failingRoute) else set
        }
        val settingsRepo = ServiceLocator.settingsRepository
        val networkKey = ConnectivityHelper.currentNetworkKey(applicationContext)
        val profile = settingsRepo.getActiveProfile()
        val nowMs = System.currentTimeMillis()
        val failingCandidate = SmartAutoCandidate(
            route = failingRoute,
            protocol = profile.aetherProtocol,
            masqueOverH2 = profile.masqueOverH2,
            tlsFragment = profile.tlsFragment
        )
        runCatching {
            settingsRepo.updateSettings { s ->
                val updatedScores = SmartAutoScorer.recordImmediateDemotion(
                    existing = s.smartAutoScores[networkKey].orEmpty(),
                    candidate = failingCandidate,
                    nowMs = nowMs
                )
                val updatedBest = if (s.bestRoutePerNetwork[networkKey] == failingRoute) {
                    s.bestRoutePerNetwork - networkKey
                } else {
                    s.bestRoutePerNetwork
                }
                s.copy(
                    smartAutoScores = s.smartAutoScores + (networkKey to updatedScores),
                    bestRoutePerNetwork = updatedBest,
                    lastConnectFailed = true,
                    lastKnownGoodEndpoint = ""
                )
            }
        }
    }

    private suspend fun handleReconnectDecision(decision: ReconnectDecision) {
        if (coordinator.isUserStopping || coordinator.isPaused) return
        val controller = ServiceLocator.vpnController
        when (decision.action) {
            ReconnectActionType.NONE -> Unit
            ReconnectActionType.WAIT_FOR_NETWORK -> {
                controller.updateRuntimeStatus {
                    it.copy(state = VpnState.RECONNECTING, lastDropReason = decision.dropReason)
                }
                updateNotification(getString(R.string.status_waiting_network), isPaused = false)
            }
            ReconnectActionType.RECONNECT_WITH_DELAY, ReconnectActionType.SWITCH_ROUTE_AND_RECONNECT -> {
                reconnectJob?.cancel()
                reconnectJob = serviceScope.launch {
                    if (decision.action == ReconnectActionType.SWITCH_ROUTE_AND_RECONNECT) {
                        demoteFailingRouteForSwitch()
                        controller.emitUserNotice(getString(R.string.route_failover_switching_notice))
                    }
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    controller.updateRuntimeStatus {
                        it.copy(
                            state = VpnState.RECONNECTING,
                            reconnectAttempt = decision.nextAttemptCount,
                            lastDropReason = decision.dropReason
                        )
                    }
                    updateNotification(getString(R.string.status_reconnecting) + " (#${decision.nextAttemptCount})", isPaused = false)
                    delay(decision.delayMs)
                    if (!coordinator.isUserStopping && !coordinator.isPaused && coordinator.state != VpnState.CONNECTING) {
                        coordinator.reconnect(
                            useFreshScan = decision.useFreshScan,
                            keepTunOpen = settings.keepTunOnReconnect
                        )
                    }
                }
            }
            ReconnectActionType.STOP_FAILED -> {
                reconnectJob?.cancel()
                reconnectJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                coordinator.stop(
                    reason = decision.dropReason,
                    errorMessage = "Auto-reconnect exhausted after ${decision.nextAttemptCount} attempts.",
                    suggestedFix = SuggestedFixAction.FRESH_SCAN,
                    stopService = true
                )
            }
        }
    }

    private fun buildVpnInterface(settings: AppSettings, profile: VpnProfile): Result<ParcelFileDescriptor> {
        val planResult = SplitTunnelPlanner.plan(
            selfPackage = packageName,
            mode = settings.splitTunnelMode,
            selectedPackages = settings.splitTunnelPackages,
            profile = profile,
            tunPreference = settings.tunEnginePreference
        )
        if (planResult.isFailure) {
            return Result.failure(planResult.exceptionOrNull()!!)
        }
        val plan = planResult.getOrThrow()

        return runCatching {
            val builder = Builder()
                .setSession("Nova · ${profile.name}")
                .setMtu(profile.mtu.coerceIn(576, 1500))
                .addAddress("198.18.0.1", 32)
                .addRoute("0.0.0.0", 0)

            val primaryTunEngine = app.novavpn.core.tun.TunEngineManager.resolveEngineTypes(
                preference = settings.tunEnginePreference,
                singBoxAvailable = app.novavpn.core.tun.SingBoxTunEngine.isAvailable()
            ).firstOrNull() ?: TunEngineType.HEV_SOCKS5_TUNNEL
            if (app.novavpn.core.tun.TunIpv6Policy.shouldConfigureTunIpv6Capture(
                    ipv6Enabled = profile.ipv6Enabled,
                    blockIpv6Leak = settings.blockIpv6Leak,
                    engineType = primaryTunEngine
                )
            ) {
                builder.addAddress(
                    app.novavpn.core.tun.TunIpv6Policy.TUN_IPV6_ADDRESS,
                    app.novavpn.core.tun.TunIpv6Policy.TUN_IPV6_PREFIX
                )
                builder.addRoute(
                    app.novavpn.core.tun.TunIpv6Policy.TUN_IPV6_DEFAULT_ROUTE,
                    app.novavpn.core.tun.TunIpv6Policy.TUN_IPV6_DEFAULT_ROUTE_PREFIX
                )
            }

            builder.addDnsServer(plan.primaryDnsServer)
            plan.secondaryDnsServer?.let { builder.addDnsServer(it) }

            if (plan.allowedPackages.isNotEmpty()) {
                var addedCount = 0
                for (pkg in plan.allowedPackages) {
                    try {
                        builder.addAllowedApplication(pkg)
                        addedCount++
                    } catch (e: PackageManager.NameNotFoundException) {
                        LogRepository.w("NovaVpnService", "Split-tunnel allowed app not installed ($pkg): ${e.message}")
                    }
                }
                if (addedCount == 0) {
                    throw IllegalArgumentException("No selected split-tunnel apps are currently installed.")
                }
            } else {
                for (pkg in plan.disallowedPackages) {
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (e: PackageManager.NameNotFoundException) {
                        LogRepository.w("NovaVpnService", "Split-tunnel excluded app not installed ($pkg): ${e.message}")
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }

            builder.establish()
                ?: error("Android VpnService.Builder.establish() returned null. Check VPN permission or Always-on VPN.")
        }.onFailure { err ->
            LogRepository.e("NovaVpnService", "Failed to establish VpnService interface: ${err.message}")
        }
    }

    private fun registerDefaultPhysicalNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (coordinator.isUserStopping) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network available",
                        isOnAvailable = true,
                        isPaused = true
                    )
                    return
                }
                scheduleDebouncedNetworkAvailable(cm, network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (coordinator.isUserStopping) return
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network changed",
                        isOnAvailable = false,
                        isPaused = true
                    )
                    return
                }
                scheduleDebouncedNetworkAvailable(cm, network, caps)
            }

            override fun onLost(network: Network) {
                if (coordinator.isUserStopping) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network lost",
                        isOnAvailable = false,
                        isPaused = true
                    )
                    return
                }
                // Only mark offline if no non-VPN underlying network remains
                val remaining = ConnectivityHelper.underlyingNetworkCapabilities(cm)
                if (remaining != null) return
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    delay(1_000L)
                    if (!coordinator.isUserStopping && ConnectivityHelper.underlyingNetworkCapabilities(cm) == null) {
                        val decision = reconnectMachine.onNetworkLost()
                        handleReconnectDecision(decision)
                    }
                }
            }
        }
        networkCallback = cb
        pausedNetworkGuard.onCallbackRegistered(PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm))
        runCatching { cm.registerDefaultNetworkCallback(cb) }
    }

    private fun stopPausedCoreOnNetworkChange(reason: String) {
        if (!coordinator.isPaused || coordinator.isUserStopping) return
        networkDebounceJob?.cancel()
        pauseAutoStopJob?.cancel()
        pauseAutoStopJob = null
        LogRepository.i("NovaVpnService", "Stopping paused core due to $reason")
        serviceScope.launch {
            if (coordinator.isPaused && !coordinator.isUserStopping) {
                coordinator.stop(DropReason.NETWORK_SWITCHED, errorMessage = null, stopService = true)
            }
        }
    }

    private fun refreshUnderlyingNetworks(preferred: Network? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return
        if (tunInterface == null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val candidate = preferred?.takeIf { !ConnectivityHelper.isVpnNetwork(cm, it) }
            ?: cm.activeNetwork?.takeIf { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@takeIf false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            ?: cm.allNetworks.firstOrNull { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            ?: cm.allNetworks.firstOrNull { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        activePhysicalNetwork = candidate
        runCatching {
            setUnderlyingNetworks(candidate?.let { arrayOf(it) })
        }
    }

    private fun scheduleDebouncedNetworkAvailable(
        cm: ConnectivityManager,
        network: Network,
        knownCaps: NetworkCapabilities? = null
    ) {
        networkDebounceJob?.cancel()
        networkDebounceJob = serviceScope.launch {
            delay(1_000L)
            if (coordinator.isUserStopping) return@launch
            val caps = knownCaps ?: cm.getNetworkCapabilities(network) ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
            if (caps == null || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@launch
            refreshUnderlyingNetworks(network)
            val key = ConnectivityHelper.keyForCapabilities(applicationContext, caps)
            val decision = reconnectMachine.onNetworkAvailable(key)
            if (decision.action != ReconnectActionType.NONE) {
                handleReconnectDecision(decision)
            }
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    private fun buildNotification(text: String, isPaused: Boolean): Notification {
        val pauseOrResumeIntent = if (isPaused) resumePendingIntent else pausePendingIntent

        return NotificationCompat.Builder(this, NovaVpnApplication.CHANNEL_VPN_STATUS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(if (isPaused) resumePendingIntent else openPendingIntent)
            .addAction(
                0,
                getString(if (isPaused) R.string.notif_action_resume else R.string.notif_action_pause),
                pauseOrResumeIntent
            )
            .addAction(
                0,
                getString(if (isPaused) R.string.action_disconnect_completely else R.string.notif_action_disconnect),
                disconnectPendingIntent
            )
            .build()
    }

    private fun updateNotification(text: String, isPaused: Boolean) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text, isPaused))
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundAndSelf() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun formatCompactRate(bps: Long): String {
        return when {
            bps < 1024L -> "$bps B/s"
            bps < 1024L * 1024L -> "${bps / 1024L} KB/s"
            else -> String.format("%.1f MB/s", bps / (1024.0 * 1024.0))
        }
    }

    companion object {
        const val ACTION_START = "app.novavpn.ACTION_START"
        const val ACTION_STOP = "app.novavpn.ACTION_STOP"
        const val ACTION_PAUSE = "app.novavpn.ACTION_PAUSE"
        const val ACTION_RESUME = "app.novavpn.ACTION_RESUME"
        const val EXTRA_FRESH_SCAN = "extra_fresh_scan"
        const val EXTRA_FORCE_FRESH_TUN = "extra_force_fresh_tun"
        private const val NOTIFICATION_ID = 4201
    }
}
