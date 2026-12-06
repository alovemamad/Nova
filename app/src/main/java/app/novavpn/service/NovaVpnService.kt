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
import app.novavpn.core.reconnect.AutoHealPolicy
import app.novavpn.core.reconnect.NetworkIdentityAction
import app.novavpn.core.reconnect.NetworkIdentityPolicy
import app.novavpn.core.reconnect.ReconnectActionType
import app.novavpn.core.reconnect.ReconnectDecision
import app.novavpn.core.reconnect.ReconnectStateMachine
import app.novavpn.core.reconnect.SessionDurationTracker
import app.novavpn.core.reconnect.TunFailoverDecision
import app.novavpn.core.reconnect.TunFailoverTracker
import app.novavpn.core.reconnect.WatchdogTrigger
import app.novavpn.core.runCatchingCancellable
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.SingBoxTrafficReader
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.SingBoxWatchdog
import app.novavpn.core.tun.SmartAutoCandidate
import app.novavpn.core.tun.SmartAutoScorer
import app.novavpn.core.tun.SplitTunnelPlanner
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.TunFdIdentity
import app.novavpn.core.tun.TunFdReaper
import app.novavpn.core.tun.shortTag
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class NovaVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var coreManager: CoreProcessManager
    private lateinit var tunManager: TunEngineManager
    private lateinit var coordinator: TunnelLifecycleCoordinator
    private val reconnectMachine = ReconnectStateMachine()
    private val singBoxWatchdog = SingBoxWatchdog()
    private val autoHealPolicy = AutoHealPolicy(nowMs = { SystemClock.elapsedRealtime() })
    private val tunFailoverTracker = TunFailoverTracker(nowMs = { SystemClock.elapsedRealtime() })
    private val networkIdentityPolicy = NetworkIdentityPolicy(elapsedMs = { SystemClock.elapsedRealtime() })
    private val sessionDurationTracker = SessionDurationTracker(
        elapsedMs = { SystemClock.elapsedRealtime() },
        wallMs = { System.currentTimeMillis() }
    )
    private val recoveryMutex = Mutex()
    private val stopCleanupMutex = Mutex()
    private val fastProbeRequested = AtomicBoolean(false)
    private val commandGeneration = AtomicLong(0L)

    @Volatile
    private var tunInterface: ParcelFileDescriptor? = null

    @Volatile
    private var lastKnownTunIdentity: TunFdIdentity? = null

    @Volatile
    private var isForegroundStarted: Boolean = false

    @Volatile
    private var lastCoreAliveElapsedMs: Long = 0L

    @Volatile
    private var lastClassifiedExitReason: ClassifiedExitReason? = null

    @Volatile
    private var connectStartedElapsedMs: Long = 0L

    @Volatile
    private var stopStartedElapsedMs: Long = 0L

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
    private var consistencyJob: Job? = null
    private var recoveryJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var pauseAutoStopJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var pausedNetworkGuard: PausedNetworkMonitorController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val singBoxTrafficReader = SingBoxTrafficReader(nowMs = { SystemClock.elapsedRealtime() })

    @Volatile
    private var sessionUidBaselineCaptured: Boolean = false

    @Volatile
    private var sessionStartUidRxBytes: Long = 0L

    @Volatile
    private var sessionStartUidTxBytes: Long = 0L

    @Volatile
    private var lastSessionUidDownBytes: Long = 0L

    @Volatile
    private var lastSessionUidUpBytes: Long = 0L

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
        activeInstance = this
        ServiceLocator.init(applicationContext)
        NovaVpnApplication.createNotificationChannels(this)
        tunManager = TunEngineManager(applicationContext).apply {
            setSingBoxFatalErrorListener { reason ->
                if (!coordinator.isUserStopping) {
                    singBoxWatchdog.reportFailure(reason)
                }
            }
        }
        coreManager = CoreProcessManager(
            context = applicationContext,
            scope = serviceScope,
            onUnexpectedExit = { exitCode, binaryName ->
                if (coordinator.isUserStopping) {
                    return@CoreProcessManager
                }
                val classified = ExitReasonClassifier.classify(
                    exitCode = exitCode,
                    intentionalStop = false,
                    permissionRevoked = false,
                    networkLost = !hasPhysicalNetworkNow(),
                    processName = binaryName
                )
                lastClassifiedExitReason = classified
                LogRepository.w(
                    "ExitReason",
                    "${classified.category.name}: ${classified.summary} (code=$exitCode, bin=$binaryName)"
                )
                ServiceLocator.vpnController.updateRuntimeStatus {
                    it.copy(lastClassifiedExitReason = classified.summary)
                }
                if (coordinator.isPaused) {
                    LogRepository.i("NovaVpnService", "Paused core $binaryName exited ($exitCode); stopping service")
                    serviceScope.launch {
                        coordinator.stop(DropReason.CORE_EXITED, errorMessage = null, stopService = true)
                    }
                } else if (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.RECOVERING) {
                    serviceScope.launch {
                        val settings = ServiceLocator.settingsRepository.getSettings()
                        if (settings.autoHealEnabled) {
                            triggerFastSignalAndProbe("core_exit:$binaryName($exitCode)")
                        } else {
                            val decision = reconnectMachine.onCoreDied()
                            handleReconnectDecision(decision)
                        }
                    }
                }
            },
            onFatalTunnelError = { summary ->
                if (coordinator.isUserStopping) {
                    return@CoreProcessManager
                }
                val classified = ExitReasonClassifier.classify(
                    exitCode = null,
                    intentionalStop = false,
                    permissionRevoked = false,
                    networkLost = !hasPhysicalNetworkNow(),
                    processName = "core"
                )
                lastClassifiedExitReason = classified
                ServiceLocator.vpnController.updateRuntimeStatus {
                    it.copy(lastClassifiedExitReason = classified.summary)
                }
                if (coordinator.isPaused) {
                    LogRepository.i("NovaVpnService", "Paused core fatal error ($summary); stopping service")
                    serviceScope.launch {
                        coordinator.stop(DropReason.CORE_EXITED, errorMessage = null, stopService = true)
                    }
                } else if (coordinator.state == VpnState.CONNECTED) {
                    LogRepository.w("NovaVpnService", "Fatal tunnel error ($summary); triggering immediate probe/recovery")
                    serviceScope.launch {
                        runCatching {
                            val redacted = app.novavpn.domain.validation.InputValidators.redactSensitiveForLog(summary)
                            ServiceLocator.settingsRepository.updateSettings {
                                it.copy(lastConnectFailed = true, lastConnectError = redacted)
                            }
                        }
                        val settings = ServiceLocator.settingsRepository.getSettings()
                        if (settings.autoHealEnabled) {
                            triggerFastSignalAndProbe("fatal_tunnel_error:$summary")
                        } else {
                            val decision = reconnectMachine.onCoreDied()
                            handleReconnectDecision(decision)
                        }
                    }
                }
            },
            onFastWatchdogSignal = { reason ->
                if (!coordinator.isUserStopping && !coordinator.isPaused && coordinator.state == VpnState.CONNECTED) {
                    triggerFastSignalAndProbe(reason)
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
        startConsistencyMonitorLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val cmdGen = commandGeneration.incrementAndGet()
                val enqueueEpoch = coordinator.currentStopEpoch()
                stopStartedElapsedMs = 0L
                startForegroundCompat(buildNotification(getString(R.string.status_connecting), isPaused = false))
                lastClassifiedExitReason = null
                val fresh = intent.getBooleanExtra(EXTRA_FRESH_SCAN, false)
                val forceFreshTun = intent.getBooleanExtra(EXTRA_FORCE_FRESH_TUN, false)
                pendingFailoverExcludedRoutes = emptySet()
                reconnectJob?.cancel()
                reconnectJob = null
                serviceScope.launch {
                    runCatching {
                        ServiceLocator.networkAutoApplyCoordinator.applyBeforeConnectIfNeeded { msg ->
                            ServiceLocator.vpnController.emitUserNotice(msg)
                        }
                    }
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (commandGeneration.get() != cmdGen || coordinator.currentStopEpoch() != enqueueEpoch) {
                        LogRepository.d("NovaVpnService", "ACTION_START superseded by newer stop/start command")
                        return@launch
                    }
                    when {
                        coordinator.state == VpnState.CONNECTED ||
                            coordinator.state == VpnState.RECONNECTING ||
                            coordinator.state == VpnState.RECOVERING ||
                            (forceFreshTun && (coordinator.state == VpnState.PAUSED || coordinator.state == VpnState.CONNECTING)) -> {
                            executeFreshScanReconnect(
                                useFreshScan = fresh,
                                keepTunOpen = !forceFreshTun && settings.keepTunOnReconnect,
                                forceFreshStart = forceFreshTun
                            )
                        }
                        coordinator.state != VpnState.CONNECTING -> {
                            tunFailoverTracker.resetSession()
                            coordinator.start(useFreshScan = fresh, preCapturedEpoch = enqueueEpoch)
                        }
                    }
                }
            }
            ACTION_RESTART_TUN_ONLY -> {
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.RECOVERING) {
                        val pref = tunFailoverTracker.effectivePreferenceForSession(
                            settings.tunEnginePreference,
                            SingBoxTunEngine.isAvailable()
                        )
                        coordinator.restartTunOnly(
                            closeTunFd = true,
                            preferenceOverride = pref,
                            stopOnFailure = false
                        )
                    }
                    ServiceLocator.vpnController.updateRuntimeStatus { it.copy(applyingChanges = false) }
                }
            }
            ACTION_STOP -> {
                if (stopStartedElapsedMs == 0L) {
                    stopStartedElapsedMs = SystemClock.elapsedRealtime()
                }
                val classified = ExitReasonClassifier.classify(
                    intentionalStop = true,
                    processName = "user"
                )
                lastClassifiedExitReason = classified
                ServiceLocator.vpnController.updateRuntimeStatus {
                    it.copy(lastClassifiedExitReason = classified.summary)
                }
                if (!isForegroundStarted) {
                    startForegroundCompat(buildNotification(getString(R.string.status_disconnecting), isPaused = false))
                } else {
                    updateNotification(getString(R.string.status_disconnecting), isPaused = false, allowWhileStopping = true)
                }
                initiateIntentionalStop(DropReason.USER_DISCONNECTED)
            }
            ACTION_PAUSE -> {
                reconnectJob?.cancel()
                reconnectJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                singBoxTrafficReader.stop()
                recoveryJob?.cancel()
                recoveryJob = null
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
        if (stopStartedElapsedMs == 0L) {
            stopStartedElapsedMs = SystemClock.elapsedRealtime()
        }
        val classified = ExitReasonClassifier.classify(
            permissionRevoked = true,
            processName = "vpn"
        )
        lastClassifiedExitReason = classified
        LogRepository.w("ExitReason", "${classified.category.name}: ${classified.summary}")
        ServiceLocator.vpnController.updateRuntimeStatus {
            it.copy(lastClassifiedExitReason = classified.summary)
        }
        markIntentionalStopImmediate()
        cancelBackgroundJobs()
        removeForegroundNotificationAndCancel()
        coreManager.forceAbort()
        serviceScope.launch {
            withContext(NonCancellable) {
                coordinator.stop(
                    reason = DropReason.VPN_REVOKED,
                    errorMessage = "VPN permission was revoked or replaced by another VPN app.",
                    suggestedFix = SuggestedFixAction.GRANT_VPN_PERMISSION,
                    stopService = true
                )
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val state = if (::coordinator.isInitialized) coordinator.state else VpnState.DISCONNECTED
        if (state != VpnState.DISCONNECTED && state != VpnState.ERROR) {
            LogRepository.i("NovaVpnService", "Task removed while state=${state.name}; keeping VPN alive")
        } else {
            removeForegroundNotificationAndCancel()
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        markIntentionalStopImmediate()
        unregisterNetworkCallback()
        cancelBackgroundJobs()
        consistencyJob?.cancel()
        consistencyJob = null
        releaseLocks()
        removeForegroundNotificationAndCancel()
        val fdToClose = tunInterface
        tunInterface = null
        val capturedIdentity = fdToClose?.let {
            TunFdReaper.captureIdentity(it.fileDescriptor)
        } ?: lastKnownTunIdentity
        serviceScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                withTimeoutOrNull(2_400L) {
                    runCatchingCancellable { if (::tunManager.isInitialized) tunManager.stopTun() }
                    runCatching { fdToClose?.close() }
                    runCatchingCancellable { if (::coreManager.isInitialized) coreManager.stopAll(killOrphans = true) }
                } ?: run {
                    runCatching { if (::tunManager.isInitialized) tunManager.forceAbort() }
                    runCatching { fdToClose?.close() }
                    runCatching { if (::coreManager.isInitialized) coreManager.forceAbort() }
                }
                val reap = TunFdReaper.reapLeakedTunFds(
                    expectedIdentity = capturedIdentity,
                    allowPathFallback = true
                )
                if (reap.leakedCountBefore > 0) {
                    LogRepository.w(
                        "NovaVpnService",
                        "onDestroy TUN reaper: closed=${reap.closedFds}, remaining=${reap.remainingFds}"
                    )
                }
                if (reap.remainingCountAfter == 0) {
                    lastKnownTunIdentity = null
                }
                val ctrlStatus = ServiceLocator.vpnController.status.value
                if (ctrlStatus.state != VpnState.DISCONNECTED && ctrlStatus.state != VpnState.ERROR) {
                    ServiceLocator.vpnController.updateRuntimeStatus {
                        it.copy(
                            state = VpnState.DISCONNECTED,
                            activeTunEngine = TunEngineType.NONE,
                            downSpeedBps = 0L,
                            upSpeedBps = 0L,
                            waitingForNetwork = false,
                            optimizingConnection = false,
                            applyingChanges = false
                        )
                    }
                }
            }
            serviceScope.cancel()
        }
        super.onDestroy()
    }

    private fun markIntentionalStopImmediate() {
        commandGeneration.incrementAndGet()
        if (::coordinator.isInitialized) {
            coordinator.requestStop()
        }
        if (::tunManager.isInitialized) {
            tunManager.markIntentionalStop()
            tunManager.forceAbort()
        }
        if (::coreManager.isInitialized) {
            coreManager.markIntentionalStop()
            coreManager.forceAbort()
        }
    }

    private fun closeTunInterfaceAndReap(stage: String): Boolean {
        val fd = tunInterface
        tunInterface = null
        val capturedIdentity = fd?.let { TunFdReaper.captureIdentity(it.fileDescriptor) } ?: lastKnownTunIdentity
        if (capturedIdentity != null) {
            lastKnownTunIdentity = capturedIdentity
        }
        runCatching { fd?.close() }
        val reap = TunFdReaper.reapLeakedTunFds(
            expectedIdentity = capturedIdentity,
            allowPathFallback = true
        )
        if (reap.leakedCountBefore > 0) {
            LogRepository.w(
                "NovaVpnService",
                "$stage: reaped ${reap.closedFds.size}/${reap.leakedCountBefore} leaked TUN fd(s) ${reap.closedFds}, remaining=${reap.remainingCountAfter}"
            )
        }
        if (reap.remainingCountAfter == 0) {
            lastKnownTunIdentity = null
        }
        return fd != null
    }

    private fun initiateIntentionalStop(
        reason: DropReason,
        errorMessage: String? = null,
        suggestedFix: SuggestedFixAction = SuggestedFixAction.NONE
    ) {
        markIntentionalStopImmediate()
        cancelBackgroundJobs()
        serviceScope.launch {
            coordinator.stop(
                reason = reason,
                errorMessage = errorMessage,
                suggestedFix = suggestedFix,
                stopService = true
            )
        }
    }

    private fun hasPhysicalNetworkNow(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        return ConnectivityHelper.underlyingNetworkCapabilities(cm) != null
    }

    private fun startConsistencyMonitorLoop() {
        consistencyJob?.cancel()
        consistencyJob = serviceScope.launch {
            while (isActive) {
                delay(CONSISTENCY_CHECK_INTERVAL_MS)
                if (coordinator.isUserStopping || !isForegroundStarted) continue
                val state = coordinator.state
                val now = SystemClock.elapsedRealtime()
                val coreAlive = coreManager.hasAliveProcess()
                if (coreAlive) {
                    lastCoreAliveElapsedMs = now
                } else if (lastCoreAliveElapsedMs == 0L) {
                    lastCoreAliveElapsedMs = now
                }
                val coreDeadDurationMs = if (coreAlive) 0L else (now - lastCoreAliveElapsedMs).coerceAtLeast(0L)
                val action = TunnelConsistencyEvaluator.evaluate(
                    state = state,
                    isUserStopping = coordinator.isUserStopping,
                    isPaused = coordinator.isPaused,
                    coreDeadDurationMs = coreDeadDurationMs,
                    tunEngineRunning = tunManager.isRunning(),
                    hasTunInterface = tunInterface != null,
                    isRecoveryLadderActive = recoveryJob?.isActive == true
                )
                when (action) {
                    TunnelConsistencyAction.NO_OP -> Unit
                    TunnelConsistencyAction.ENSURE_RECOVERING_NOTIFICATION -> {
                        val suffix = lastClassifiedExitReason?.summary?.let { " · $it" }.orEmpty()
                        updateNotification(getString(R.string.status_recovering) + suffix, isPaused = false)
                    }
                    TunnelConsistencyAction.TEARDOWN_WITH_NOTICE -> {
                        LogRepository.w(
                            "NovaVpnService",
                            "Consistency check detected broken/zombie tunnel (state=${state.name}, coreDeadMs=$coreDeadDurationMs, tunRunning=${tunManager.isRunning()}, hasFd=${tunInterface != null})"
                        )
                        teardownLostConnection()
                    }
                }
            }
        }
    }

    private suspend fun teardownLostConnection() {
        if (coordinator.isUserStopping) return
        val lostMsg = getString(R.string.notice_connection_lost_tap_reconnect)
        val classified = lastClassifiedExitReason ?: ExitReasonClassifier.classify(
            exitCode = null,
            networkLost = !hasPhysicalNetworkNow(),
            processName = "tunnel"
        )
        lastClassifiedExitReason = classified
        ServiceLocator.vpnController.emitUserNotice(lostMsg)
        coordinator.stop(
            reason = if (!hasPhysicalNetworkNow()) DropReason.NETWORK_LOST else DropReason.CORE_EXITED,
            errorMessage = null,
            suggestedFix = SuggestedFixAction.FRESH_SCAN,
            stopService = true
        )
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
        fastProbeRequested.set(false)
        recoveryJob?.cancel()
        recoveryJob = null
        pauseAutoStopJob?.cancel()
        pauseAutoStopJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        singBoxTrafficReader.stop()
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
                singBoxTrafficReader.stop()
                if (!sessionDurationTracker.isActive) {
                    singBoxTrafficReader.resetSession()
                    sessionStartUidRxBytes = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
                    sessionStartUidTxBytes = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
                    lastSessionUidDownBytes = 0L
                    lastSessionUidUpBytes = 0L
                    sessionUidBaselineCaptured = true
                }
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

            override suspend fun onRecovering() {
                telemetryJob?.cancel()
                telemetryJob = null
                ServiceLocator.vpnController.updateRuntimeStatus {
                    it.copy(state = VpnState.RECOVERING, waitingForNetwork = false)
                }
                val reasonSuffix = lastClassifiedExitReason?.summary?.let { " · $it" }.orEmpty()
                updateNotification(getString(R.string.status_recovering) + reasonSuffix, isPaused = false)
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
                auth: SessionProxyAuth?,
                preferenceOverride: TunEnginePreference?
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
                    lastKnownTunIdentity = TunFdReaper.captureIdentity(pfd.fileDescriptor)
                    createdHere = true
                    refreshUnderlyingNetworks()
                }

                val tunStartMs = SystemClock.elapsedRealtime()
                val geo = latestCompiledGeo
                val effectiveRoute = latestProbeReady?.route ?: profile.routeChain
                val effectivePref = preferenceOverride ?: tunFailoverTracker.effectivePreferenceForSession(
                    userPreference = settings.tunEnginePreference,
                    singBoxAvailable = SingBoxTunEngine.isAvailable()
                )
                val tunRes = tunManager.startTun(
                    tunInterface = pfd,
                    socksPort = socksPort,
                    auth = auth,
                    profile = profile,
                    preference = effectivePref,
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
                        closeTunInterfaceAndReap("openAndStartTun_failed")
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
                    val reason = startDetails.fallbackReason ?: "sing-box failed"
                    val decision = tunFailoverTracker.recordFailureAndDecideSwitch(
                        failingEngine = TunEngineType.SING_BOX_LIBBOX,
                        singBoxAvailable = SingBoxTunEngine.isAvailable(),
                        reason = reason
                    )
                    val msg = (decision as? TunFailoverDecision.SwitchTo)?.toastMessage
                        ?: getString(R.string.tun_singbox_fallback_notice)
                    controller.emitUserNotice(msg)
                    val updatedDecisions = autoHealPolicy.recordDecision("start_failover:$reason", "switch_to_hev", "ok")
                    controller.updateRuntimeStatus { it.copy(autoHealDecisions = updatedDecisions) }
                } else if (startDetails?.fellBackFromHev == true) {
                    val reason = startDetails.fallbackReason ?: "hev failed"
                    val decision = tunFailoverTracker.recordFailureAndDecideSwitch(
                        failingEngine = TunEngineType.HEV_SOCKS5_TUNNEL,
                        singBoxAvailable = SingBoxTunEngine.isAvailable(),
                        reason = reason
                    )
                    val msg = (decision as? TunFailoverDecision.SwitchTo)?.toastMessage
                        ?: "hev-socks5-tunnel failed, switched to sing-box"
                    controller.emitUserNotice(msg)
                    val updatedDecisions = autoHealPolicy.recordDecision("start_failover:$reason", "switch_to_singbox", "ok")
                    controller.updateRuntimeStatus { it.copy(autoHealDecisions = updatedDecisions) }
                }
                LogRepository.i("Timing", "TUN ($tunEngine) started in ${SystemClock.elapsedRealtime() - tunStartMs}ms")
                return TunnelLifecycleCoordinator.TunStepResult.Ready(tunEngine)
            }

            override suspend fun stopTunOnly(closeTunFd: Boolean) {
                singBoxWatchdog.cancel()
                singBoxTrafficReader.stop()
                val stoppedInTime = runCatchingCancellable {
                    withTimeoutOrNull(2_400L) {
                        tunManager.stopTun()
                        true
                    } ?: false
                }.getOrDefault(false)
                if (!stoppedInTime) {
                    runCatching { tunManager.forceAbort() }
                }
                if (closeTunFd) {
                    closeTunInterfaceAndReap("stopTunOnly")
                }
            }

            override suspend fun stopAllCoreAndTun() {
                singBoxWatchdog.cancel()
                singBoxTrafficReader.stop()
                recoveryJob?.cancel()
                recoveryJob = null
                stopCleanupMutex.withLock {
                    withContext(NonCancellable) {
                        val engineTag = tunManager.activeEngineType.shortTag()
                        val stopStartMs = SystemClock.elapsedRealtime()
                        var engineStoppedLogged = false
                        var fdClosedLogged = false
                        var ifaceClosedLogged = false

                        val completed = withTimeoutOrNull(2_700L) {
                            coroutineScope {
                                val tunTask = async {
                                    val engStart = SystemClock.elapsedRealtime()
                                    runCatchingCancellable { tunManager.stopTun() }
                                    val engMs = (SystemClock.elapsedRealtime() - engStart).coerceAtLeast(0L)
                                    LogRepository.i("NovaVpnService", "Stop: engine stopped ($engineTag) in ${engMs}ms")
                                    engineStoppedLogged = true

                                    val fdStart = SystemClock.elapsedRealtime()
                                    val hadFd = closeTunInterfaceAndReap("stopAll")
                                    val fdMs = (SystemClock.elapsedRealtime() - fdStart).coerceAtLeast(0L)
                                    LogRepository.i("NovaVpnService", "Stop: fd closed (hadFd=$hadFd) in ${fdMs}ms")
                                    fdClosedLogged = true

                                    val ifaceMs = (SystemClock.elapsedRealtime() - stopStartMs).coerceAtLeast(0L)
                                    LogRepository.i("NovaVpnService", "Stop: interface closed in ${ifaceMs}ms")
                                    ifaceClosedLogged = true
                                }
                                val coreTask = async {
                                    runCatchingCancellable { coreManager.stopAll(killOrphans = true) }
                                }
                                tunTask.await()
                                coreTask.await()
                                true
                            }
                        } ?: false

                        if (!completed) {
                            LogRepository.w("NovaVpnService", "Stop: cleanup hit 2.7s bound; forcing immediate fallback close")
                            runCatching { tunManager.forceAbort() }
                            val hadFd = closeTunInterfaceAndReap("stopAll_forced")
                            runCatching { coreManager.forceAbort() }
                            val elapsed = (SystemClock.elapsedRealtime() - stopStartMs).coerceAtLeast(0L)
                            if (!engineStoppedLogged) {
                                LogRepository.i("NovaVpnService", "Stop: engine stopped ($engineTag-forced) in ${elapsed}ms")
                            }
                            if (!fdClosedLogged) {
                                LogRepository.i("NovaVpnService", "Stop: fd closed (forced, hadFd=$hadFd) in ${elapsed}ms")
                            }
                            if (!ifaceClosedLogged) {
                                LogRepository.i("NovaVpnService", "Stop: interface closed (forced) in ${elapsed}ms")
                            }
                        }
                    }
                }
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
                runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
                wifiLock = null
                lastCoreAliveElapsedMs = SystemClock.elapsedRealtime()
                stopStartedElapsedMs = 0L
                lastClassifiedExitReason = null
                val settings = settingsRepo.getSettings()
                val profile = settingsRepo.getActiveProfile()
                val totalStart = connectStartedElapsedMs
                connectStartedElapsedMs = 0L
                val probeMeta = latestProbeReady
                latestProbeReady = null
                val elapsedMs = if (!resumed && totalStart > 0L) {
                    (SystemClock.elapsedRealtime() - totalStart).coerceAtLeast(0L)
                } else {
                    0L
                }
                if (!resumed && totalStart > 0L) {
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
                val fallbackPart = when {
                    startDetails?.fellBackFromSingBox == true -> ", fallbackFrom=singbox, reason=${startDetails.fallbackReason ?: "unavailable"}"
                    startDetails?.fellBackFromHev == true -> ", fallbackFrom=hev, reason=${startDetails.fallbackReason ?: "failed"}"
                    else -> ""
                }
                val breakdownLine = app.novavpn.core.tun.TunnelStartOrchestrator.formatConnectBreakdownLine(
                    probeMeta = probeMeta,
                    route = route,
                    carrier = probeMeta?.carrierLabel?.ifBlank { profile.aetherProtocol.name } ?: profile.aetherProtocol.name,
                    totalMs = elapsedMs,
                    engineTag = tunEngine.shortTag(),
                    engineStartMs = startDetails?.startDurationMs ?: 0L,
                    extraSuffix = fallbackPart
                )
                LogRepository.i("ConnectBreakdown", breakdownLine)
                settingsRepo.setVpnActiveState(true)
                reconnectMachine.reset()
                if (!resumed) {
                    autoHealPolicy.reset()
                }
                sessionDurationTracker.onConnected(routeChain = route, tunEngine = tunEngine)
                currentConnectedRoute = route
                currentConnectedTunEngine = tunEngine
                refreshUnderlyingNetworks()
                val cm = getSystemService(ConnectivityManager::class.java)
                networkIdentityPolicy.onConnected(PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm))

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
                        waitingForNetwork = false,
                        optimizingConnection = false,
                        applyingChanges = false,
                        autoHealDecisions = autoHealPolicy.recentDecisions(),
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
                        val failover = tunFailoverTracker.recordFailureAndDecideSwitch(
                            failingEngine = TunEngineType.SING_BOX_LIBBOX,
                            singBoxAvailable = SingBoxTunEngine.isAvailable(),
                            reason = reason
                        )
                        if (failover is TunFailoverDecision.KeepCurrent) {
                            LogRepository.w("NovaVpnService", "TUN failover deferred (${failover.skipReason}); entering recovery ladder")
                            if (settings.autoHealEnabled) {
                                triggerRecoveryAsync("singbox_fatal:$reason", isQualityPass = false)
                            } else {
                                val decision = reconnectMachine.onRouteStalled(DropReason.TUN_START_FAILED)
                                handleReconnectDecision(decision)
                            }
                            return@start
                        }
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
                            sessionDurationTracker.onEngineSwitched(TunEngineType.HEV_SOCKS5_TUNNEL)
                            LogRepository.i(
                                "ConnectBreakdown",
                                "engine=hev, engineStartMs=${hevDetails.startDurationMs}, fallbackFrom=singbox, reason=${hevDetails.fallbackReason ?: reason}"
                            )
                            val updatedDecisions = autoHealPolicy.recordDecision("singbox_fatal:$reason", "switch_to_hev", "ok")
                            controller.updateRuntimeStatus {
                                it.copy(
                                    activeTunEngine = TunEngineType.HEV_SOCKS5_TUNNEL,
                                    autoHealDecisions = updatedDecisions
                                )
                            }
                            controller.emitUserNotice((failover as TunFailoverDecision.SwitchTo).toastMessage)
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
                singBoxTrafficReader.stop()
                sessionDurationTracker.onPaused()
                releaseLocks()
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.PAUSED,
                        activeTunEngine = TunEngineType.NONE,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L,
                        optimizingConnection = false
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
                fastProbeRequested.set(false)
                pauseAutoStopJob?.cancel()
                pauseAutoStopJob = null
                pausedNetworkGuard.onResumedOrStopped()
                networkIdentityPolicy.reset()
                tunFailoverTracker.resetSession()
                releaseLocks()
                connectStartedElapsedMs = 0L
                latestProbeReady = null
                latestCompiledGeo = GeoDatParser.CompiledProfileGeoRules()
                settingsRepo.setVpnActiveState(false)
                controller.updateSessionProxyAuth(null)

                recordActiveSessionIfNeeded(reason)
                currentConnectedRoute = null
                currentConnectedTunEngine = TunEngineType.NONE

                val finalState = if (errorMessage != null) VpnState.ERROR else VpnState.DISCONNECTED
                val totalStopMs = if (stopStartedElapsedMs > 0L) {
                    (SystemClock.elapsedRealtime() - stopStartedElapsedMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                stopStartedElapsedMs = 0L
                lastCoreAliveElapsedMs = 0L
                LogRepository.i("NovaVpnService", "Stop: state=${finalState.name} in ${totalStopMs}ms (reason=$reason)")

                controller.updateRuntimeStatus {
                    it.copy(
                        state = finalState,
                        activeTunEngine = TunEngineType.NONE,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L,
                        smartProbeStatus = null,
                        waitingForNetwork = false,
                        optimizingConnection = false,
                        applyingChanges = false,
                        lastDropReason = reason,
                        lastClassifiedExitReason = lastClassifiedExitReason?.summary ?: it.lastClassifiedExitReason,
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
        singBoxTrafficReader.stop()
        if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
            tunManager.getSingBoxClashApiConfig()?.let { clashCfg ->
                singBoxTrafficReader.start(
                    scope = serviceScope,
                    port = clashCfg.port,
                    secret = clashCfg.secret,
                    resetTotals = false
                )
            }
        }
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
                    lastSessionUidDownBytes = maxOf(
                        lastSessionUidDownBytes,
                        if (sessionUidBaselineCaptured) (nowRx - sessionStartUidRxBytes).coerceAtLeast(0L) else totalDown
                    )
                    lastSessionUidUpBytes = maxOf(
                        lastSessionUidUpBytes,
                        if (sessionUidBaselineCaptured) (nowTx - sessionStartUidTxBytes).coerceAtLeast(0L) else totalUp
                    )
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

                val readerSnap = if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
                    singBoxTrafficReader.snapshotIfAvailable()
                } else {
                    null
                }
                val displayDownBps = readerSnap?.downBps ?: downBps
                val displayUpBps = readerSnap?.upBps ?: upBps
                val displayTotalDown = readerSnap?.totalDown ?: totalDown
                val displayTotalUp = readerSnap?.totalUp ?: totalUp

                val uptime = sessionDurationTracker.currentUptimeSeconds()
                val isScreenOn = powerManager?.isInteractive != false

                if (isScreenOn || tick % 5 == 0) {
                    controller.pushSpeedSample(displayDownBps, displayUpBps)
                    controller.updateRuntimeStatus {
                        it.copy(
                            uptimeSeconds = uptime,
                            downSpeedBps = displayDownBps,
                            upSpeedBps = displayUpBps,
                            sessionDownBytes = displayTotalDown,
                            sessionUpBytes = displayTotalUp
                        )
                    }
                }

                if (tick % 4 == 0 && isScreenOn) {
                    val speedSummary = "↓ ${formatCompactRate(displayDownBps)} · ↑ ${formatCompactRate(displayUpBps)}"
                    updateNotification(speedSummary, isPaused = false)
                }

                val currentSettings = ServiceLocator.settingsRepository.getSettings()
                if (currentSettings.autoHealEnabled) {
                    val stallTrigger = autoHealPolicy.onTrafficBytes(
                        txBytes = totalUp,
                        rxBytes = totalDown,
                        enabled = true,
                        connectInProgress = coordinator.state == VpnState.CONNECTING || coordinator.state == VpnState.RECOVERING,
                        isPaused = coordinator.isPaused,
                        isScreenOn = isScreenOn
                    )
                    if (stallTrigger == WatchdogTrigger.OPTIMIZE_QUALITY) {
                        LogRepository.w("AutoHeal", "TX-up / RX-0 stall for 8s; starting silent optimization pass")
                        triggerRecoveryAsync("tx_up_rx_0_stall_8s", isQualityPass = true)
                        return@launch
                    }

                    val probeIntervalSec = ((AutoHealPolicy.probeIntervalMs(
                        sensitivity = currentSettings.autoHealSensitivity,
                        isScreenOn = isScreenOn,
                        isPaused = coordinator.isPaused
                    ) ?: 20_000L) / 1000L).toInt().coerceAtLeast(5)
                    val fastTriggered = fastProbeRequested.compareAndSet(true, false)
                    val timerDue = tick % probeIntervalSec == 0
                    if ((fastTriggered || timerDue) && pingProbeJob?.isActive != true) {
                        pingProbeJob = launch {
                            val result = diagnostics.verifyRealHttpsConnectivity(
                                socksPort,
                                auth,
                                AutoHealPolicy.PROBE_TIMEOUT_MS
                            )
                            if (coordinator.isPaused || coordinator.isUserStopping) return@launch
                            val nowAfterProbe = SystemClock.elapsedRealtime()
                            val recentData = latestDownBps > 0L || (nowAfterProbe - latestRxAtMs < aliveDataWindowMs)
                            val stalledNow = stallSince != 0L && latestDownBps == 0L
                            val effectiveSuccess = result.isSuccess || (recentData && !stalledNow && !fastTriggered)
                            val latency = result.getOrNull()
                            if (result.isSuccess) {
                                reconnectMachine.onPingSucceeded()
                                controller.updateRuntimeStatus { it.copy(pingMs = latency) }
                            } else if (effectiveSuccess) {
                                reconnectMachine.onPingSucceeded()
                                controller.updateRuntimeStatus { it.copy(pingMs = null) }
                            }

                            val decision = autoHealPolicy.onProbeResult(
                                success = effectiveSuccess,
                                latencyMs = latency,
                                enabled = true,
                                connectInProgress = coordinator.state == VpnState.CONNECTING || coordinator.state == VpnState.RECOVERING,
                                isPaused = coordinator.isPaused,
                                isScreenOn = isScreenOn
                            )
                            when (decision.trigger) {
                                WatchdogTrigger.NONE -> {
                                    if (decision.skipReason != null) {
                                        LogRepository.d("AutoHeal", "Probe skip=${decision.skipReason} baseline=${decision.baselineMs}ms fail=${decision.failureRatePct}%")
                                    }
                                }
                                WatchdogTrigger.RECOVER_DEAD -> {
                                    LogRepository.w("AutoHeal", "Dead data plane detected (fail=${decision.failureRatePct}%); starting 4-step recovery ladder")
                                    triggerRecoveryAsync("dead_data_plane", isQualityPass = false)
                                    telemetryJob?.cancel()
                                }
                                WatchdogTrigger.OPTIMIZE_QUALITY -> {
                                    LogRepository.w("AutoHeal", "Degraded quality detected (baseline=${decision.baselineMs}ms fail=${decision.failureRatePct}%); optimizing")
                                    triggerRecoveryAsync("degraded_quality", isQualityPass = true)
                                    telemetryJob?.cancel()
                                }
                            }
                        }
                    }
                } else {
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
                                reconnectMachine.onPingSucceeded()
                                controller.updateRuntimeStatus { it.copy(pingMs = null) }
                            } else {
                                val decision = reconnectMachine.onPingFailed()
                                if (decision.action != ReconnectActionType.NONE) {
                                    serviceScope.launch { handleReconnectDecision(decision) }
                                    telemetryJob?.cancel()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun triggerFastSignalAndProbe(reason: String) {
        autoHealPolicy.onFastSignal(reason)
        fastProbeRequested.set(true)
        LogRepository.d("AutoHeal", "Fast signal received ($reason); requesting immediate 4s probe")
        serviceScope.launch {
            if (coordinator.isUserStopping || coordinator.isPaused || coordinator.state != VpnState.CONNECTED) {
                return@launch
            }
            val result = ServiceLocator.diagnosticsEngine.verifyRealHttpsConnectivity(
                coordinator.activeSocksPort,
                coordinator.activeAuth,
                AutoHealPolicy.PROBE_TIMEOUT_MS
            )
            if (coordinator.isUserStopping || coordinator.isPaused || coordinator.state != VpnState.CONNECTED) {
                return@launch
            }
            val pm = getSystemService(PowerManager::class.java)
            val isScreenOn = pm?.isInteractive != false
            val decision = autoHealPolicy.onProbeResult(
                success = result.isSuccess,
                latencyMs = result.getOrNull(),
                enabled = ServiceLocator.settingsRepository.getSettings().autoHealEnabled,
                connectInProgress = coordinator.state == VpnState.CONNECTING || coordinator.state == VpnState.RECOVERING,
                isPaused = coordinator.isPaused,
                isScreenOn = isScreenOn
            )
            if (decision.trigger == WatchdogTrigger.RECOVER_DEAD) {
                triggerRecoveryAsync("fast_signal:$reason", isQualityPass = false)
            }
        }
    }

    private fun triggerRecoveryAsync(reason: String, isQualityPass: Boolean) {
        if (recoveryJob?.isActive == true) return
        recoveryJob = serviceScope.launch {
            runRecoveryLadder(reason = reason, isQualityPass = isQualityPass)
        }
    }

    private suspend fun executeFreshScanReconnect(
        useFreshScan: Boolean,
        keepTunOpen: Boolean,
        forceFreshStart: Boolean
    ) {
        coordinator.reconnect(
            useFreshScan = useFreshScan,
            keepTunOpen = keepTunOpen,
            forceFreshStart = forceFreshStart
        )
        ServiceLocator.vpnController.updateRuntimeStatus { it.copy(applyingChanges = false) }
    }

    private suspend fun runRecoveryLadder(reason: String, isQualityPass: Boolean) = recoveryMutex.withLock {
        if (coordinator.isUserStopping || coordinator.isPaused) return@withLock
        val controller = ServiceLocator.vpnController
        val diagnostics = ServiceLocator.diagnosticsEngine
        val settingsRepo = ServiceLocator.settingsRepository
        val settings = settingsRepo.getSettings()
        if (!settings.autoHealEnabled) return@withLock

        val profile = settingsRepo.getActiveProfile()
        val route = currentConnectedRoute ?: profile.routeChain

        if (isQualityPass) {
            controller.updateRuntimeStatus { it.copy(optimizingConnection = true) }
        } else {
            if (!coordinator.enterRecovering()) return@withLock
        }
        acquireConnectingLocks()

        suspend fun recordAndPublish(step: String, outcome: String, latencyMs: Int? = null) {
            val list = autoHealPolicy.recordDecision(reason, step, outcome, latencyMs)
            LogRepository.i("AutoHeal", "reason=$reason step=$step outcome=$outcome latency=${latencyMs ?: -1}ms")
            controller.updateRuntimeStatus {
                it.copy(optimizingConnection = false, autoHealDecisions = list)
            }
        }

        try {
            // Step 1: Validate core via 4s SOCKS probe; if dead, restart core only with cached->hedged fast-connect
            val coreAliveBefore = diagnostics.verifyRealHttpsConnectivity(
                coordinator.activeSocksPort,
                coordinator.activeAuth,
                AutoHealPolicy.PROBE_TIMEOUT_MS
            )
            if (coreAliveBefore.isFailure) {
                val coreStep = coordinator.restartCoreOnly(useFreshScan = false)
                if (coreStep is TunnelLifecycleCoordinator.CoreStepResult.Ready) {
                    val afterCoreRestart = diagnostics.verifyRealHttpsConnectivity(
                        coreStep.socksPort,
                        coreStep.auth,
                        AutoHealPolicy.PROBE_TIMEOUT_MS
                    )
                    if (afterCoreRestart.isSuccess && !isQualityPass) {
                        val engineNow = tunManager.activeEngineType.takeIf { it != TunEngineType.NONE }
                            ?: currentConnectedTunEngine
                        coordinator.restoreConnectedAfterRecovery(engineNow, afterCoreRestart.getOrNull())
                        recordAndPublish("step1_restart_core", "recovered", afterCoreRestart.getOrNull())
                        return@withLock
                    }
                }
            } else if (!isQualityPass && !reason.startsWith("tx_up_rx_0") && !reason.startsWith("singbox_fatal")) {
                val engineNow = tunManager.activeEngineType.takeIf { it != TunEngineType.NONE }
                    ?: currentConnectedTunEngine
                coordinator.restoreConnectedAfterRecovery(engineNow, coreAliveBefore.getOrNull())
                recordAndPublish("step1_validate_core", "recovered", coreAliveBefore.getOrNull())
                return@withLock
            }

            if (coordinator.isUserStopping || coordinator.isPaused) return@withLock

            // Step 2: Restart only the TUN engine on the active core
            val currentPref = tunFailoverTracker.effectivePreferenceForSession(
                settings.tunEnginePreference,
                SingBoxTunEngine.isAvailable()
            )
            val tunRestartRes = coordinator.restartTunOnly(
                closeTunFd = false,
                preferenceOverride = currentPref,
                stopOnFailure = false
            )
            if (tunRestartRes is TunnelLifecycleCoordinator.TunStepResult.Ready) {
                val probeAfterTun = diagnostics.verifyRealHttpsConnectivity(
                    coordinator.activeSocksPort,
                    coordinator.activeAuth,
                    AutoHealPolicy.PROBE_TIMEOUT_MS
                )
                if (probeAfterTun.isSuccess) {
                    recordAndPublish("step2_restart_tun", "recovered", probeAfterTun.getOrNull())
                    return@withLock
                }
            }

            if (coordinator.isUserStopping || coordinator.isPaused) return@withLock

            // Step 3: Switch TUN engine sing-box <-> hev via TunFailoverTracker
            val failingEngine = currentConnectedTunEngine.takeIf { it != TunEngineType.NONE }
                ?: tunManager.activeEngineType
            val failover = tunFailoverTracker.recordFailureAndDecideSwitch(
                failingEngine = failingEngine,
                singBoxAvailable = SingBoxTunEngine.isAvailable(),
                reason = reason
            )
            if (failover is TunFailoverDecision.SwitchTo) {
                val switchPref = when (failover.targetEngine) {
                    TunEngineType.HEV_SOCKS5_TUNNEL ->
                        if (settings.tunEnginePreference == TunEnginePreference.HEV_SOCKS5_TCP_ONLY) {
                            TunEnginePreference.HEV_SOCKS5_TCP_ONLY
                        } else {
                            TunEnginePreference.HEV_SOCKS5_ONLY
                        }
                    TunEngineType.SING_BOX_LIBBOX -> TunEnginePreference.SINGBOX_ONLY
                    TunEngineType.NONE -> settings.tunEnginePreference
                }
                val switchRes = coordinator.restartTunOnly(
                    closeTunFd = false,
                    preferenceOverride = switchPref,
                    stopOnFailure = false
                )
                if (switchRes is TunnelLifecycleCoordinator.TunStepResult.Ready) {
                    sessionDurationTracker.onEngineSwitched(switchRes.engineType)
                    controller.emitUserNotice(failover.toastMessage)
                    val probeAfterSwitch = diagnostics.verifyRealHttpsConnectivity(
                        coordinator.activeSocksPort,
                        coordinator.activeAuth,
                        AutoHealPolicy.PROBE_TIMEOUT_MS
                    )
                    if (probeAfterSwitch.isSuccess) {
                        recordAndPublish(
                            "step3_switch_${switchRes.engineType.shortTag()}",
                            "recovered",
                            probeAfterSwitch.getOrNull()
                        )
                        return@withLock
                    }
                }
            }

            if (coordinator.isUserStopping || coordinator.isPaused) return@withLock

            // Step 4: Full reconnect with fresh scan (shared with manual bolt button)
            executeFreshScanReconnect(
                useFreshScan = true,
                keepTunOpen = settings.keepTunOnReconnect,
                forceFreshStart = false
            )
            val finalOutcome = if (coordinator.state == VpnState.CONNECTED) "recovered" else "failed"
            recordAndPublish("step4_fresh_scan_reconnect", finalOutcome, null)
            if (coordinator.state != VpnState.CONNECTED &&
                !coordinator.isUserStopping &&
                !coordinator.isPaused
            ) {
                LogRepository.w("AutoHeal", "All 4 recovery steps exhausted; tearing down zombie tunnel")
                val lostMsg = getString(R.string.notice_connection_lost_tap_reconnect)
                controller.emitUserNotice(lostMsg)
                coordinator.stop(
                    reason = DropReason.CORE_EXITED,
                    errorMessage = null,
                    suggestedFix = SuggestedFixAction.FRESH_SCAN,
                    stopService = true
                )
            }
        } finally {
            controller.updateRuntimeStatus { it.copy(optimizingConnection = false) }
        }
    }

    private suspend fun recordActiveSessionIfNeeded(reason: DropReason) {
        val finished = sessionDurationTracker.finishAndReset() ?: run {
            sessionUidBaselineCaptured = false
            return
        }
        val prev = ServiceLocator.vpnController.status.value
        val engine = prev.activeTunEngine.takeIf { it != TunEngineType.NONE }
            ?: finished.tunEngine.takeIf { it != TunEngineType.NONE }
            ?: currentConnectedTunEngine
        val route = currentConnectedRoute ?: finished.routeChain

        val uidNowRx = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
        val uidNowTx = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
        val uidDown = maxOf(
            lastSessionUidDownBytes,
            if (sessionUidBaselineCaptured) (uidNowRx - sessionStartUidRxBytes).coerceAtLeast(0L) else 0L
        )
        val uidUp = maxOf(
            lastSessionUidUpBytes,
            if (sessionUidBaselineCaptured) (uidNowTx - sessionStartUidTxBytes).coerceAtLeast(0L) else 0L
        )
        sessionUidBaselineCaptured = false

        val (readerDown, readerUp) = singBoxTrafficReader.sessionTotals()
        val useSingBoxAppTotals = engine == TunEngineType.SING_BOX_LIBBOX && singBoxTrafficReader.hasSamples()
        val appDown = if (useSingBoxAppTotals) readerDown else prev.sessionDownBytes
        val appUp = if (useSingBoxAppTotals) readerUp else prev.sessionUpBytes

        LogRepository.i(
            "NovaVpnService",
            "TrafficSummary: app-level down=$appDown up=$appUp, uid-level down=$uidDown up=$uidUp"
        )

        ServiceLocator.statsRepository.recordSession(
            SessionRecord(
                id = UUID.randomUUID().toString(),
                profileName = prev.activeProfileName.ifBlank { "Nova" },
                routeChain = route,
                tunEngine = engine,
                startedAtMs = finished.startedAtWallMs,
                durationSec = finished.durationSec,
                downloadBytes = appDown,
                uploadBytes = appUp,
                exitCountryCode = prev.exitCountryCode,
                dropReason = reason
            )
        )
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
                    val reasonSuffix = lastClassifiedExitReason?.summary?.let { " · $it" }.orEmpty()
                    updateNotification(getString(R.string.status_reconnecting) + " (#${decision.nextAttemptCount})" + reasonSuffix, isPaused = false)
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
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    delay(600L)
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val stillPresent = ConnectivityHelper.underlyingNetworkCapabilities(cm) != null
                    when (val action = networkIdentityPolicy.onNetworkLost(stillPresent)) {
                        is NetworkIdentityAction.EnterWaitingForNetwork -> {
                            val netLost = ExitReasonClassifier.classify(networkLost = true)
                            lastClassifiedExitReason = netLost
                            ServiceLocator.vpnController.updateRuntimeStatus {
                                it.copy(
                                    state = VpnState.RECONNECTING,
                                    waitingForNetwork = true,
                                    lastDropReason = DropReason.NETWORK_LOST,
                                    lastClassifiedExitReason = netLost.summary
                                )
                            }
                            updateNotification(getString(R.string.status_waiting_network) + " · " + netLost.summary, isPaused = false)
                        }
                        else -> Unit
                    }
                }
            }
        }
        networkCallback = cb
        val initialSnapshot = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
        pausedNetworkGuard.onCallbackRegistered(initialSnapshot)
        networkIdentityPolicy.onConnected(initialSnapshot)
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
        val capsNow = knownCaps ?: cm.getNetworkCapabilities(network) ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
        if (capsNow == null || capsNow.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
        val validatedNow = capsNow.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val snapshotNow = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
        when (val immediate = networkIdentityPolicy.onNetworkEvaluated(snapshotNow, validatedNow)) {
            is NetworkIdentityAction.NoOp -> {
                refreshUnderlyingNetworks(network)
            }
            is NetworkIdentityAction.ScheduleIdentityConfirm -> {
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    delay(immediate.delayMs.coerceAtLeast(NetworkIdentityPolicy.IDENTITY_CHANGE_SETTLE_MS))
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val settledCaps = ConnectivityHelper.underlyingNetworkCapabilities(cm) ?: return@launch
                    val settledValidated = settledCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val settledSnap = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
                    when (val confirmed = networkIdentityPolicy.onNetworkEvaluated(settledSnap, settledValidated)) {
                        is NetworkIdentityAction.TriggerReconnect -> {
                            LogRepository.i("NovaVpnService", "Confirmed network transition (${confirmed.reason}); reconnecting")
                            refreshUnderlyingNetworks()
                            ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
                            val profileSwitched = runCatching {
                                ServiceLocator.networkAutoApplyCoordinator.onPhysicalNetworkSwitched { msg ->
                                    ServiceLocator.vpnController.emitUserNotice(msg)
                                }
                            }.getOrDefault(false)
                            val settings = ServiceLocator.settingsRepository.getSettings()
                            executeFreshScanReconnect(
                                useFreshScan = false,
                                keepTunOpen = !profileSwitched && settings.keepTunOnReconnect,
                                forceFreshStart = profileSwitched
                            )
                        }
                        else -> Unit
                    }
                }
            }
            is NetworkIdentityAction.TriggerReconnect -> {
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    LogRepository.i("NovaVpnService", "Validated network returned (${immediate.reason}); reconnecting")
                    refreshUnderlyingNetworks(network)
                    ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
                    val profileSwitched = runCatching {
                        ServiceLocator.networkAutoApplyCoordinator.onPhysicalNetworkSwitched { msg ->
                            ServiceLocator.vpnController.emitUserNotice(msg)
                        }
                    }.getOrDefault(false)
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    executeFreshScanReconnect(
                        useFreshScan = false,
                        keepTunOpen = !profileSwitched && settings.keepTunOnReconnect,
                        forceFreshStart = profileSwitched
                    )
                }
            }
            is NetworkIdentityAction.EnterWaitingForNetwork -> Unit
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

    private fun updateNotification(
        text: String,
        isPaused: Boolean,
        allowWhileStopping: Boolean = false
    ) {
        if (!allowWhileStopping && (coordinator.isUserStopping || !isForegroundStarted)) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text, isPaused))
    }

    private fun startForegroundCompat(notification: Notification) {
        isForegroundStarted = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun removeForegroundNotificationAndCancel() {
        isForegroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    private fun stopForegroundAndSelf() {
        removeForegroundNotificationAndCancel()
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
        const val ACTION_RESTART_TUN_ONLY = "app.novavpn.ACTION_RESTART_TUN_ONLY"
        const val ACTION_STOP = "app.novavpn.ACTION_STOP"
        const val ACTION_PAUSE = "app.novavpn.ACTION_PAUSE"
        const val ACTION_RESUME = "app.novavpn.ACTION_RESUME"
        const val EXTRA_FRESH_SCAN = "extra_fresh_scan"
        const val EXTRA_FORCE_FRESH_TUN = "extra_force_fresh_tun"
        private const val NOTIFICATION_ID = 4201
        private const val CONSISTENCY_CHECK_INTERVAL_MS = 10_000L

        @Volatile
        private var activeInstance: NovaVpnService? = null

        fun markActiveStopRequested() {
            activeInstance?.markIntentionalStopImmediate()
        }
    }
}
