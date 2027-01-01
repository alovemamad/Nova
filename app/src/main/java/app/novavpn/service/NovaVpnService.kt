package app.novavpn.service

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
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
import app.novavpn.core.NovaTrace
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.firefox.FirefoxCore
import app.novavpn.core.firefox.FirefoxPhysicalNetworkObserver
import app.novavpn.core.firefox.FirefoxRecoveryAction
import app.novavpn.core.firefox.FirefoxRecoveryDecision
import app.novavpn.core.firefox.FirefoxStuckAction
import app.novavpn.core.firefox.FirefoxStuckDetector
import app.novavpn.core.firefox.Fx
import app.novavpn.core.firefox.FxUsage
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.core.net.OperatorDetector
import app.novavpn.core.power.PowerStateMonitor
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.reconnect.AutoHealPolicy
import app.novavpn.core.reconnect.DropCarrierPolicy
import app.novavpn.core.reconnect.NetworkIdentityAction
import app.novavpn.core.reconnect.NetworkIdentityPolicy
import app.novavpn.core.reconnect.NetworkLinkTracker
import app.novavpn.core.reconnect.ReconnectActionType
import app.novavpn.core.reconnect.ReconnectDecision
import app.novavpn.core.reconnect.ReconnectStateMachine
import app.novavpn.core.reconnect.SessionDurationTracker
import app.novavpn.core.reconnect.StallDetector
import app.novavpn.core.reconnect.TunFailoverDecision
import app.novavpn.core.reconnect.TunFailoverTracker
import app.novavpn.core.reconnect.WatchdogTrigger
import app.novavpn.core.reconnect.DeadTunnelRecoveryTracker
import app.novavpn.core.reconnect.PostRestartValidationPolicy
import app.novavpn.core.reconnect.ZeroRxSafetyNet
import app.novavpn.core.tun.TunnelHealthSampler
import app.novavpn.core.runCatchingCancellable
import app.novavpn.core.net.MtuOverhead
import app.novavpn.core.tun.AutoSelectConfig
import app.novavpn.core.tun.AutoSelectPolicy
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueAttemptSpec
import app.novavpn.core.tun.MasqueFallbackLadder
import app.novavpn.core.tun.SingBoxTrafficReader
import app.novavpn.core.tun.SingBoxTunEngine
import app.novavpn.core.tun.SingBoxWatchdog
import app.novavpn.core.tun.SmartAutoCandidate
import app.novavpn.core.tun.SmartAutoScorer
import app.novavpn.core.tun.SplitTunnelPlanner
import app.novavpn.core.tun.TunEngineManager
import app.novavpn.core.tun.TunFdIdentity
import app.novavpn.core.tun.TunFdReaper
import app.novavpn.core.tun.TunPathProbe
import app.novavpn.core.tun.shortTag
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.StopSource
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnState
import app.novavpn.domain.routing.GeoDatParser
import app.novavpn.domain.validation.InputValidators
import com.example.MainActivity
import com.example.R
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CompletableDeferred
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
import java.util.concurrent.ConcurrentHashMap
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
    private val physicalLinkTracker = NetworkLinkTracker(nowMs = { SystemClock.elapsedRealtime() })
    private val zeroRxSafetyNet = ZeroRxSafetyNet()
    private val deadTunnelRecoveryTracker = DeadTunnelRecoveryTracker(nowMs = { SystemClock.elapsedRealtime() })
    private val tunnelHealthSampler = TunnelHealthSampler()
    private lateinit var tunPathProbe: TunPathProbe
    private val knownVpnNetworkHandles = ConcurrentHashMap.newKeySet<Long>()
    private val shownH3BlockedNotices = ConcurrentHashMap.newKeySet<String>()
    private val sessionDurationTracker = SessionDurationTracker(
        elapsedMs = { SystemClock.elapsedRealtime() },
        wallMs = { System.currentTimeMillis() }
    )
    private val recoveryMutex = Mutex()
    private val stopCleanupMutex = Mutex()
    private val offlineSignalLock = Any()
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

    @Volatile
    private var hadBeenConnectedOnce: Boolean = false

    @Volatile
    private var trafficCheckInFlight: Boolean = false

    @Volatile
    private var activeConnectJob: Job? = null

    @Volatile
    private var sessionMasqueOverH2Override: Boolean? = null

    @Volatile
    private var activeSessionAttemptSpec: MasqueAttemptSpec? = null

    @Volatile
    private var activeSessionProfile: VpnProfile? = null

    @Volatile
    private var nextAttemptSpecOverride: MasqueAttemptSpec? = null

    @Volatile
    private var configuredRouteAtConnect: RouteChain = RouteChain.SMART_AUTO

    @Volatile
    private var activeSessionNetworkOperatorKey: String = ""

    @Volatile
    private var activeSessionTransport: NetworkTransportKind = NetworkTransportKind.OTHER

    @Volatile
    private var activeSessionDetectedEndpoint: String? = null

    @Volatile
    private var activeSessionMasqueOverH2: Boolean? = null

    @Volatile
    private var smartAutoDropH2PortCounter: Int = 0

    @Volatile
    private var smartAutoSwitchedInCurrentDrop: Boolean = false

    @Volatile
    private var dropCachedGatewaySniNextAttempt: Boolean = false

    @Volatile
    private var isAutomaticRestartInFlight: Boolean = false

    @Volatile
    private var forceResetTrafficTotalsNextConnect: Boolean = false

    @Volatile
    private var activeSessionIsFirefox: Boolean = false

    @Volatile
    private var activeSessionFirefoxSettings: FirefoxSettings? = null

    @Volatile
    private var activeExternalHevConfigPath: String? = null

    @Volatile
    private var activeExternalHevMtu: Int = app.novavpn.core.firefox.FirefoxVpnConfig.DEFAULT_MTU

    @Volatile
    private var activeFirefoxDirectApps: List<String> = emptyList()

    private val firefoxStuckDetector = FirefoxStuckDetector()
    private val fxJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var firefoxNetObserver: FirefoxPhysicalNetworkObserver? = null
    @Volatile
    private var activeAetherUpstreamPort: Int? = null
    @Volatile
    private var lastFirefoxChainRestartElapsedMs: Long = 0L
    private val fx502RestartTimestampsMs = ArrayDeque<Long>()
    private val exitLocationUnreadableCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val keepaliveStallTimestampsMs = ArrayDeque<Long>()
    private val autoSelectTriedIds = mutableSetOf<String>()
    private val autoSelectSweepMutex = Mutex()
    private var autoSelectSweepJob: Job? = null
    private val fxcoreRecoveryMutex = Mutex()
    private var fxNetRecoveryJob: Job? = null
    private var fxcoreExpiryJob: Job? = null

    private var offlineWaiter: CompletableDeferred<Unit>? = null
    private var telemetryJob: Job? = null
    private var consistencyJob: Job? = null
    private var dropRecoveryJob: Job? = null
    private var reconnectJob: Job? = null
    private var autoRestartJob: Job? = null
    private var postNetChangeProbeJob: Job? = null
    private var tunPathRecoveryJob: Job? = null
    private var coreTunnelEndedJob: Job? = null
    private var networkDebounceJob: Job? = null
    private var linkDownDebounceJob: Job? = null
    private var pauseAutoStopJob: Job? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private lateinit var pausedNetworkGuard: PausedNetworkMonitorController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastWakeLockRenewElapsedMs: Long = 0L
    private lateinit var powerStateMonitor: PowerStateMonitor
    private val singBoxTrafficReader = SingBoxTrafficReader(nowMs = { SystemClock.elapsedRealtime() })

    @Volatile
    private var lastUnstableComboEventElapsedMs: Long = 0L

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
            Intent(this, NovaVpnService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_STOP_SOURCE, StopSource.NOTIFICATION.name),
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

    private val reconnectPendingIntent: PendingIntent by lazy {
        PendingIntent.getService(
            this,
            4,
            Intent(this, NovaVpnService::class.java).setAction(ACTION_RECONNECT_NOW),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ServiceLocator.init(applicationContext)
        NovaVpnApplication.createNotificationChannels(this)
        powerStateMonitor = PowerStateMonitor(applicationContext).also { it.start() }
        tunPathProbe = TunPathProbe(
            context = applicationContext,
            healthSampler = tunnelHealthSampler,
            diagnosticsEngine = ServiceLocator.diagnosticsEngine
        ).also { it.startMonitoring() }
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
                } else if (activeSessionIsFirefox &&
                    activeSessionFirefoxSettings?.viaAether == true &&
                    binaryName == "libfxcore.so" &&
                    (coordinator.state == VpnState.CONNECTED ||
                        coordinator.state == VpnState.DEGRADED ||
                        coordinator.state == VpnState.VALIDATING ||
                        coordinator.state == VpnState.RECOVERING)
                ) {
                    if (!fxcoreRecoveryMutex.isLocked) {
                        LogRepository.w("FirefoxNet", "libfxcore.so exited unexpectedly ($exitCode) under AETHER_FIREFOX; trying fxcore-only recovery")
                        serviceScope.launch {
                            restartFxcoreOnly(trigger = "unexpected_exit_$exitCode")
                        }
                    }
                } else if (coordinator.state == VpnState.CONNECTED ||
                    coordinator.state == VpnState.DEGRADED ||
                    coordinator.state == VpnState.VALIDATING ||
                    coordinator.state == VpnState.RECOVERING
                ) {
                    triggerDropRecovery(DropReason.CORE_EXITED, "core_exit:$binaryName($exitCode)")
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
                } else if (coordinator.state == VpnState.CONNECTED ||
                    coordinator.state == VpnState.DEGRADED ||
                    coordinator.state == VpnState.VALIDATING ||
                    coordinator.state == VpnState.RECOVERING
                ) {
                    LogRepository.w("NovaVpnService", "Fatal tunnel error ($summary); handling drop")
                    serviceScope.launch {
                        runCatching {
                            val redacted = app.novavpn.domain.validation.InputValidators.redactSensitiveForLog(summary)
                            ServiceLocator.settingsRepository.updateSettings {
                                it.copy(lastConnectFailed = true, lastConnectError = redacted)
                            }
                        }
                        handleTunnelDrop(DropReason.CORE_EXITED, "fatal_tunnel_error:$summary")
                    }
                }
            },
            onFastWatchdogSignal = { summary ->
                if (!coordinator.isUserStopping &&
                    !coordinator.isPaused &&
                    !activeSessionIsFirefox &&
                    (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.DEGRADED)
                ) {
                    val now = SystemClock.elapsedRealtime()
                    val windowMs = 5L * 60L * 1_000L
                    val hitLimit = synchronized(keepaliveStallTimestampsMs) {
                        while (keepaliveStallTimestampsMs.isNotEmpty() && now - keepaliveStallTimestampsMs.first() > windowMs) {
                            keepaliveStallTimestampsMs.removeFirst()
                        }
                        keepaliveStallTimestampsMs.addLast(now)
                        keepaliveStallTimestampsMs.size >= 2
                    }
                    if (hitLimit) {
                        synchronized(keepaliveStallTimestampsMs) { keepaliveStallTimestampsMs.clear() }
                        serviceScope.launch {
                            if (!isAutomaticRestartInFlight && !coordinator.isUserStopping && !coordinator.isPaused) {
                                LogRepository.w(
                                    "Watchdog",
                                    "2x keepalive/watchdog stalls within 5m ($summary) -> advancing carrier ladder"
                                )
                                val switched = tryAutoSelectFailover("stall")
                                if (!switched) {
                                    recordDeadTunnelComboAndPrepareNext("keepalive_stall_2x_5m")
                                    val curSettings = ServiceLocator.settingsRepository.getSettings()
                                    requestSerializedAutoRestart(
                                        trigger = "keepalive_stall_2x_5m",
                                        useFreshScan = true,
                                        keepTunOpen = curSettings.keepTunOnReconnect,
                                        forceFreshStart = false,
                                        enableStage2Escalation = true
                                    )
                                }
                            }
                        }
                    } else {
                        LogRepository.w("Watchdog", "Fast watchdog signal (1/2 in 5m): $summary")
                    }
                }
            },
            onCoreTunnelEnded = { summary ->
                if (!coordinator.isUserStopping &&
                    !coordinator.isPaused &&
                    !activeSessionIsFirefox &&
                    (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.DEGRADED)
                ) {
                    val isExitUnreadable = summary.contains("exit location could not be read", ignoreCase = true)
                    var handledExitUnreadable = false
                    if (isExitUnreadable) {
                        val hits = exitLocationUnreadableCount.incrementAndGet()
                        LogRepository.w("CoreEvent", "MASQUE exit location unreadable ($hits/2): $summary")
                        if (hits >= 2) {
                            exitLocationUnreadableCount.set(0)
                            handledExitUnreadable = true
                            serviceScope.launch {
                                if (!isAutomaticRestartInFlight && !coordinator.isUserStopping && !coordinator.isPaused) {
                                    LogRepository.w("Watchdog", "2x consecutive exit-location-unreadable -> triggering fresh scan")
                                    val curSettings = ServiceLocator.settingsRepository.getSettings()
                                    requestSerializedAutoRestart(
                                        trigger = "exit_location_unreadable_2x",
                                        useFreshScan = true,
                                        keepTunOpen = curSettings.keepTunOnReconnect,
                                        forceFreshStart = false,
                                        enableStage2Escalation = true
                                    )
                                }
                            }
                        }
                    } else {
                        exitLocationUnreadableCount.set(0)
                    }
                    if (!handledExitUnreadable) {
                    val isNetUnreachable = summary.contains("network is unreachable", ignoreCase = true)
                    val waitMs = if (isNetUnreachable) 0L else CORE_TUNNEL_ENDED_WAIT_MS
                    if (isNetUnreachable) {
                        LogRepository.w(
                            "CoreEvent",
                            "Tunnel ended due to network unreachable ($summary); restarting immediately without 25s wait"
                        )
                    } else {
                        LogRepository.w(
                            "CoreEvent",
                            "Tunnel ended notification from core ($summary); awaiting self-reconnect for ${waitMs / 1000L}s"
                        )
                    }
                    val endedEpoch = coordinator.currentStopEpoch()
                    coreTunnelEndedJob?.cancel()
                    coreTunnelEndedJob = serviceScope.launch {
                        if (waitMs > 0L) delay(waitMs)
                        if (coordinator.isUserStopping ||
                            coordinator.isPaused ||
                            activeSessionIsFirefox ||
                            coordinator.currentStopEpoch() != endedEpoch
                        ) {
                            return@launch
                        }
                        val st = coordinator.state
                        if (st != VpnState.CONNECTED && st != VpnState.DEGRADED) return@launch
                        if (isAutomaticRestartInFlight) return@launch
                        val now = SystemClock.elapsedRealtime()
                        if (!deadTunnelRecoveryTracker.canRecover(now)) {
                            LogRepository.w(
                                "Watchdog",
                                "CoreEvent: 25s tunnel-ended timeout reached, but recovery rate-limited / on cooldown"
                            )
                            return@launch
                        }
                        deadTunnelRecoveryTracker.recordRecovery(now)
                        LogRepository.w(
                            "Watchdog",
                            "CoreEvent: no self-reconnect within ${CORE_TUNNEL_ENDED_WAIT_MS / 1000L}s after MASQUE tunnel ended -> starting Stage 1 recovery"
                        )
                        ServiceLocator.vpnController.updateRuntimeStatus { it.copy(deadTunnelRepairing = true) }
                        coordinator.enterDegraded(
                            currentConnectedTunEngine,
                            getString(R.string.status_dead_tunnel_repairing),
                            null
                        )
                        recordDeadTunnelComboAndPrepareNext("core_tunnel_ended_25s")
                        val curSettings = ServiceLocator.settingsRepository.getSettings()
                        requestSerializedAutoRestart(
                            trigger = "core_tunnel_ended_25s",
                            useFreshScan = nextAttemptSpecOverride?.useFreshScan == true || curSettings.freshAfterDrop,
                            keepTunOpen = curSettings.keepTunOnReconnect,
                            forceFreshStart = false,
                            enableStage2Escalation = true
                        )
                    }
                    }
                }
            },
            onCoreReconnected = { summary ->
                coreTunnelEndedJob?.cancel()
                coreTunnelEndedJob = null
                if (!coordinator.isUserStopping &&
                    !coordinator.isPaused &&
                    !activeSessionIsFirefox &&
                    (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.DEGRADED)
                ) {
                    LogRepository.i("CoreEvent", "Core self-reconnected ($summary); running Stage 0 + TunPathProbe")
                    triggerTunPathRecovery(trigger = "core_self_reconnect", runStage0BeforeProbe = true)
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
                val isFxIntent = intent.getBooleanExtra(EXTRA_FIREFOX_SESSION, false)
                val rawFxJson = intent.getStringExtra(EXTRA_FIREFOX_SETTINGS_JSON)
                pendingFailoverExcludedRoutes = emptySet()
                sessionMasqueOverH2Override = null
                nextAttemptSpecOverride = null
                activeSessionDetectedEndpoint = null
                activeSessionMasqueOverH2 = null
                smartAutoDropH2PortCounter = 0
                smartAutoSwitchedInCurrentDrop = false
                dropCachedGatewaySniNextAttempt = false
                ServiceLocator.vpnController.updateRuntimeStatus {
                    it.copy(autoSwitchedCarrier = false, activeMasqueOverH2 = null)
                }
                isAutomaticRestartInFlight = false
                reconnectJob?.cancel()
                reconnectJob = null
                autoRestartJob?.cancel()
                autoRestartJob = null
                dropRecoveryJob?.cancel()
                dropRecoveryJob = null
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (commandGeneration.get() != cmdGen || coordinator.currentStopEpoch() != enqueueEpoch) {
                        LogRepository.d("NovaVpnService", "ACTION_START superseded by newer stop/start command")
                        return@launch
                    }
                    val parsedFx = if (isFxIntent) {
                        rawFxJson?.let { raw ->
                            runCatching { fxJson.decodeFromString<FirefoxSettings>(raw).normalized() }.getOrNull()
                        } ?: ServiceLocator.firefoxSettingsRepository.getSettings()
                    } else {
                        null
                    }
                    val sessionKindChanged = activeSessionIsFirefox != isFxIntent &&
                        coordinator.state != VpnState.DISCONNECTED &&
                        coordinator.state != VpnState.ERROR
                    if (sessionKindChanged) {
                        coordinator.stop(
                            reason = DropReason.USER_DISCONNECTED,
                            errorMessage = null,
                            stopService = false
                        )
                    }
                    if (commandGeneration.get() != cmdGen) {
                        return@launch
                    }
                    activeSessionIsFirefox = isFxIntent
                    activeSessionFirefoxSettings = parsedFx
                    Fx.releaseManagementAsync()
                    if (isFxIntent) {
                        firefoxStuckDetector.resetAll()
                    }
                    when {
                        !sessionKindChanged && (
                            coordinator.state == VpnState.CONNECTED ||
                                coordinator.state == VpnState.DEGRADED ||
                                coordinator.state == VpnState.VALIDATING ||
                                coordinator.state == VpnState.RECONNECTING ||
                                coordinator.state == VpnState.RECOVERING ||
                                (forceFreshTun && (coordinator.state == VpnState.PAUSED || coordinator.state == VpnState.CONNECTING))
                            ) -> {
                            executeFreshScanReconnect(
                                useFreshScan = fresh,
                                keepTunOpen = !forceFreshTun && settings.keepTunOnReconnect,
                                forceFreshStart = forceFreshTun
                            )
                        }
                        coordinator.state != VpnState.CONNECTING &&
                            coordinator.state != VpnState.VALIDATING -> {
                            hadBeenConnectedOnce = false
                            tunFailoverTracker.resetSession()
                            activeConnectJob = coroutineContext[Job]
                            coordinator.start(
                                useFreshScan = fresh,
                                preCapturedEpoch = if (sessionKindChanged) null else enqueueEpoch
                            )
                        }
                    }
                }
            }
            ACTION_RESTART_TUN_ONLY -> {
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    if (coordinator.state == VpnState.CONNECTED ||
                        coordinator.state == VpnState.DEGRADED ||
                        coordinator.state == VpnState.RECOVERING
                    ) {
                        forceResetTrafficTotalsNextConnect = true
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
                val stopSource = StopSource.fromExtra(intent.getStringExtra(EXTRA_STOP_SOURCE))
                val stateNow = if (::coordinator.isInitialized) coordinator.state else VpnState.DISCONNECTED
                val connectedForMs = ServiceLocator.vpnController.status.value.uptimeSeconds.coerceAtLeast(0L) * 1_000L
                StopSource.logStopRequest(
                    source = stopSource,
                    caller = "NovaVpnService.ACTION_STOP",
                    state = stateNow,
                    connectedForMs = connectedForMs
                )
                if (StopSource.isExplicitUserDisconnect(stopSource)) {
                    ServiceLocator.vpnController.markUserStopped()
                }
                if (stopStartedElapsedMs == 0L) {
                    stopStartedElapsedMs = SystemClock.elapsedRealtime()
                }
                val classified = ExitReasonClassifier.classify(
                    intentionalStop = StopSource.isExplicitUserDisconnect(stopSource),
                    processName = if (StopSource.isExplicitUserDisconnect(stopSource)) "user" else stopSource.name.lowercase()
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
                autoRestartJob?.cancel()
                autoRestartJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                singBoxTrafficReader.stop()
                dropRecoveryJob?.cancel()
                dropRecoveryJob = null
                serviceScope.launch {
                    coordinator.pause()
                }
            }
            ACTION_RESUME -> {
                serviceScope.launch {
                    coordinator.resume()
                }
            }
            ACTION_RECONNECT_NOW -> {
                runCatching {
                    getSystemService(NotificationManager::class.java)
                        ?.cancel(NovaVpnApplication.KILL_RESTORE_NOTIFICATION_ID)
                }
                val taskRemovedAtMs = intent.getLongExtra(EXTRA_TASK_REMOVED_RESTART_AT_MS, 0L)
                if (taskRemovedAtMs > 0L) {
                    val returnMs = (SystemClock.elapsedRealtime() - taskRemovedAtMs).coerceAtLeast(0L)
                    LogRepository.i(
                        "NovaVpnService",
                        "Task removed restart completed ms=$returnMs state=${coordinator.state.name}"
                    )
                }
                val causePreCheck = intent.getStringExtra(EXTRA_RESTORE_CAUSE).orEmpty()
                if (causePreCheck == "PACKAGE_UPDATED") {
                    ServiceLocator.vpnController.clearUserStoppedCooldown()
                    val updateNotice = getString(R.string.msg_disconnected_after_update)
                    LogRepository.i("NovaVpnService", updateNotice)
                    if (isForegroundStarted) {
                        updateNotification(updateNotice, isPaused = false)
                    } else {
                        startForegroundCompat(buildNotification(updateNotice, isPaused = false))
                    }
                }
                if (!coordinator.isUserStopping) {
                    if (coordinator.isPaused) {
                        serviceScope.launch {
                            coordinator.resume()
                        }
                    } else if (coordinator.state == VpnState.DISCONNECTED ||
                        coordinator.state == VpnState.ERROR
                    ) {
                        val cmdGen = commandGeneration.incrementAndGet()
                        val enqueueEpoch = coordinator.currentStopEpoch()
                        stopStartedElapsedMs = 0L
                        val initialText = if (causePreCheck == "PACKAGE_UPDATED") {
                            getString(R.string.msg_disconnected_after_update)
                        } else {
                            getString(R.string.status_reconnecting)
                        }
                        startForegroundCompat(buildNotification(initialText, isPaused = false))
                        val causeExtra = causePreCheck
                        val pathExtra = intent.getStringExtra(EXTRA_RESTORE_PATH).orEmpty()
                        val killTsExtra = intent.getLongExtra(EXTRA_RESTORE_KILL_TS, 0L)
                        serviceScope.launch {
                            val settings = ServiceLocator.settingsRepository.getSettings()
                            if (commandGeneration.get() != cmdGen || coordinator.currentStopEpoch() != enqueueEpoch) {
                                return@launch
                            }
                            if (!settings.wasFirefoxActiveBeforeKill && !settings.wasVpnActiveBeforeKill) {
                                stopForegroundAndSelf("reconnect_inactive")
                                return@launch
                            }
                            val effectiveCause = causeExtra.ifBlank {
                                app.novavpn.core.ProcessExitTracker.getLastKillCause(applicationContext)
                            }
                            if (effectiveCause == "PACKAGE_UPDATED") {
                                ServiceLocator.vpnController.clearUserStoppedCooldown()
                                val updateNotice = getString(R.string.msg_disconnected_after_update)
                                LogRepository.i("NovaVpnService", updateNotice)
                                updateNotification(updateNotice, isPaused = false)
                            }
                            val effectivePath = pathExtra.ifBlank { "notification" }
                            val effectiveKillTs = if (killTsExtra > 0L) killTsExtra else System.currentTimeMillis()
                            app.novavpn.core.ProcessExitTracker.markRestoreStarted(
                                context = applicationContext,
                                killTimestampMs = effectiveKillTs,
                                causeTag = effectiveCause,
                                path = effectivePath
                            )
                            activeSessionIsFirefox = settings.wasFirefoxActiveBeforeKill
                            activeSessionFirefoxSettings = if (activeSessionIsFirefox) {
                                ServiceLocator.firefoxSettingsRepository.getSettings()
                            } else {
                                null
                            }
                            if (activeSessionIsFirefox) {
                                firefoxStuckDetector.resetAll()
                            }
                            hadBeenConnectedOnce = false
                            tunFailoverTracker.resetSession()
                            activeConnectJob = coroutineContext[Job]
                            coordinator.start(useFreshScan = false, preCapturedEpoch = enqueueEpoch)
                        }
                    } else if (coordinator.state == VpnState.CONNECTED ||
                        coordinator.state == VpnState.DEGRADED ||
                        coordinator.state == VpnState.VALIDATING ||
                        coordinator.state == VpnState.RECONNECTING ||
                        coordinator.state == VpnState.RECOVERING
                    ) {
                        updateNotification(getString(R.string.status_reconnecting), isPaused = false)
                        serviceScope.launch {
                            refreshUnderlyingNetworks()
                            val settings = ServiceLocator.settingsRepository.getSettings()
                            if (activeSessionIsFirefox) {
                                Fx.session?.sendControl("NET 1")
                                val softOk = withContext(Dispatchers.IO) {
                                    runCatching {
                                        Fx.session?.retryProxy()?.ok == true ||
                                            Fx.session?.reconnect()?.ok == true
                                    }.getOrDefault(false)
                                }
                                if (softOk) {
                                    LogRepository.i("FirefoxNet", "ACTION_RECONNECT_NOW soft reconnect succeeded")
                                    return@launch
                                }
                            }
                            requestSerializedAutoRestart(
                                trigger = "ACTION_RECONNECT_NOW",
                                useFreshScan = false,
                                keepTunOpen = settings.keepTunOnReconnect,
                                forceFreshStart = false
                            )
                        }
                    }
                } else if (coordinator.state == VpnState.DISCONNECTED ||
                    coordinator.state == VpnState.ERROR
                ) {
                    stopForegroundAndSelf("reconnect_user_stopping")
                }
            }
            null -> {
                // Service restarted by OS (START_STICKY)
                runCatching {
                    getSystemService(NotificationManager::class.java)
                        ?.cancel(NovaVpnApplication.KILL_RESTORE_NOTIFICATION_ID)
                }
                serviceScope.launch {
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    val lastCause = app.novavpn.core.ProcessExitTracker.getLastKillCause(applicationContext)
                    when {
                        settings.wasFirefoxActiveBeforeKill -> {
                            if (app.novavpn.core.ProcessExitTracker.shouldAllowStickyRestore(applicationContext)) {
                                LogRepository.i("NovaVpnService", "Restoring Firefox tunnel after process kill")
                                app.novavpn.core.ProcessExitTracker.markRestoreStarted(
                                    context = applicationContext,
                                    causeTag = lastCause,
                                    path = "sticky"
                                )
                                activeSessionIsFirefox = true
                                activeSessionFirefoxSettings = ServiceLocator.firefoxSettingsRepository.getSettings()
                                firefoxStuckDetector.resetAll()
                                coordinator.start(useFreshScan = false)
                            } else {
                                LogRepository.w("ProcessExit", "Sticky restore blocked by backoff (firefox)")
                                app.novavpn.core.ProcessExitTracker.logRestoreAttempt(lastCause, "sticky", "blocked", 0L)
                                stopForegroundAndSelf("sticky_backoff")
                            }
                        }
                        settings.wasVpnActiveBeforeKill -> {
                            if (app.novavpn.core.ProcessExitTracker.shouldAllowStickyRestore(applicationContext)) {
                                LogRepository.i("NovaVpnService", "Restoring tunnel after process kill")
                                app.novavpn.core.ProcessExitTracker.markRestoreStarted(
                                    context = applicationContext,
                                    causeTag = lastCause,
                                    path = "sticky"
                                )
                                activeSessionIsFirefox = false
                                activeSessionFirefoxSettings = null
                                coordinator.start(useFreshScan = false)
                            } else {
                                LogRepository.w("ProcessExit", "Sticky restore blocked by backoff")
                                app.novavpn.core.ProcessExitTracker.logRestoreAttempt(lastCause, "sticky", "blocked", 0L)
                                stopForegroundAndSelf("sticky_backoff")
                            }
                        }
                        else -> stopForegroundAndSelf("sticky_inactive")
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        super.onRevoke()
        val stateNow = if (::coordinator.isInitialized) coordinator.state else VpnState.DISCONNECTED
        val connectedForMs = ServiceLocator.vpnController.status.value.uptimeSeconds.coerceAtLeast(0L) * 1_000L
        StopSource.logStopRequest(
            source = StopSource.REVOKE,
            caller = "NovaVpnService.onRevoke",
            state = stateNow,
            connectedForMs = connectedForMs
        )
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
        removeForegroundNotificationAndCancel("on_revoke")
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
        val userStopping = if (::coordinator.isInitialized) coordinator.isUserStopping else false
        if (state != VpnState.DISCONNECTED && state != VpnState.ERROR && !userStopping) {
            val taskRemovedAtMs = SystemClock.elapsedRealtime()
            LogRepository.i(
                "NovaVpnService",
                "Task removed while state=${state.name}; scheduling immediate wake restart (taskRemovedAtMs=$taskRemovedAtMs)"
            )
            runCatching {
                val restartIntent = Intent(applicationContext, NovaVpnService::class.java)
                    .setAction(ACTION_RECONNECT_NOW)
                    .putExtra(EXTRA_TASK_REMOVED_RESTART_AT_MS, taskRemovedAtMs)
                val pendingIntent = PendingIntent.getService(
                    applicationContext,
                    4,
                    restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                getSystemService(AlarmManager::class.java)?.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    taskRemovedAtMs + 150L,
                    pendingIntent
                )
            }.onFailure { err ->
                LogRepository.w("NovaVpnService", "Task removed wake restart schedule failed: ${err.message}")
            }
        } else {
            removeForegroundNotificationAndCancel("on_task_removed_idle")
        }
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        markIntentionalStopImmediate()
        firefoxNetObserver?.stop()
        firefoxNetObserver = null
        runCatching { ServiceLocator.vpnController.stopFixedRelay() }
        if (::tunPathProbe.isInitialized) {
            tunPathProbe.stopMonitoring()
        }
        unregisterNetworkCallback()
        cancelBackgroundJobs()
        consistencyJob?.cancel()
        consistencyJob = null
        if (::powerStateMonitor.isInitialized) {
            powerStateMonitor.stop()
        }
        releaseLocks()
        removeForegroundNotificationAndCancel("on_destroy")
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
        val caps = ConnectivityHelper.underlyingNetworkCapabilities(cm) ?: return false
        return ConnectivityHelper.isNotSuspended(caps)
    }

    private fun hasHealthyValidatedPhysicalNetworkNow(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        return ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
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
                    isRecoveryLadderActive = dropRecoveryJob?.isActive == true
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

    private fun isCurrentPhysicalNetworkWifi(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = ConnectivityHelper.underlyingNetworkCapabilities(cm) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    private fun acquireConnectingLocks() {
        val powerState = if (::powerStateMonitor.isInitialized) powerStateMonitor.state.value else PowerStateMonitor.snapshotNow(this)
        if (wakeLock?.isHeld != true) {
            runCatching {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaVpn:CoreWakeLock")?.apply {
                    setReferenceCounted(false)
                    acquire(WAKELOCK_TIMEOUT_MS)
                }
                lastWakeLockRenewElapsedMs = SystemClock.elapsedRealtime()
            }
        }
        if (wifiLock?.isHeld != true && isCurrentPhysicalNetworkWifi()) {
            runCatching {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerState.screenOn) {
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

    private fun updateLocksForTraffic(hasActiveTraffic: Boolean, isScreenOn: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val state = coordinator.state
        val connecting = state == VpnState.CONNECTING || state == VpnState.RECONNECTING || state == VpnState.VALIDATING
        if (connecting || (state == VpnState.CONNECTED && hasActiveTraffic)) {
            if (wakeLock?.isHeld != true || now - lastWakeLockRenewElapsedMs >= WAKELOCK_RENEW_INTERVAL_MS) {
                runCatching {
                    val pm = getSystemService(PowerManager::class.java)
                    if (wakeLock == null) {
                        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NovaVpn:CoreWakeLock")?.apply {
                            setReferenceCounted(false)
                        }
                    }
                    wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
                    lastWakeLockRenewElapsedMs = now
                }
            }
        } else if (state == VpnState.CONNECTED && !hasActiveTraffic) {
            releaseWakeLockOnly()
        }
        val onWifi = isCurrentPhysicalNetworkWifi()
        if (!onWifi || (state != VpnState.CONNECTED && !connecting)) {
            runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
            wifiLock = null
        } else if (wifiLock?.isHeld != true && isScreenOn) {
            acquireConnectingLocks()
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
        signalPhysicalNetworkAvailable()
        dropRecoveryJob?.cancel()
        dropRecoveryJob = null
        pauseAutoStopJob?.cancel()
        pauseAutoStopJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        singBoxTrafficReader.stop()
        reconnectJob?.cancel()
        reconnectJob = null
        autoRestartJob?.cancel()
        autoRestartJob = null
        isAutomaticRestartInFlight = false
        postNetChangeProbeJob?.cancel()
        postNetChangeProbeJob = null
        tunPathRecoveryJob?.cancel()
        tunPathRecoveryJob = null
        coreTunnelEndedJob?.cancel()
        coreTunnelEndedJob = null
        networkDebounceJob?.cancel()
        networkDebounceJob = null
        linkDownDebounceJob?.cancel()
        linkDownDebounceJob = null
        if (::pausedNetworkGuard.isInitialized) {
            pausedNetworkGuard.onResumedOrStopped()
        }
        firefoxNetObserver?.stop()
        firefoxNetObserver = null
        fxNetRecoveryJob?.cancel()
        fxNetRecoveryJob = null
        fxcoreExpiryJob?.cancel()
        fxcoreExpiryJob = null
        activeAetherUpstreamPort = null
    }

    private fun requestSerializedAutoRestart(
        trigger: String,
        useFreshScan: Boolean,
        keepTunOpen: Boolean,
        forceFreshStart: Boolean,
        enableStage2Escalation: Boolean = false
    ) {
        if (coordinator.isUserStopping || coordinator.isPaused) return
        if (isAutomaticRestartInFlight && autoRestartJob?.isActive == true) {
            LogRepository.i("NovaVpnService", "Auto-restart [$trigger] deduplicated (already in flight)")
            return
        }
        isAutomaticRestartInFlight = true
        val epoch = coordinator.currentStopEpoch()
        autoRestartJob = serviceScope.launch {
            try {
                if (coordinator.isUserStopping || coordinator.isPaused || coordinator.currentStopEpoch() != epoch) {
                    return@launch
                }
                val nowStart = SystemClock.elapsedRealtime()
                val effectiveKeepTunOpen = deadTunnelRecoveryTracker.resolveKeepTunOpenForRecovery(
                    requestedKeepTunOpen = keepTunOpen,
                    now = nowStart
                )
                val downgradedToStage2 = keepTunOpen && !effectiveKeepTunOpen
                val effectiveUseFreshScan = useFreshScan || downgradedToStage2
                val effectiveForceFreshStart = forceFreshStart || downgradedToStage2
                if (downgradedToStage2) {
                    LogRepository.w(
                        "Watchdog",
                        "Auto-restart [$trigger] consecutive soft restart blocked within 5m -> escalating to Stage 2 full restart (keepTunOpen=false)"
                    )
                } else if (effectiveKeepTunOpen) {
                    deadTunnelRecoveryTracker.recordSoftRestart(nowStart)
                }
                forceResetTrafficTotalsNextConnect = true
                LogRepository.i(
                    "NovaVpnService",
                    "Auto-restart [$trigger] starting (freshScan=$effectiveUseFreshScan, keepTunOpen=$effectiveKeepTunOpen, freshStart=$effectiveForceFreshStart)"
                )
                executeFreshScanReconnect(
                    useFreshScan = effectiveUseFreshScan,
                    keepTunOpen = effectiveKeepTunOpen,
                    forceFreshStart = effectiveForceFreshStart
                )
                if (enableStage2Escalation &&
                    !coordinator.isUserStopping &&
                    !coordinator.isPaused &&
                    coordinator.currentStopEpoch() == epoch
                ) {
                    val currentSettings = ServiceLocator.settingsRepository.getSettings()
                    val isConnectedNow = coordinator.state == VpnState.CONNECTED
                    val needOsValidation = !activeSessionIsFirefox &&
                        currentSettings.vpnMode == VpnMode.VPN &&
                        ::tunPathProbe.isInitialized
                    val vpnValidated = if (isConnectedNow && needOsValidation) {
                        tunPathProbe.awaitVpnNetworkValidated(PostRestartValidationPolicy.VALIDATION_TIMEOUT_MS)
                    } else {
                        isConnectedNow
                    }
                    val decision = PostRestartValidationPolicy.evaluate(
                        isConnectedState = coordinator.state == VpnState.CONNECTED,
                        vpnNetworkValidated = vpnValidated,
                        wasStage1SoftRestart = effectiveKeepTunOpen
                    )
                    if (decision.shouldEscalateToStage2 &&
                        !coordinator.isUserStopping &&
                        !coordinator.isPaused &&
                        coordinator.currentStopEpoch() == epoch
                    ) {
                        LogRepository.w(
                            "Watchdog",
                            "Auto-restart [$trigger] post-restart validation failed (${decision.reason}) -> Stage 2 full restart (keepTunOpen=false)"
                        )
                        prepareSmartAutoDropSwitch("stage2_$trigger", isStage2 = true)
                        forceResetTrafficTotalsNextConnect = true
                        executeFreshScanReconnect(
                            useFreshScan = true,
                            keepTunOpen = false,
                            forceFreshStart = true
                        )
                    }
                }
            } finally {
                isAutomaticRestartInFlight = false
            }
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
                val isFx = activeSessionIsFirefox
                val profile = if (isFx) {
                    val fx = activeSessionFirefoxSettings ?: ServiceLocator.firefoxSettingsRepository.getSettings().also {
                        activeSessionFirefoxSettings = it
                    }
                    fx.toTransientProfile()
                } else {
                    resolveActiveProfileWithTempOverride(settingsRepo.getActiveProfile())
                }
                reconnectMachine.updateConfig(settings.preferLastGoodGateway, profile.pingFailureLimit)

                controller.updateSessionProxyAuth(null)
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.CONNECTING,
                        activeProfileName = profile.name,
                        activeRoute = profile.routeChain,
                        activeProtocol = profile.aetherProtocol,
                        activeSni = if (isFx) null else profile.masqueSni.ifBlank { null },
                        isFirefoxSession = isFx,
                        deadTunnelRepairing = false,
                        unstableRouteNotice = null,
                        unstableRouteNetworkOpKey = null,
                        canRetryPreferredRoute = false,
                        errorMessage = null,
                        suggestedFix = SuggestedFixAction.NONE,
                        smartAutoDecisionReason = null,
                        sessionProxyUser = null,
                        sessionProxyPass = null,
                        tunnelSocksPort = 0,
                        tunnelSocksUsesAuth = false
                    )
                }
                updateNotification(getString(R.string.status_connecting), isPaused = false)
            }

            override suspend fun onValidating(route: RouteChain, tunEngine: TunEngineType) {
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.VALIDATING,
                        activeRoute = route,
                        activeTunEngine = tunEngine,
                        smartProbeStatus = getString(R.string.status_validating),
                        tunnelValidationNote = null
                    )
                }
                updateNotification(getString(R.string.status_validating), isPaused = false)
            }

            override suspend fun validateConnectedTunnel(
                route: RouteChain,
                tunEngine: TunEngineType,
                socksPort: Int,
                auth: SessionProxyAuth?,
                isUserStopping: () -> Boolean
            ): TunnelLifecycleCoordinator.TunnelValidationResult {
                if (isUserStopping()) {
                    return TunnelLifecycleCoordinator.TunnelValidationResult.Failed(
                        reason = DropReason.USER_DISCONNECTED,
                        errorMessage = "Stopped by user",
                        suggestedFix = SuggestedFixAction.NONE
                    )
                }
                if (tunInterface == null || !tunManager.isRunning()) {
                    return TunnelLifecycleCoordinator.TunnelValidationResult.Failed(
                        reason = DropReason.TUN_START_FAILED,
                        errorMessage = "TUN interface is not running after startup",
                        suggestedFix = SuggestedFixAction.SWITCH_TO_HEV_TUN
                    )
                }
                trafficCheckInFlight = true
                val probe = try {
                    ServiceLocator.diagnosticsEngine.verifyTunnelTraffic(
                        socksPort = socksPort,
                        auth = auth,
                        route = route.name
                    )
                } finally {
                    trafficCheckInFlight = false
                }
                if (isUserStopping()) {
                    return TunnelLifecycleCoordinator.TunnelValidationResult.Failed(
                        reason = DropReason.USER_DISCONNECTED,
                        errorMessage = "Stopped by user",
                        suggestedFix = SuggestedFixAction.NONE
                    )
                }
                if (probe.isSuccess) {
                    return TunnelLifecycleCoordinator.TunnelValidationResult.Valid(pingMs = probe.getOrNull())
                }
                val reason = probe.exceptionOrNull()?.message
                    ?.let { InputValidators.redactSensitiveForLog(it) }
                    ?.take(180)
                    ?: "TrafficCheck failed: no expected HTTP response"
                LogRepository.w("TrafficCheck", "TUN validation rejected route=$route reason=$reason")
                serviceScope.launch {
                    runCatching { tryAutoSelectFailover("trafficcheck", triggerRestart = false) }
                }
                return TunnelLifecycleCoordinator.TunnelValidationResult.Failed(
                    reason = DropReason.CORE_EXITED,
                    errorMessage = reason,
                    suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
                )
            }

            override suspend fun onDegraded(
                route: RouteChain,
                tunEngine: TunEngineType,
                reason: String,
                pingMs: Int?
            ) {
                LogRepository.w("NovaVpnService", "Tunnel entered DEGRADED state ($route/$tunEngine): $reason")
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.DEGRADED,
                        activeRoute = route,
                        activeTunEngine = tunEngine,
                        tunnelValidationNote = reason,
                        pingMs = pingMs ?: it.pingMs,
                        smartProbeStatus = getString(R.string.status_degraded)
                    )
                }
                updateNotification(getString(R.string.status_degraded), isPaused = false)
            }

            override suspend fun onDisconnecting() {
                coreTunnelEndedJob?.cancel()
                coreTunnelEndedJob = null
                telemetryJob?.cancel()
                telemetryJob = null
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.DISCONNECTING,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L,
                        smartProbeStatus = getString(R.string.status_disconnecting)
                    )
                }
                updateNotification(getString(R.string.status_disconnecting), isPaused = false, allowWhileStopping = true)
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
                val isFx = activeSessionIsFirefox
                val fxOverride = if (isFx) {
                    activeSessionFirefoxSettings ?: ServiceLocator.firefoxSettingsRepository.getSettings().also {
                        activeSessionFirefoxSettings = it
                    }
                } else {
                    null
                }
                val rawProfile = if (isFx && fxOverride != null) {
                    fxOverride.toTransientProfile()
                } else {
                    resolveActiveProfileWithTempOverride(settingsRepo.getActiveProfile())
                }
                configuredRouteAtConnect = rawProfile.routeChain
                val profile = rawProfile
                val networkKey = ConnectivityHelper.currentNetworkKey(applicationContext)
                val networkOpKey = ConnectivityHelper.currentNetworkOperatorKey(
                    applicationContext,
                    settings.manualOperatorOverride
                )
                val cmNow = getSystemService(ConnectivityManager::class.java)
                val currentSnapshot = cmNow?.let { PausedNetworkPolicy.capturePhysicalNetworkSnapshot(it) }
                val currentTransport = currentSnapshot?.transport ?: NetworkTransportKind.OTHER
                val prevOpKey = activeSessionNetworkOperatorKey
                val prevTransport = activeSessionTransport
                val opOrTransportChanged = !isFx && (
                    (prevOpKey.isNotEmpty() && networkOpKey != prevOpKey) ||
                        (prevTransport != NetworkTransportKind.OTHER && currentTransport != NetworkTransportKind.OTHER && currentTransport != prevTransport)
                    )
                if (opOrTransportChanged) {
                    dropCachedGatewaySniNextAttempt = true
                    ServiceLocator.networkProfiler.clearCache()
                    LogRepository.i(
                        "NetEvent",
                        "Operator/transport changed ($prevOpKey/$prevTransport -> $networkOpKey/$currentTransport); invalidated NetProfile & dropping cached gateway/SNI before carrier selection"
                    )
                }
                val shouldDropCached = dropCachedGatewaySniNextAttempt
                dropCachedGatewaySniNextAttempt = false
                if (shouldDropCached) {
                    AetherCoreAdapter.clearAetherStateCacheFiles(java.io.File(applicationContext.filesDir, "nova_core"))
                    nextAttemptSpecOverride = nextAttemptSpecOverride?.copy(
                        sni = "",
                        useFreshScan = true,
                        endpointOverride = nextAttemptSpecOverride?.endpointOverride?.takeIf {
                            configuredRouteAtConnect == RouteChain.SMART_AUTO && smartAutoSwitchedInCurrentDrop
                        }
                    )
                }
                activeSessionNetworkOperatorKey = networkOpKey
                activeSessionTransport = currentTransport
                val hasGlobalIpv6 = ConnectivityHelper.hasGlobalIpv6Address(applicationContext)
                val isAutoRestart = useFreshScan || isAutomaticRestartInFlight || hadBeenConnectedOnce
                val initialSpec = if (isFx) null else nextAttemptSpecOverride

                val excluded = if (isFx) emptySet() else pendingFailoverExcludedRoutes
                val outcome = orchestrator.startCoreAndProbe(
                    coreManager = coreManager,
                    settings = settings,
                    profile = profile,
                    networkKey = networkKey,
                    useFreshScan = useFreshScan || shouldDropCached || initialSpec?.useFreshScan == true,
                    hadBeenConnectedOnce = hadBeenConnectedOnce,
                    isNetworkOnline = { hasPhysicalNetworkNow() },
                    waitForOnline = { waitUntilPhysicalNetworkAvailable() },
                    isCancelled = isUserStopping,
                    onProbeProgress = { label -> controller.updateSmartProbeStatus(label) },
                    verifyHttpsAfterCoreStart = true,
                    allowCrossRouteFallback = !isFx && excluded.isNotEmpty(),
                    excludedRoutesOnFailover = excluded,
                    networkOperatorKey = networkOpKey,
                    hasGlobalIpv6 = hasGlobalIpv6,
                    isAutomaticRestart = isAutoRestart,
                    initialAttemptSpec = initialSpec,
                    firefoxSettingsOverride = fxOverride,
                    onExitCountryFallbackNotice = { notice -> controller.emitUserNotice(notice) },
                    onUnstableRouteFallback = { exitCountry, opKey ->
                        controller.updateRuntimeStatus { st ->
                            st.copy(
                                unstableRouteNotice = formatUnstableRouteNotice(exitCountry),
                                unstableRouteNetworkOpKey = opKey.ifBlank { null },
                                canRetryPreferredRoute = true
                            )
                        }
                    },
                    isPhysicalLinkHealthy = { hasHealthyValidatedPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown },
                    waitForValidatedOnline = { timeoutMs -> waitUntilPhysicalLinkValidated(timeoutMs) },
                    dropCachedGatewayAndSni = shouldDropCached
                )

                return when (outcome) {
                    is CoreProbeOutcome.Ready -> {
                        latestCompiledGeo = outcome.compiledGeoRules
                        latestProbeReady = outcome
                        activeExternalHevConfigPath = outcome.externalHevConfigPath
                        activeExternalHevMtu = outcome.externalHevMtu
                        activeFirefoxDirectApps = outcome.firefoxDirectApps
                        activeSessionAttemptSpec = outcome.sessionAttemptSpec
                        activeSessionProfile = outcome.sessionProfile
                        activeSessionDetectedEndpoint = outcome.detectedEndpoint
                        activeSessionMasqueOverH2 = outcome.activeMasqueOverH2 ?: outcome.sessionProfile?.masqueOverH2
                        nextAttemptSpecOverride = null
                        val fallbackReqCc = outcome.exitCountryFallbackRequested?.trim()?.uppercase().orEmpty()
                        val reqCc = fallbackReqCc.ifEmpty {
                            InputValidators.normalizeExitCountry(
                                (outcome.sessionProfile ?: profile).effectiveExitCountry
                            )
                        }
                        val actualCc = outcome.detectedExitCountry?.trim()?.uppercase().orEmpty()
                            .ifEmpty { if (fallbackReqCc.isNotEmpty()) "IR" else "" }
                        val slowNow = outcome.psiphonSlow ||
                            app.novavpn.core.process.PsiphonHealthTracker.isSlow(networkOpKey, reqCc) ||
                            app.novavpn.core.net.diag.NetworkKnowledgeStore.isPsiphonSlow(networkOpKey, reqCc)
                        if (actualCc.isNotEmpty() || reqCc.isNotEmpty() || !outcome.exitCountryFallbackNotice.isNullOrBlank() || slowNow) {
                            controller.updateRuntimeStatus { st ->
                                st.copy(
                                    exitCountryCode = actualCc.ifBlank { st.exitCountryCode },
                                    exitCountryVerified = actualCc.isNotEmpty() || st.exitCountryVerified,
                                    exitCountryRequested = reqCc.ifBlank { null },
                                    exitCountryNotice = outcome.exitCountryFallbackNotice,
                                    psiphonSlow = slowNow,
                                    connectionExit = app.novavpn.domain.model.ConnectionExit(
                                        actualCountry = actualCc,
                                        requestedCountry = reqCc,
                                        verified = actualCc.isNotEmpty()
                                    )
                                )
                            }
                        }
                        isAutomaticRestartInFlight = (autoRestartJob?.isActive == true)
                        if (isFx) {
                            activeAetherUpstreamPort = outcome.plan.internalChainPort
                            firefoxStuckDetector.onSessionReady()
                        } else {
                            activeAetherUpstreamPort = null
                        }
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
                        activeSessionAttemptSpec = null
                        activeSessionProfile = null
                        activeSessionDetectedEndpoint = null
                        activeSessionMasqueOverH2 = null
                        nextAttemptSpecOverride = null
                        isAutomaticRestartInFlight = (autoRestartJob?.isActive == true)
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
                val profile = if (activeSessionIsFirefox) {
                    activeSessionProfile
                        ?: activeSessionFirefoxSettings?.toTransientProfile()
                        ?: settingsRepo.getActiveProfile()
                } else {
                    activeSessionProfile ?: settingsRepo.getActiveProfile()
                }

                val finalizedRoute = latestProbeReady?.route ?: profile.routeChain
                val finalizedProto = latestProbeReady?.sessionProfile?.aetherProtocol ?: profile.aetherProtocol
                val finalizedH2 = latestProbeReady?.activeMasqueOverH2
                    ?: activeSessionMasqueOverH2
                    ?: profile.masqueOverH2
                val opKeyForMtu = activeSessionNetworkOperatorKey.ifBlank {
                    ConnectivityHelper.currentNetworkOperatorKey(applicationContext, settings.manualOperatorOverride)
                }
                val effectiveTunMtu = resolveFinalizedTunMtu(
                    route = finalizedRoute,
                    protocol = finalizedProto,
                    masqueOverH2 = finalizedH2,
                    customNetworkMtu = settings.customMtuPerNetwork[opKeyForMtu]
                )
                val finalizedProfile = profile.copy(
                    routeChain = finalizedRoute,
                    aetherProtocol = finalizedProto,
                    masqueOverH2 = finalizedH2,
                    mtu = effectiveTunMtu
                )

                var pfd = tunInterface
                var createdHere = false
                if (pfd == null) {
                    val builtResult = buildVpnInterface(settings, finalizedProfile)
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
                val effectiveRoute = finalizedRoute
                val externalHevPath = if (activeSessionIsFirefox && RouteChain.isFirefoxRoute(effectiveRoute)) {
                    activeExternalHevConfigPath
                } else {
                    null
                }
                val tunRes = if (externalHevPath != null) {
                    val dupFd = runCatching { ParcelFileDescriptor.dup(pfd.fileDescriptor) }.getOrNull()
                    if (dupFd == null) {
                        Result.failure(IllegalStateException("Failed to duplicate TUN fd for external hev-socks5-tunnel"))
                    } else {
                        LogRepository.i(
                            "FirefoxTun",
                            "Starting external hev-socks5-tunnel mtu=$activeExternalHevMtu directApps=${activeFirefoxDirectApps.size}"
                        )
                        tunManager.startExternalHev(
                            configPath = externalHevPath,
                            tunInterface = dupFd
                        )
                    }
                } else {
                    val effectivePref = preferenceOverride ?: tunFailoverTracker.effectivePreferenceForSession(
                        userPreference = settings.tunEnginePreference,
                        singBoxAvailable = SingBoxTunEngine.isAvailable()
                    )
                    tunManager.startTun(
                        tunInterface = pfd,
                        socksPort = socksPort,
                        auth = auth,
                        profile = finalizedProfile,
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
                }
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
                dropRecoveryJob?.cancel()
                dropRecoveryJob = null
                signalPhysicalNetworkAvailable()
                stopCleanupMutex.withLock {
                    withContext(NonCancellable) {
                        val engineTag = tunManager.activeEngineType.shortTag()
                        val stopStartMs = SystemClock.elapsedRealtime()
                        var engineStoppedLogged = false
                        var fdClosedLogged = false
                        var ifaceClosedLogged = false

                        val completed = withTimeoutOrNull(6_000L) {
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
                            LogRepository.w("NovaVpnService", "Stop: cleanup hit 6.0s bound; forcing immediate fallback close")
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
                coreTunnelEndedJob?.cancel()
                coreTunnelEndedJob = null
                pausedNetworkGuard.onResumedOrStopped()
                releaseWakeLockOnly()
                runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
                wifiLock = null
                lastCoreAliveElapsedMs = SystemClock.elapsedRealtime()
                stopStartedElapsedMs = 0L
                lastClassifiedExitReason = null
                val settings = settingsRepo.getSettings()
                val profile = activeSessionProfile ?: settingsRepo.getActiveProfile()
                isAutomaticRestartInFlight = (autoRestartJob?.isActive == true)
                val activeSniValue = (activeSessionAttemptSpec?.sni ?: profile.masqueSni).ifBlank { null }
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
                    val aetherVer = if (route != RouteChain.FIREFOX &&
                        route != RouteChain.PSIPHON_ONLY &&
                        route != RouteChain.TOR_ONLY
                    ) {
                        AetherCoreAdapter.displayVersion()
                    } else {
                        ""
                    }
                    val summary = app.novavpn.core.tun.TunnelStartOrchestrator.formatConnectSummary(
                        route = route,
                        carrier = probeMeta?.carrierLabel?.ifBlank { profile.aetherProtocol.name } ?: profile.aetherProtocol.name,
                        usedSavedEndpoint = probeMeta?.usedSavedEndpoint ?: false,
                        usedQuickCache = probeMeta?.usedQuickCache ?: false,
                        winningCandidate = probeMeta?.winningCandidate ?: route.name,
                        timeToConnectedMs = elapsedMs,
                        aetherVersion = aetherVer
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
                val isFx = activeSessionIsFirefox || RouteChain.isFirefoxRoute(route)
                if (isFx) {
                    settingsRepo.setFirefoxActiveState(true)
                } else {
                    settingsRepo.setVpnActiveState(true)
                }
                app.novavpn.core.ProcessExitTracker.setLastSessionConnected(applicationContext, true)
                app.novavpn.core.ProcessExitTracker.onTunnelConnectedAfterKill(applicationContext)
                hadBeenConnectedOnce = true
                reconnectMachine.reset()
                zeroRxSafetyNet.reset()
                if (::tunPathProbe.isInitialized) {
                    tunPathProbe.resetSession()
                }
                if (!resumed) {
                    autoHealPolicy.reset()
                }
                sessionDurationTracker.onConnected(routeChain = route, tunEngine = tunEngine)
                currentConnectedRoute = route
                currentConnectedTunEngine = tunEngine
                refreshUnderlyingNetworks()
                val cm = getSystemService(ConnectivityManager::class.java)
                networkIdentityPolicy.onConnected(PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm))
                val operatorInfo = OperatorDetector.detect(applicationContext, settings.manualOperatorOverride)
                val operatorLabel = OperatorDetector.displayLabel(
                    operatorId = operatorInfo.operatorId,
                    detectedCarrier = operatorInfo.carrierName,
                    isFa = settings.language.name == "FA"
                )
                val opKeyForHeaderMtu = activeSessionNetworkOperatorKey.ifBlank {
                    ConnectivityHelper.currentNetworkOperatorKey(applicationContext, settings.manualOperatorOverride)
                }
                val headerTunMtu = resolveFinalizedTunMtu(
                    route = route,
                    protocol = profile.aetherProtocol,
                    masqueOverH2 = activeSessionMasqueOverH2 ?: profile.masqueOverH2,
                    customNetworkMtu = settings.customMtuPerNetwork[opKeyForHeaderMtu]
                )
                synchronized(autoSelectTriedIds) { autoSelectTriedIds.clear() }
                startAutoSelectSweepLoopIfNeeded()
                LogRepository.i(
                    "SessionHeader",
                    InputValidators.redactSensitiveForLog(
                        "operator=${operatorInfo.operatorId.name} sim=${operatorInfo.simOperatorId.name} key=$opKeyForHeaderMtu carrier=${operatorInfo.carrierName.ifBlank { "none" }} " +
                            "transport=${operatorInfo.transport} route=${route.name} engine=${tunEngine.shortTag()} " +
                            "mtu=$headerTunMtu ech=off connect_ms=$elapsedMs resumed=$resumed"
                    )
                )

                smartAutoSwitchedInCurrentDrop = false
                controller.updateSessionProxyAuth(auth)
                val resolvedActiveH2 = activeSessionMasqueOverH2 ?: profile.masqueOverH2
                controller.updateRuntimeStatus {
                    it.copy(
                        state = VpnState.CONNECTED,
                        activeProfileName = profile.name,
                        activeRoute = route,
                        activeProtocol = profile.aetherProtocol,
                        activeMasqueOverH2 = resolvedActiveH2,
                        activeSni = activeSniValue,
                        activeTunEngine = tunEngine,
                        isFirefoxSession = isFx,
                        pingMs = pingMs ?: it.pingMs,
                        smartProbeStatus = null,
                        smartAutoDecisionReason = probeMeta?.smartAutoDecisionReason ?: it.smartAutoDecisionReason,
                        tunnelValidationNote = null,
                        deadTunnelRepairing = false,
                        activeOperator = operatorInfo.operatorId,
                        activeOperatorName = operatorLabel,
                        exitCountryVerified = if (resumed) it.exitCountryVerified else false,
                        reconnectAttempt = 0,
                        socksPort = socksPort,
                        tunnelSocksHost = "127.0.0.1",
                        tunnelSocksPort = socksPort,
                        tunnelSocksUsesAuth = auth != null,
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
                controller.syncFixedRelay(settings, socksPort, auth)
                val effectivePingLimit = AutoHealPolicy.monitorFailureThreshold(route, profile.pingFailureLimit)
                reconnectMachine.updateConfig(settings.preferLastGoodGateway, effectivePingLimit)
                updateNotification(getString(R.string.status_connected) + " · ${route.name}", isPaused = false)
                if (!isFx) {
                    Fx.onVpnStateChanged(applicationContext, connected = true, socksPort = socksPort)
                }
                if (isFx) {
                    val sessionFxSettings = activeSessionFirefoxSettings
                    attachFirefoxSessionListeners(sessionFxSettings)
                    firefoxNetObserver?.stop()
                    firefoxNetObserver = FirefoxPhysicalNetworkObserver(
                        context = applicationContext,
                        scope = serviceScope,
                        onLinkDown = { reason ->
                            LogRepository.w("NetEvent", "Firefox VPN LinkDown($reason) -> NET 0 sent")
                        },
                        onLinkRecovered = { downForMs, reason ->
                            LogRepository.i("NetEvent", "Firefox VPN LinkRecovered(downForMs=${downForMs}ms, reason=$reason) -> NET 1 sent")
                        },
                        onPhysicalNetworkChanged = {
                            handleFirefoxPhysicalNetworkChanged()
                        }
                    ).also { it.start() }
                } else {
                    fxcoreExpiryJob?.cancel()
                    fxcoreExpiryJob = null
                    firefoxNetObserver?.stop()
                    firefoxNetObserver = null
                }
                if (!resumed && probeMeta?.h3BlockedAppliedViaPsiphon == true) {
                    val opNoticeKey = ConnectivityHelper.currentNetworkOperatorKey(
                        applicationContext,
                        settings.manualOperatorOverride
                    )
                    if (shownH3BlockedNotices.add(opNoticeKey)) {
                        controller.emitUserNotice(getString(R.string.notice_h3_blocked_h2_psiphon))
                    }
                }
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
                            LogRepository.w("NovaVpnService", "TUN failover deferred (${failover.skipReason}); handling drop")
                            handleTunnelDrop(DropReason.TUN_START_FAILED, "singbox_fatal:$reason")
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
                val autoStopMin = settingsRepo.getSettings().pauseAutoStopMinutes
                pauseAutoStopJob?.cancel()
                if (autoStopMin > 0) {
                    pauseAutoStopJob = serviceScope.launch {
                        delay(autoStopMin * 60_000L)
                        if (coordinator.isPaused && !coordinator.isUserStopping) {
                            LogRepository.i("NovaVpnService", "Paused core auto-stopped after $autoStopMin min")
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
                signalPhysicalNetworkAvailable()
                pauseAutoStopJob?.cancel()
                pauseAutoStopJob = null
                pausedNetworkGuard.onResumedOrStopped()
                networkIdentityPolicy.reset()
                physicalLinkTracker.reset()
                zeroRxSafetyNet.resetSession()
                if (::tunPathProbe.isInitialized) {
                    tunPathProbe.resetSession()
                }
                knownVpnNetworkHandles.clear()
                tunFailoverTracker.resetSession()
                deadTunnelRecoveryTracker.reset()
                releaseLocks()
                connectStartedElapsedMs = 0L
                latestProbeReady = null
                latestCompiledGeo = GeoDatParser.CompiledProfileGeoRules()
                firefoxNetObserver?.stop()
                firefoxNetObserver = null
                firefoxStuckDetector.resetAll()
                if (activeSessionIsFirefox) {
                    runCatching {
                        Fx.session?.usage()?.let { FxUsage.syncCoreUsage(applicationContext, it) }
                    }
                    Fx.clearSessionAndRelease()
                }
                activeSessionIsFirefox = false
                activeSessionFirefoxSettings = null
                activeExternalHevConfigPath = null
                activeExternalHevMtu = app.novavpn.core.firefox.FirefoxVpnConfig.DEFAULT_MTU
                activeFirefoxDirectApps = emptyList()
                settingsRepo.updateSettings {
                    it.copy(wasVpnActiveBeforeKill = false, wasFirefoxActiveBeforeKill = false)
                }
                app.novavpn.core.ProcessExitTracker.setLastSessionConnected(applicationContext, false)
                controller.updateSessionProxyAuth(null)

                recordActiveSessionIfNeeded(reason)
                currentConnectedRoute = null
                currentConnectedTunEngine = TunEngineType.NONE
                hadBeenConnectedOnce = false
                sessionMasqueOverH2Override = null
                activeSessionAttemptSpec = null
                activeSessionProfile = null
                activeSessionDetectedEndpoint = null
                activeSessionMasqueOverH2 = null
                activeSessionNetworkOperatorKey = ""
                activeSessionTransport = NetworkTransportKind.OTHER
                smartAutoDropH2PortCounter = 0
                smartAutoSwitchedInCurrentDrop = false
                dropCachedGatewaySniNextAttempt = false
                nextAttemptSpecOverride = null
                isAutomaticRestartInFlight = false
                autoSelectSweepJob?.cancel()
                autoSelectSweepJob = null
                synchronized(autoSelectTriedIds) { autoSelectTriedIds.clear() }

                val finalState = if (errorMessage != null) VpnState.ERROR else VpnState.DISCONNECTED
                val totalStopMs = if (stopStartedElapsedMs > 0L) {
                    (SystemClock.elapsedRealtime() - stopStartedElapsedMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                stopStartedElapsedMs = 0L
                lastCoreAliveElapsedMs = 0L
                LogRepository.i("NovaVpnService", "Stop: state=${finalState.name} in ${totalStopMs}ms (reason=$reason)")
                Fx.onVpnStateChanged(applicationContext, connected = false, socksPort = 0)

                controller.updateRuntimeStatus {
                    it.copy(
                        state = finalState,
                        activeTunEngine = TunEngineType.NONE,
                        activeMasqueOverH2 = null,
                        autoSwitchedCarrier = false,
                        isFirefoxSession = false,
                        downSpeedBps = 0L,
                        upSpeedBps = 0L,
                        trafficStatsAvailable = false,
                        trafficStatsSource = "",
                        exitCountryVerified = false,
                        exitCountryNotice = null,
                        psiphonSlow = false,
                        tunnelValidationNote = null,
                        deadTunnelRepairing = false,
                        unstableRouteNotice = null,
                        unstableRouteNetworkOpKey = null,
                        canRetryPreferredRoute = false,
                        smartProbeStatus = null,
                        waitingForNetwork = false,
                        optimizingConnection = false,
                        applyingChanges = false,
                        lastDropReason = reason,
                        lastClassifiedExitReason = lastClassifiedExitReason?.summary ?: it.lastClassifiedExitReason,
                        errorMessage = errorMessage,
                        suggestedFix = suggestedFix,
                        sessionProxyUser = null,
                        sessionProxyPass = null,
                        tunnelSocksPort = 0,
                        tunnelSocksUsesAuth = false
                    )
                }
                if (stopService) {
                    controller.stopFixedRelay()
                    stopForegroundAndSelf("coordinator_stopped_${reason.name.lowercase()}")
                } else {
                    controller.clearFixedRelayUpstream()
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
        val resetTotals = forceResetTrafficTotalsNextConnect
        forceResetTrafficTotalsNextConnect = false
        if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
            tunManager.getSingBoxClashApiConfig()?.let { clashCfg ->
                singBoxTrafficReader.start(
                    scope = serviceScope,
                    port = clashCfg.port,
                    secret = clashCfg.secret,
                    resetTotals = resetTotals
                )
            }
        }
        val controller = ServiceLocator.vpnController
        val diagnostics = ServiceLocator.diagnosticsEngine
        val sessionStartRealtime = SystemClock.elapsedRealtime()

        telemetryJob = serviceScope.launch {
            var lastHevRx = -1L
            var lastHevTx = -1L
            var totalHevDown = 0L
            var totalHevUp = 0L
            var totalClashDown = 0L
            var lastProbeRx = 0L
            var lastRxAtMs = SystemClock.elapsedRealtime()
            var tick = 0

            val isSlowRoute = AutoHealPolicy.isSlowRoute(resolvedRoute)
            // Fetch exit IP asynchronously (with retries for slow Psiphon/Tor links)
            launch {
                val maxAttempts = if (isSlowRoute) 3 else 1
                for (attempt in 1..maxAttempts) {
                    val geo = diagnostics.fetchExitIpInfo(socksPort, auth)
                    if (geo != null) {
                        controller.updateRuntimeStatus {
                            val reqCc = it.connectionExit?.requestedCountry
                                ?: it.exitCountryRequested.orEmpty()
                            val actualCc = geo.countryCode?.trim()?.uppercase().orEmpty()
                            it.copy(
                                exitIp = geo.ip,
                                exitCountryCode = geo.countryCode,
                                exitCity = geo.city,
                                exitCountryVerified = !geo.countryCode.isNullOrBlank(),
                                connectionExit = if (actualCc.isNotEmpty() || reqCc.isNotEmpty()) {
                                    app.novavpn.domain.model.ConnectionExit(
                                        actualCountry = actualCc,
                                        requestedCountry = reqCc,
                                        verified = actualCc.isNotEmpty()
                                    )
                                } else it.connectionExit
                            )
                        }
                        break
                    }
                    if (attempt < maxAttempts) delay(3_000L)
                }
            }

            var latestDownBps = 0L
            var latestTotalDown = 0L
            var latestRxAtMs = lastRxAtMs
            var latestCoreRxAtMs = lastRxAtMs
            var consecutiveProbeFailures = 0
            var tunProbeCounter = 0
            var lastTunPathProbeDead = false
            var lastAdaptiveProbeElapsedMs = 0L
            var pingProbeJob: Job? = null
            val powerManager = getSystemService(PowerManager::class.java)

            while (isActive && !coordinator.isPaused && !coordinator.isUserStopping) {
                val tickPower = if (::powerStateMonitor.isInitialized) powerStateMonitor.state.value else PowerStateMonitor.snapshotNow(this@NovaVpnService)
                val tickDelayMs = when {
                    !tickPower.screenOn -> 4_000L
                    tickPower.isPowerSaveMode || tickPower.batteryLow -> 2_000L
                    else -> 1_000L
                }
                delay(tickDelayMs)
                NovaTrace.section("Nova:TelemetryTick") {
                    tick++
                    val now = SystemClock.elapsedRealtime()

                    if (tunEngine == TunEngineType.HEV_SOCKS5_TUNNEL && activeSessionIsFirefox && tunManager.isHevEnded()) {
                        LogRepository.e("FirefoxTun", "hev-socks5-tunnel ended unexpectedly; triggering recovery")
                        handleFirefoxStuckRecovery(trigger = "fx_hev_ended")
                        return@launch
                    }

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
                        downBps = 0L
                        upBps = 0L
                        totalDown = 0L
                        totalUp = 0L
                    }

                    val readerSnap = if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
                        singBoxTrafficReader.snapshotIfAvailable()
                    } else {
                        null
                    }
                    if (readerSnap != null && ::tunPathProbe.isInitialized) {
                        tunPathProbe.observeTrafficCounters(readerSnap.totalDown, readerSnap.totalUp)
                    }
                    val clashCfg = if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
                        tunManager.getSingBoxClashApiConfig()
                    } else {
                        null
                    }
                    // Feed ZeroRxSafetyNet and coreSample ONLY from core-side RX/TX
                    // (singbox_traffic / clash_connections), never raw hev_tun_jni bytes.
                    val coreSample = tunnelHealthSampler.sample(
                        clashPort = clashCfg?.port,
                        clashSecret = clashCfg?.secret,
                        preferredDownBps = readerSnap?.downBps,
                        preferDirectStatsAvailable = readerSnap != null
                    )
                    val coreProxyRx = coreSample.coreRxBytesPerSec
                    if (coreSample.source == "clash_connections" && coreProxyRx > 0L) {
                        totalClashDown += coreProxyRx
                    }

                    val isFxSessionNow = activeSessionIsFirefox || RouteChain.isFirefoxRoute(resolvedRoute)
                    val displayDownBps: Long
                    val displayUpBps: Long
                    val displayTotalDown: Long
                    val displayTotalUp: Long
                    val statsSource: String
                    val statsAvailable: Boolean
                    when {
                        hevStats != null -> {
                            displayDownBps = downBps
                            displayUpBps = upBps
                            displayTotalDown = totalDown
                            displayTotalUp = totalUp
                            statsSource = "hev_tun_jni"
                            statsAvailable = true
                        }
                        readerSnap != null -> {
                            displayDownBps = readerSnap.downBps
                            displayUpBps = readerSnap.upBps
                            displayTotalDown = readerSnap.totalDown
                            displayTotalUp = readerSnap.totalUp
                            statsSource = "singbox_traffic"
                            statsAvailable = true
                        }
                        !isFxSessionNow && coreSample.source == "clash_connections" -> {
                            displayDownBps = coreProxyRx
                            displayUpBps = 0L
                            displayTotalDown = totalClashDown
                            displayTotalUp = 0L
                            statsSource = "clash_connections"
                            statsAvailable = true
                        }
                        else -> {
                            displayDownBps = 0L
                            displayUpBps = 0L
                            displayTotalDown = 0L
                            displayTotalUp = 0L
                            statsSource = "unavailable"
                            statsAvailable = false
                        }
                    }

                    val effectiveCoreRx = if (isFxSessionNow && readerSnap == null) 0L else coreProxyRx
                    latestDownBps = maxOf(displayDownBps, effectiveCoreRx)
                    latestTotalDown = displayTotalDown
                    if (latestDownBps > 0L) {
                        lastRxAtMs = now
                        latestRxAtMs = now
                    }
                    if (coreSample.isCoreProxyRx && coreProxyRx > 0L) {
                        latestCoreRxAtMs = now
                    }

                    val uptime = sessionDurationTracker.currentUptimeSeconds()
                    val powerState = if (::powerStateMonitor.isInitialized) powerStateMonitor.state.value else PowerStateMonitor.snapshotNow(this@NovaVpnService)
                    val isScreenOn = powerState.screenOn
                    val hasActiveTraffic = displayDownBps > 0L || displayUpBps > 0L
                    updateLocksForTraffic(hasActiveTraffic = hasActiveTraffic, isScreenOn = isScreenOn)
                    val sessionAgeMs = now - sessionStartRealtime
                    val currentSettings = ServiceLocator.settingsRepository.getSettings()
                    val sensitivity = currentSettings.autoHealSensitivity
                    val probeTimeoutMs = AutoHealPolicy.monitorProbeTimeoutMs(resolvedRoute, sessionAgeMs)
                    val aliveWindowMs = AutoHealPolicy.monitorAliveWindowMs(resolvedRoute, sessionAgeMs)
                    val failureThreshold = AutoHealPolicy.monitorFailureThreshold(
                        route = resolvedRoute,
                        profileFailureLimit = profile.pingFailureLimit,
                        sessionAgeMs = sessionAgeMs,
                        sensitivity = sensitivity
                    )
                    val baseProbeIntervalMs = AutoHealPolicy.monitorProbeIntervalMs(isScreenOn, sensitivity)
                    val adaptiveProbeIntervalMs = PowerStateMonitor.effectiveIntervalMs(
                        baseMs = baseProbeIntervalMs,
                        powerState = powerState,
                        minScreenOffMs = 30_000L
                    )
                    val shouldRunProbeNow = (now - lastAdaptiveProbeElapsedMs) >= adaptiveProbeIntervalMs &&
                        !powerState.isDeviceIdleMode

                    if (isScreenOn || tick % 8 == 0) {
                        controller.pushSpeedSample(displayDownBps, displayUpBps)
                        controller.updateRuntimeStatus {
                            it.copy(
                                uptimeSeconds = uptime,
                                downSpeedBps = displayDownBps,
                                upSpeedBps = displayUpBps,
                                sessionDownBytes = displayTotalDown,
                                sessionUpBytes = displayTotalUp,
                                trafficStatsAvailable = statsAvailable,
                                trafficStatsSource = statsSource
                            )
                        }
                    }

                    val shouldUpdateNotif = (isScreenOn && tick % 3 == 0) || (!isScreenOn && tick % 8 == 0)
                    if (shouldUpdateNotif) {
                        val speedSummary = if (statsAvailable) {
                            "↓ ${formatCompactRate(displayDownBps)} · ↑ ${formatCompactRate(displayUpBps)}"
                        } else {
                            getString(R.string.status_connected)
                        }
                        updateNotification(speedSummary, isPaused = false)
                    }

                    val isFxSession = activeSessionIsFirefox || RouteChain.isFirefoxRoute(resolvedRoute)
                    val zeroRxTxBps = if (coreSample.isCoreProxyRx && readerSnap != null) readerSnap.upBps else 0L
                    val zeroRxEval = if (!isFxSession) {
                        zeroRxSafetyNet.evaluateDetailed(
                            nowElapsedMs = now,
                            isNormalConnected = coordinator.state == VpnState.CONNECTED &&
                                !coordinator.isPaused &&
                                !coordinator.isUserStopping &&
                                !isAutomaticRestartInFlight &&
                                !physicalLinkTracker.isCurrentlyDown,
                            physicalHealthy = hasHealthyValidatedPhysicalNetworkNow(),
                            rxBps = if (coreSample.isCoreProxyRx) coreProxyRx else -1L,
                            txBps = zeroRxTxBps,
                            sessionAgeMs = sessionAgeMs,
                            tunPathConfirmedDead = lastTunPathProbeDead
                        )
                    } else null
                    if (zeroRxEval != null && zeroRxEval.shouldTrigger) {
                        if (!deadTunnelRecoveryTracker.canRecover(now)) {
                            LogRepository.w(
                                "Watchdog",
                                "Zero-RX triggered (reason=${zeroRxEval.reason}, sessionAgeMs=${zeroRxEval.sessionAgeMs}, txBps=${zeroRxEval.txBps}, rxBps=${zeroRxEval.rxBps}, tunPathConfirmedDead=${zeroRxEval.tunPathConfirmedDead}) but recovery rate-limited"
                            )
                        } else {
                            deadTunnelRecoveryTracker.recordRecovery(now)
                            LogRepository.w(
                                "Watchdog",
                                "Zero-RX safety net triggered: reason=${zeroRxEval.reason}, sessionAgeMs=${zeroRxEval.sessionAgeMs}, txBps=${zeroRxEval.txBps}, rxBps=${zeroRxEval.rxBps}, tunPathConfirmedDead=${zeroRxEval.tunPathConfirmedDead}, src=${coreSample.source}; entering DEGRADED & Stage 0->1 recovery"
                            )
                            LogRepository.w("NetEvent", "Zero-RX safety net triggered (reason=${zeroRxEval.reason}, source=${coreSample.source})")
                            refreshUnderlyingNetworks()
                            controller.updateRuntimeStatus { it.copy(deadTunnelRepairing = true) }
                            coordinator.enterDegraded(tunEngine, getString(R.string.status_dead_tunnel_repairing), null)
                            val clash = if (tunEngine == TunEngineType.SING_BOX_LIBBOX) tunManager.getSingBoxClashApiConfig() else null
                            if (clash != null) {
                                tunnelHealthSampler.closeAllConnections(clash.port, clash.secret)
                            }
                            recordDeadTunnelComboAndPrepareNext("zero_rx_${zeroRxEval.reason}")
                            requestSerializedAutoRestart(
                                trigger = "zero_rx_${zeroRxEval.reason}",
                                useFreshScan = nextAttemptSpecOverride?.useFreshScan == true || currentSettings.freshAfterDrop,
                                keepTunOpen = currentSettings.keepTunOnReconnect,
                                forceFreshStart = false,
                                enableStage2Escalation = true
                            )
                            return@launch
                        }
                    }
                    if (isFxSession && (tick == 8 || tick % 60 == 0)) {
                        val alertPct = activeSessionFirefoxSettings?.alertPercent ?: FirefoxSettings.DEFAULT_ALERT_PERCENT
                        launch {
                            runCatching {
                                val sess = Fx.session
                                sess?.accounts()?.let { list ->
                                    FxUsage.record(applicationContext, list, alertPct, alertPct > 0)
                                }
                                sess?.usage()?.let { report ->
                                    FxUsage.syncCoreUsage(applicationContext, report)
                                }
                            }
                        }
                    }

                    val fxMonitorActive = FirefoxStuckDetector.shouldMonitor(
                        activeRoute = resolvedRoute,
                        hasFxcoreUpstream = activeSessionIsFirefox && Fx.sessionRunning
                    )
                    if (!fxMonitorActive) {
                        firefoxStuckDetector.resetAll()
                    }
                    if (fxMonitorActive &&
                        coordinator.state == VpnState.CONNECTED &&
                        tick % 5 == 0 &&
                        pingProbeJob?.isActive != true
                    ) {
                        pingProbeJob = launch {
                            val snap = Fx.session?.statusSnapshot()
                            val rxGrew = latestDownBps > 0L
                            val cm = getSystemService(ConnectivityManager::class.java)
                            val isValidated = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                            val coreErr = listOfNotNull(snap?.connectFailure, snap?.stateReason).firstOrNull { it.isNotBlank() }
                            var stuckAction = firefoxStuckDetector.evaluatePoll(
                                exitCountry = snap?.exitCountry.orEmpty(),
                                isNetworkValidated = isValidated,
                                rxGrew = rxGrew,
                                coreErrorReason = coreErr,
                                activeRoute = resolvedRoute,
                                hasFxcoreUpstream = activeSessionIsFirefox && Fx.sessionRunning
                            )
                            if (stuckAction is FirefoxStuckAction.OK && isValidated) {
                                val multiOk = FirefoxStuckDetector.probeMultiSource(diagnostics, socksPort)
                                stuckAction = firefoxStuckDetector.onMultiProbeResult(
                                    allProbesFailed = !multiOk,
                                    rxGrew = rxGrew,
                                    isNetworkValidated = isValidated,
                                    coreErrorReason = coreErr,
                                    activeRoute = resolvedRoute,
                                    hasFxcoreUpstream = activeSessionIsFirefox && Fx.sessionRunning
                                )
                                if (multiOk) {
                                    reconnectMachine.onPingSucceeded()
                                }
                            }
                            if (coordinator.isPaused || coordinator.isUserStopping || coordinator.state != VpnState.CONNECTED) {
                                return@launch
                            }
                            when (stuckAction) {
                                is FirefoxStuckAction.OK -> Unit
                                is FirefoxStuckAction.RESTART_CHAIN_ONCE -> {
                                    LogRepository.w("FirefoxNet", "Firefox tunnel stuck (#1); attempting soft /retry before fxcore restart")
                                    val softRetryOk = withContext(Dispatchers.IO) {
                                        runCatching { Fx.session?.retryProxy()?.ok == true }.getOrDefault(false)
                                    }
                                    if (softRetryOk) {
                                        LogRepository.i("FirefoxNet", "fxcore soft /retry succeeded; keeping session alive")
                                        return@launch
                                    }
                                    handleFirefoxStuckRecovery(trigger = "fx_stuck_once")
                                }
                                is FirefoxStuckAction.RESTART_CHAIN_FRESH -> {
                                    LogRepository.w("FirefoxNet", "Firefox tunnel stuck (#2); attempting /proxy/restart before fxcore/chain check")
                                    val softRestartOk = withContext(Dispatchers.IO) {
                                        runCatching { Fx.session?.restartProxy()?.ok == true }.getOrDefault(false)
                                    }
                                    if (softRestartOk) {
                                        LogRepository.i("FirefoxNet", "fxcore soft /proxy/restart succeeded; keeping session alive")
                                        return@launch
                                    }
                                    handleFirefoxStuckRecovery(trigger = "fx_stuck_fresh")
                                }
                                is FirefoxStuckAction.RESTART_CHAIN_ROTATE -> {
                                    LogRepository.w("FirefoxNet", "Firefox tunnel stuck (#3+); probing current upstream before full restart")
                                    handleFirefoxStuckRecovery(trigger = "fx_stuck_rotate")
                                }
                                is FirefoxStuckAction.BACKOFF_WAIT -> {
                                    LogRepository.i("FirefoxStuck", "Firefox stuck backoff wait in progress")
                                }
                                is FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE -> {
                                    LogRepository.w("FirefoxStuck", "Firefox tunnel failed >= 10m with healthy network; showing soft notice without stopping")
                                    controller.emitUserNotice(getString(R.string.fx_stuck_failed))
                                }
                                is FirefoxStuckAction.STOP_PERMANENT -> {
                                    val reason = (stuckAction as FirefoxStuckAction.STOP_PERMANENT).reason
                                    val permMsg = if (reason.lowercase().contains("x509") || reason.lowercase().contains("certificate")) {
                                        "گواهی ریشهٔ سرور روی این گوشی شناخته نمی‌شود؛ برنامه را به‌روزرسانی کنید یا تاریخ/ساعت گوشی را بررسی کنید"
                                    } else {
                                        reason
                                    }
                                    LogRepository.e("FirefoxStuck", "Firefox permanent error: $reason")
                                    telemetryJob?.cancel()
                                    coordinator.stop(
                                        reason = DropReason.CORE_EXITED,
                                        errorMessage = permMsg,
                                        suggestedFix = SuggestedFixAction.NONE,
                                        stopService = true
                                    )
                                }
                            }
                        }
                    } else if (!isFxSession &&
                        currentSettings.autoHealEnabled &&
                        (coordinator.state == VpnState.CONNECTED || coordinator.state == VpnState.DEGRADED) &&
                        shouldRunProbeNow &&
                        hasPhysicalNetworkNow() &&
                        !physicalLinkTracker.isCurrentlyDown &&
                        pingProbeJob?.isActive != true
                    ) {
                        lastAdaptiveProbeElapsedMs = now
                        pingProbeJob = launch {
                            val result = diagnostics.verifyMonitorConnectivity(socksPort, auth, probeTimeoutMs)
                            if (coordinator.isPaused ||
                                coordinator.isUserStopping ||
                                (coordinator.state != VpnState.CONNECTED && coordinator.state != VpnState.DEGRADED)
                            ) {
                                return@launch
                            }
                            val nowAfterProbe = SystemClock.elapsedRealtime()
                            val cm = getSystemService(ConnectivityManager::class.java)
                            val isPhysicalValidated = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                            if (!isPhysicalValidated) {
                                consecutiveProbeFailures = 0
                                return@launch
                            }

                            val currentRx = latestTotalDown
                            val rxGrew = coreSample.isCoreProxyRx && (
                                coreProxyRx > 0L ||
                                    (aliveWindowMs > 0L && (nowAfterProbe - latestCoreRxAtMs) < aliveWindowMs)
                                )
                            lastProbeRx = currentRx

                            val latency = result.getOrNull()
                            if (result.isSuccess) {
                                consecutiveProbeFailures = 0
                                reconnectMachine.onPingSucceeded()

                                // Skip heavy TunPathProbe when power-saving/screen-off/Doze unless RX has stopped growing.
                                val skipHeavyProbe = PowerStateMonitor.shouldSkipHeavyProbes(powerState)
                                tunProbeCounter++
                                val shouldCheckTunPath = ::tunPathProbe.isInitialized &&
                                    !isAutomaticRestartInFlight &&
                                    !powerState.isDeviceIdleMode &&
                                    (!rxGrew || (!skipHeavyProbe && tunProbeCounter % 3 == 0))
                                val tunVerdict = if (shouldCheckTunPath) {
                                    tunPathProbe.probe(
                                        settings = currentSettings,
                                        clashPort = clashCfg?.port,
                                        clashSecret = clashCfg?.secret,
                                        socksPort = socksPort,
                                        auth = auth,
                                        socksHealthyHint = true
                                    )
                                } else null

                                if (tunVerdict?.isDeadTunnel == true) {
                                    lastTunPathProbeDead = true
                                    LogRepository.w("TunPath", "Healthy SOCKS ping masked dead TUN path: ${tunVerdict.reason}")
                                    controller.updateRuntimeStatus { it.copy(pingMs = latency, deadTunnelRepairing = true) }
                                    triggerTunPathRecovery(trigger = "probe_dead_tun_path", runStage0BeforeProbe = false)
                                    return@launch
                                } else if (tunVerdict != null) {
                                    lastTunPathProbeDead = false
                                }

                                controller.updateRuntimeStatus {
                                    it.copy(pingMs = latency, tunnelValidationNote = null, deadTunnelRepairing = false)
                                }
                                deadTunnelRecoveryTracker.recordHealthy(nowAfterProbe)
                                if (coordinator.state == VpnState.DEGRADED) {
                                    serviceScope.launch {
                                        coordinator.promoteDegradedToConnected(tunEngine, latency)
                                    }
                                }
                            } else if (rxGrew) {
                                lastTunPathProbeDead = false
                                consecutiveProbeFailures = 0
                                reconnectMachine.onPingSucceeded()
                                controller.updateRuntimeStatus { it.copy(pingMs = null, deadTunnelRepairing = false) }
                                deadTunnelRecoveryTracker.recordHealthy(nowAfterProbe)
                                if (coordinator.state == VpnState.DEGRADED) {
                                    serviceScope.launch {
                                        coordinator.promoteDegradedToConnected(tunEngine, null)
                                    }
                                }
                            } else {
                                consecutiveProbeFailures++
                            }

                            val decision = autoHealPolicy.onProbeResult(
                                success = result.isSuccess,
                                latencyMs = latency,
                                enabled = true,
                                connectInProgress = false,
                                isPaused = coordinator.isPaused,
                                isScreenOn = isScreenOn,
                                failureLimit = failureThreshold,
                                rxGrew = rxGrew,
                                isPhysicalValidated = isPhysicalValidated,
                                sessionAgeMs = sessionAgeMs,
                                route = resolvedRoute
                            )
                            val deadStall = StallDetector.shouldTriggerStall(
                                nowMs = nowAfterProbe,
                                lastCoreProxyRxAtMs = latestCoreRxAtMs,
                                consecutiveProbeFailures = consecutiveProbeFailures,
                                isCoreProxyRxValid = coreSample.isCoreProxyRx
                            ) || decision.trigger == WatchdogTrigger.RECOVER_DEAD

                            if (!result.isSuccess && !rxGrew && !deadStall && coordinator.state == VpnState.CONNECTED) {
                                val failReason = result.exceptionOrNull()?.message
                                    ?.let { InputValidators.redactSensitiveForLog(it) }
                                    ?.take(120)
                                    ?: "Live connectivity probe timed out"
                                serviceScope.launch {
                                    coordinator.enterDegraded(tunEngine, failReason, null)
                                }
                            } else if (deadStall) {
                                if (!deadTunnelRecoveryTracker.canRecover(nowAfterProbe)) {
                                    LogRepository.w("Watchdog", "Watchdog: dead tunnel detected but recovery rate-limited / on cooldown")
                                    return@launch
                                }
                                if (coordinator.isUserStopping || coordinator.isPaused || isAutomaticRestartInFlight) {
                                    return@launch
                                }
                                deadTunnelRecoveryTracker.recordRecovery(nowAfterProbe)
                                LogRepository.w(
                                    "Watchdog",
                                    "Watchdog: dead tunnel (probeFail=$consecutiveProbeFailures, coreRx=${formatCompactRate(coreProxyRx)}, physical=validated) -> stage1 soft restart"
                                )
                                controller.updateRuntimeStatus { it.copy(deadTunnelRepairing = true) }
                                serviceScope.launch {
                                    coordinator.enterDegraded(tunEngine, getString(R.string.status_dead_tunnel_repairing), null)
                                }
                                if (clashCfg != null) {
                                    tunnelHealthSampler.closeAllConnections(clashCfg.port, clashCfg.secret)
                                }
                                recordDeadTunnelComboAndPrepareNext("watchdog_dead_stall")
                                telemetryJob?.cancel()
                                requestSerializedAutoRestart(
                                    trigger = "watchdog_dead_tunnel",
                                    useFreshScan = nextAttemptSpecOverride?.useFreshScan == true || currentSettings.freshAfterDrop,
                                    keepTunOpen = true,
                                    forceFreshStart = false,
                                    enableStage2Escalation = true
                                )
                                return@launch
                            }
                        }
                    }
                }
            }
        }
    }

    private fun triggerDropRecovery(reason: DropReason, summary: String) {
        if (dropRecoveryJob?.isActive == true) return
        dropRecoveryJob = serviceScope.launch {
            handleTunnelDrop(reason, summary)
        }
    }

    private suspend fun handleTunnelDrop(reason: DropReason, summary: String) = recoveryMutex.withLock {
        if (coordinator.isUserStopping || coordinator.isPaused) return@withLock
        telemetryJob?.cancel()
        telemetryJob = null
        singBoxTrafficReader.stop()
        isAutomaticRestartInFlight = true
        try {
            val controller = ServiceLocator.vpnController
            val settings = ServiceLocator.settingsRepository.getSettings()
            val profile = activeSessionProfile ?: ServiceLocator.settingsRepository.getActiveProfile()
            val activeRoute = currentConnectedRoute ?: profile.routeChain

            var forceFreshForDrop = settings.freshAfterDrop
            if (!activeSessionIsFirefox) {
                val linkHealthyForFailureAccounting = hasPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown
                val usesLadder = MasqueFallbackLadder.usesMasqueLadder(activeRoute, profile.aetherProtocol)
                if (!linkHealthyForFailureAccounting) {
                    LogRepository.i("NetEvent", "Skipping failure accounting during LinkDown ($summary)")
                } else if (usesLadder) {
                    val networkOpKey = ConnectivityHelper.currentNetworkOperatorKey(
                        applicationContext,
                        settings.manualOperatorOverride
                    )
                    val currentAttempt = activeSessionAttemptSpec
                    runCatching {
                        ServiceLocator.settingsRepository.updateSettings { s ->
                            s.copy(
                                learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordFailure(
                                    existing = s.learnedMasqueCombos,
                                    key = networkOpKey,
                                    failedSpec = currentAttempt
                                )
                            )
                        }
                    }
                }
                if (configuredRouteAtConnect == RouteChain.SMART_AUTO) {
                    if (settings.antiFilterAutoRun) {
                        val opKey = ConnectivityHelper.currentNetworkOperatorKey(
                            applicationContext,
                            settings.manualOperatorOverride
                        )
                        val scope = app.novavpn.core.antifilter.AntiFilterScopeKey.from(
                            operatorKey = opKey,
                            simSubId = app.novavpn.core.net.NetworkProfiler.readActiveDataSimSubId(applicationContext),
                            transport = app.novavpn.core.net.NetworkProfiler.readActiveTransportLabel(applicationContext)
                        )
                        serviceScope.launch {
                            if (ServiceLocator.antiFilterStore.canAutoTrigger(scope)) {
                                ServiceLocator.antiFilterStore.markAutoTriggered(scope)
                                runCatching {
                                    val scan = ServiceLocator.antiFilterScanner.scan(
                                        scope = scope,
                                        existingProfile = ServiceLocator.networkProfiler.cached(opKey)
                                    )
                                    ServiceLocator.antiFilterStore.setLatestScanResult(scan)
                                    val remedies = app.novavpn.core.antifilter.AntiFilterDiagnosis.diagnoseRemedies(
                                        scan = scan,
                                        ctx = app.novavpn.core.antifilter.RemedyContext(
                                            hasCountry = profile.psiphonRegion.isNotBlank() && profile.psiphonRegion != "AUTO",
                                            currentGateway = profile.customEndpoint,
                                            currentSni = profile.masqueSni,
                                            currentMtu = profile.mtu,
                                            lastHandshakeViaCountry = settings.learnedMasqueCombos[opKey]?.lastHandshakeVia.orEmpty(),
                                            h2Suspicious = LearnedComboPolicy.isH2Suspicious(opKey, System.currentTimeMillis())
                                        )
                                    )
                                    val summaryTag = remedies.firstOrNull()?.cause?.name ?: "clean"
                                    app.novavpn.core.net.diag.UnifiedDiagnosticsStore.recordRun(
                                        context = applicationContext,
                                        timestampMs = System.currentTimeMillis(),
                                        summaryText = summaryTag,
                                        source = "smart_auto"
                                    )
                                    LogRepository.i(
                                        "AntiFilter",
                                        "auto_trigger cause=${remedies.firstOrNull()?.cause ?: "none"} remedies=${remedies.size}"
                                    )
                                }
                            }
                        }
                    }
                    if (prepareSmartAutoDropSwitch("tunnel_drop_$summary")) {
                        forceFreshForDrop = true
                    }
                } else {
                    LogRepository.i("NovaVpnService", "Manual route ($configuredRouteAtConnect) dropped ($summary); keeping locked carrier/protocol")
                }
            } else {
                LogRepository.w("NovaVpnService", "Firefox tunnel dropped ($summary); reconnecting")
            }

            val updatedDecisions = autoHealPolicy.recordDecision(summary, "drop_reconnect", "reconnecting")
            controller.updateRuntimeStatus {
                it.copy(
                    state = VpnState.RECONNECTING,
                    lastDropReason = reason,
                    optimizingConnection = false,
                    autoHealDecisions = updatedDecisions
                )
            }

            if (!hasPhysicalNetworkNow()) {
                waitUntilPhysicalNetworkAvailable()
            }
            if (coordinator.isUserStopping || coordinator.isPaused) return@withLock

            forceResetTrafficTotalsNextConnect = true
            executeFreshScanReconnect(
                useFreshScan = forceFreshForDrop,
                keepTunOpen = settings.keepTunOnReconnect,
                forceFreshStart = false
            )
        } finally {
            isAutomaticRestartInFlight = false
        }
    }

    private fun signalPhysicalNetworkAvailable() {
        synchronized(offlineSignalLock) {
            offlineWaiter?.complete(Unit)
        }
    }

    private suspend fun waitUntilPhysicalNetworkAvailable() {
        if (hasPhysicalNetworkNow() || coordinator.isUserStopping || coordinator.isPaused) return
        ServiceLocator.vpnController.updateRuntimeStatus {
            it.copy(
                state = VpnState.RECONNECTING,
                waitingForNetwork = true,
                lastDropReason = DropReason.NETWORK_LOST
            )
        }
        updateNotification(getString(R.string.status_waiting_network), isPaused = false)
        while (!hasPhysicalNetworkNow() && !coordinator.isUserStopping && !coordinator.isPaused) {
            val deferred = CompletableDeferred<Unit>()
            synchronized(offlineSignalLock) {
                offlineWaiter = deferred
            }
            if (hasPhysicalNetworkNow()) break
            withTimeoutOrNull(2_000L) {
                deferred.await()
            }
        }
        synchronized(offlineSignalLock) {
            offlineWaiter = null
        }
        if (!coordinator.isUserStopping && !coordinator.isPaused) {
            ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
        }
    }

    private suspend fun waitUntilPhysicalLinkValidated(timeoutMs: Long = 10_000L): Boolean {
        if (hasHealthyValidatedPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown) {
            return true
        }
        if (coordinator.isUserStopping || coordinator.isPaused) return false
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline &&
            !coordinator.isUserStopping &&
            !coordinator.isPaused
        ) {
            if (hasHealthyValidatedPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown) {
                return true
            }
            val remaining = (deadline - SystemClock.elapsedRealtime()).coerceIn(1L, 500L)
            val deferred = CompletableDeferred<Unit>()
            synchronized(offlineSignalLock) {
                offlineWaiter = deferred
            }
            if (hasHealthyValidatedPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown) {
                synchronized(offlineSignalLock) { offlineWaiter = null }
                return true
            }
            withTimeoutOrNull(remaining) {
                deferred.await()
            }
        }
        synchronized(offlineSignalLock) {
            offlineWaiter = null
        }
        return hasHealthyValidatedPhysicalNetworkNow() && !physicalLinkTracker.isCurrentlyDown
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
        if (activeSessionIsFirefox) return
        if (physicalLinkTracker.isCurrentlyDown || !hasPhysicalNetworkNow()) {
            LogRepository.i("NetEvent", "Skipping route demotion while physical link is down")
            return
        }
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
        val useFirefoxArmanTun = activeSessionIsFirefox &&
            RouteChain.isFirefoxRoute(latestProbeReady?.route ?: profile.routeChain) &&
            !activeExternalHevConfigPath.isNullOrBlank()
        if (useFirefoxArmanTun) {
            val installedPkgs = runCatching {
                @Suppress("DEPRECATION")
                packageManager.getInstalledApplications(0).map { it.packageName }.toSet()
            }.getOrNull()
            val fxParams = app.novavpn.core.firefox.FirefoxVpnConfig.buildBuilderParams(
                selfPackage = packageName,
                tunMtu = activeExternalHevMtu,
                directApps = activeFirefoxDirectApps,
                splitTunnelMode = settings.splitTunnelMode,
                selectedPackages = settings.splitTunnelPackages,
                installedPackages = installedPkgs
            )
            return runCatching {
                val builder = Builder()
                    .setSession("Nova · ${profile.name}")
                    .setMtu(fxParams.mtu)
                    .addAddress(fxParams.ipv4Address, fxParams.ipv4Prefix)
                    .addRoute(fxParams.ipv4Route, fxParams.ipv4RoutePrefix)
                    .addDnsServer(fxParams.dnsServer)
                    .addAddress(fxParams.ipv6Address, fxParams.ipv6Prefix)
                    .addRoute(fxParams.ipv6Route, fxParams.ipv6RoutePrefix)
                if (fxParams.allowedApps.isNotEmpty()) {
                    for (pkg in fxParams.allowedApps) {
                        try {
                            builder.addAllowedApplication(pkg)
                        } catch (e: PackageManager.NameNotFoundException) {
                            LogRepository.w("FirefoxTun", "Allowed app uninstalled ($pkg): ${e.message}")
                        }
                    }
                } else {
                    for (pkg in fxParams.disallowedApps) {
                        try {
                            builder.addDisallowedApplication(pkg)
                        } catch (e: PackageManager.NameNotFoundException) {
                            LogRepository.w("FirefoxTun", "Excluded app uninstalled ($pkg): ${e.message}")
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    builder.setMetered(fxParams.metered)
                }
                LogRepository.i(
                    "FirefoxTun",
                    "Built Arman VPN interface mtu=${fxParams.mtu} dns=${fxParams.dnsServer} allowed=${fxParams.allowedApps.size} disallowed=${fxParams.disallowedApps.size}"
                )
                builder.establish()
                    ?: error("Android VpnService.Builder.establish() returned null. Check VPN permission or Always-on VPN.")
            }.onFailure { err ->
                LogRepository.e("FirefoxTun", "Failed to establish Firefox VPN interface: ${err.message}")
            }
        }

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

        val finalizedRoute = latestProbeReady?.route ?: profile.routeChain
        val finalizedProto = latestProbeReady?.sessionProfile?.aetherProtocol ?: profile.aetherProtocol
        val finalizedH2 = latestProbeReady?.activeMasqueOverH2
            ?: activeSessionMasqueOverH2
            ?: profile.masqueOverH2
        val opKeyForMtu = activeSessionNetworkOperatorKey.ifBlank {
            ConnectivityHelper.currentNetworkOperatorKey(applicationContext, settings.manualOperatorOverride)
        }
        val effectiveTunMtu = resolveFinalizedTunMtu(
            route = finalizedRoute,
            protocol = finalizedProto,
            masqueOverH2 = finalizedH2,
            customNetworkMtu = settings.customMtuPerNetwork[opKeyForMtu]
        )
        LogRepository.i(
            "NovaVpnService",
            "TUN MTU finalized from carrier: route=${finalizedRoute.name} proto=${finalizedProto.name} h2=$finalizedH2 mtu=$effectiveTunMtu"
        )

        return runCatching {
            val builder = Builder()
                .setSession("Nova · ${profile.name}")
                .setMtu(effectiveTunMtu)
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
                val handle = runCatching { network.networkHandle }.getOrNull()
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    if (handle != null) knownVpnNetworkHandles.add(handle)
                    return
                }
                if (coordinator.isUserStopping) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                LogRepository.i(
                    "NetEvent",
                    "onAvailable net=$handle validated=${caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true}"
                )
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network available",
                        isOnAvailable = true,
                        isPaused = true
                    )
                    return
                }
                refreshUnderlyingNetworks(network)
                schedulePostNetworkChangeTunProbes("onAvailable")
                val recoveryHandled = if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    feedPhysicalLinkTracker(cm, network, caps)
                } else {
                    false
                }
                if (!recoveryHandled) {
                    scheduleDebouncedNetworkAvailable(cm, network)
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    if (handle != null) knownVpnNetworkHandles.add(handle)
                    return
                }
                if (handle != null) knownVpnNetworkHandles.remove(handle)
                if (coordinator.isUserStopping) return
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return
                LogRepository.i(
                    "NetEvent",
                    "onCapabilitiesChanged net=$handle validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} suspended=${!ConnectivityHelper.isNotSuspended(caps)}"
                )
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network changed",
                        isOnAvailable = false,
                        isPaused = true
                    )
                    return
                }
                refreshUnderlyingNetworks(network)
                schedulePostNetworkChangeTunProbes("onCapabilitiesChanged")
                val recoveryHandled = feedPhysicalLinkTracker(cm, network, caps)
                if (!recoveryHandled) {
                    scheduleDebouncedNetworkAvailable(cm, network, caps)
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                if (handle != null && handle in knownVpnNetworkHandles) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                if (coordinator.isUserStopping) return
                LogRepository.i(
                    "NetEvent",
                    "onLinkPropertiesChanged net=$handle iface=${linkProperties.interfaceName ?: "?"} dns=${linkProperties.dnsServers.size}"
                )
                if (coordinator.isPaused) return
                refreshUnderlyingNetworks(network)
                schedulePostNetworkChangeTunProbes("onLinkPropertiesChanged")
            }

            override fun onLost(network: Network) {
                val handle = runCatching { network.networkHandle }.getOrNull()
                if (handle != null && knownVpnNetworkHandles.remove(handle)) return
                if (ConnectivityHelper.isVpnNetwork(cm, network)) return
                if (coordinator.isUserStopping) return
                LogRepository.w("NetEvent", "onLost net=$handle")
                if (coordinator.isPaused) {
                    pausedNetworkGuard.onNetworkEvent(
                        eventLabel = "network lost",
                        isOnAvailable = false,
                        isPaused = true
                    )
                    return
                }
                linkDownDebounceJob?.cancel()
                linkDownDebounceJob = null
                val lostEvent = physicalLinkTracker.onLost(handle)
                handlePhysicalLinkEvent(cm, network, null, lostEvent)
                schedulePostNetworkChangeTunProbes("onLost")

                // Only mark offline if no non-VPN underlying network remains
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    delay(600L)
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val stillPresent = hasPhysicalNetworkNow()
                    when (networkIdentityPolicy.onNetworkLost(stillPresent)) {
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

    private fun feedPhysicalLinkTracker(
        cm: ConnectivityManager,
        network: Network,
        caps: NetworkCapabilities
    ): Boolean {
        val handle = runCatching { network.networkHandle }.getOrNull()
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val notSuspended = ConnectivityHelper.isNotSuspended(caps)
        val ev = physicalLinkTracker.onCapabilities(
            handle = handle,
            validated = validated,
            notSuspended = notSuspended
        )
        if (!validated || !notSuspended) {
            if (!physicalLinkTracker.isCurrentlyDown && linkDownDebounceJob?.isActive != true) {
                linkDownDebounceJob = serviceScope.launch {
                    delay(1_600L)
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val latestCaps = cm.getNetworkCapabilities(network)
                        ?: ConnectivityHelper.underlyingNetworkCapabilities(cm)
                    if (latestCaps == null) {
                        val lostEv = physicalLinkTracker.onLost(handle)
                        handlePhysicalLinkEvent(cm, network, null, lostEv)
                    } else if (!latestCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        val latestEv = physicalLinkTracker.onCapabilities(
                            handle = handle,
                            validated = latestCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                            notSuspended = ConnectivityHelper.isNotSuspended(latestCaps)
                        )
                        handlePhysicalLinkEvent(cm, network, latestCaps, latestEv)
                    }
                }
            }
        } else {
            linkDownDebounceJob?.cancel()
            linkDownDebounceJob = null
        }
        return handlePhysicalLinkEvent(cm, network, caps, ev)
    }

    private fun handlePhysicalLinkEvent(
        cm: ConnectivityManager,
        network: Network,
        caps: NetworkCapabilities?,
        event: NetworkLinkTracker.Event
    ): Boolean {
        when (event) {
            is NetworkLinkTracker.Event.None -> return false
            is NetworkLinkTracker.Event.LinkDown -> {
                LogRepository.w("NetEvent", "LinkDown(${event.reason})")
                if (activeSessionIsFirefox && firefoxNetObserver == null) {
                    Fx.session?.sendControl("NET 0")
                }
                return false
            }
            is NetworkLinkTracker.Event.LinkRecovered -> {
                LogRepository.i("NetEvent", "LinkRecovered(downForMs=${event.downForMs}, reason=${event.reason})")
                val recoveredHandle = runCatching { network.networkHandle }.getOrNull()
                runCatching { ServiceLocator.networkProfiler.onLinkRecovered(recoveredHandle, event.reason) }
                if (activeSessionIsFirefox) {
                    if (firefoxNetObserver == null) {
                        Fx.session?.sendControl("NET 1")
                    }
                    return false
                }
                signalPhysicalNetworkAvailable()
                val validatedNow = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false
                val notSuspendedNow = ConnectivityHelper.isNotSuspended(caps)
                if (!validatedNow || !notSuspendedNow) {
                    return false
                }
                val st = coordinator.state
                if (st != VpnState.CONNECTED && st != VpnState.DEGRADED && st != VpnState.RECONNECTING && st != VpnState.RECOVERING) {
                    return false
                }
                refreshUnderlyingNetworks(network)
                val snapshotNow = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
                val action = networkIdentityPolicy.evaluateWithLinkTracker(snapshotNow, validatedNow, event)
                if (action !is NetworkIdentityAction.TriggerReconnect) {
                    return false
                }
                if (isAutomaticRestartInFlight && autoRestartJob?.isActive == true) {
                    LogRepository.i("NetEvent", "LinkRecovered ignored duplicate restart (already in flight)")
                    return true
                }
                reconnectJob?.cancel()
                reconnectJob = null
                dropRecoveryJob?.cancel()
                dropRecoveryJob = null
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    LogRepository.i("NetEvent", "LinkRecovered reconnect started (${action.reason})")
                    ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    requestSerializedAutoRestart(
                        trigger = "link_recovered",
                        useFreshScan = false,
                        keepTunOpen = settings.keepTunOnReconnect,
                        forceFreshStart = false
                    )
                }
                return true
            }
        }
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
        if (capsNow.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && ConnectivityHelper.isNotSuspended(capsNow)) {
            signalPhysicalNetworkAvailable()
        }
        if (activeSessionIsFirefox) {
            refreshUnderlyingNetworks(network)
            return
        }
        val validatedNow = capsNow.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            ConnectivityHelper.isNotSuspended(capsNow)
        val snapshotNow = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
        when (val immediate = networkIdentityPolicy.onNetworkEvaluated(snapshotNow, validatedNow)) {
            is NetworkIdentityAction.NoOp -> {
                refreshUnderlyingNetworks(network)
                val stNow = coordinator.state
                val deadTunnel = !coreManager.hasAliveProcess() ||
                    coreTunnelEndedJob?.isActive == true ||
                    stNow == VpnState.DEGRADED ||
                    stNow == VpnState.RECOVERING ||
                    trafficCheckInFlight
                if (deadTunnel && !coordinator.isUserStopping && !coordinator.isPaused) {
                    serviceScope.launch {
                        val settings = ServiceLocator.settingsRepository.getSettings()
                        val newKey = ConnectivityHelper.currentNetworkOperatorKey(
                            applicationContext,
                            settings.manualOperatorOverride
                        )
                        val oldKey = activeSessionNetworkOperatorKey
                        if (oldKey.isNotBlank() && newKey.isNotBlank() && newKey != oldKey) {
                            releaseDeadTunnelAndRestartOnNetworkKeyChange(
                                oldKey = oldKey,
                                newKey = newKey,
                                settings = settings,
                                stateBefore = stNow
                            )
                        }
                    }
                }
            }
            is NetworkIdentityAction.ScheduleIdentityConfirm -> {
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    delay(immediate.delayMs)
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val settledCaps = ConnectivityHelper.underlyingNetworkCapabilities(cm) ?: return@launch
                    val settledValidated = settledCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
                        ConnectivityHelper.isNotSuspended(settledCaps)
                    val settledSnap = PausedNetworkPolicy.capturePhysicalNetworkSnapshot(cm)
                    when (val confirmed = networkIdentityPolicy.onNetworkEvaluated(settledSnap, settledValidated)) {
                        is NetworkIdentityAction.TriggerReconnect -> {
                            LogRepository.i("NovaVpnService", "Confirmed network transition (${confirmed.reason}); quick-reconnecting")
                            refreshUnderlyingNetworks()
                            ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
                            val st = coordinator.state
                            val settings = ServiceLocator.settingsRepository.getSettings()
                            val newKey = ConnectivityHelper.currentNetworkOperatorKey(
                                applicationContext,
                                settings.manualOperatorOverride
                            )
                            val oldKey = activeSessionNetworkOperatorKey
                            val keyChanged = oldKey.isNotBlank() && newKey.isNotBlank() && newKey != oldKey
                            val deadTunnel = !coreManager.hasAliveProcess() ||
                                coreTunnelEndedJob?.isActive == true ||
                                st == VpnState.DEGRADED ||
                                st == VpnState.RECOVERING ||
                                trafficCheckInFlight
                            if (keyChanged && deadTunnel) {
                                releaseDeadTunnelAndRestartOnNetworkKeyChange(
                                    oldKey = oldKey,
                                    newKey = newKey,
                                    settings = settings,
                                    stateBefore = st
                                )
                                return@launch
                            }
                            val midConnect = st == VpnState.CONNECTING || st == VpnState.VALIDATING || trafficCheckInFlight
                            if (midConnect || st == VpnState.CONNECTED || st == VpnState.DEGRADED || st == VpnState.RECONNECTING || st == VpnState.RECOVERING) {
                                val switchStartMs = SystemClock.elapsedRealtime()
                                if (midConnect) {
                                    val opKeyNow = activeSessionNetworkOperatorKey.ifBlank { newKey }
                                    ServiceLocator.networkProfiler.clearCache(opKeyNow)
                                    activeConnectJob?.cancel()
                                    activeConnectJob = null
                                    autoRestartJob?.cancel()
                                    autoRestartJob = null
                                    isAutomaticRestartInFlight = false
                                    runCatchingCancellable { coreManager.stopAll(killOrphans = true) }
                                    val abortMs = (SystemClock.elapsedRealtime() - switchStartMs).coerceAtLeast(0L)
                                    LogRepository.i(
                                        "TunnelStart",
                                        "Network switch during $st (trafficCheck=$trafficCheckInFlight); aborted old core (reason=network_switch_during_connecting ms=$abortMs)"
                                    )
                                    LogRepository.i(
                                        "ConnectBreakdown",
                                        "reason=network_switch_during_connecting ms=$abortMs state=${st.name}"
                                    )
                                }
                                requestSerializedAutoRestart(
                                    trigger = if (midConnect) "network_switch_during_connecting" else "identity_confirmed",
                                    useFreshScan = false,
                                    keepTunOpen = settings.keepTunOnReconnect,
                                    forceFreshStart = false
                                )
                            }
                        }
                        else -> Unit
                    }
                }
            }
            is NetworkIdentityAction.TriggerReconnect -> {
                networkDebounceJob?.cancel()
                networkDebounceJob = serviceScope.launch {
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    LogRepository.i("NovaVpnService", "Network switched/returned (${immediate.reason}); quick-reconnecting immediately")
                    refreshUnderlyingNetworks(network)
                    ServiceLocator.vpnController.updateRuntimeStatus { it.copy(waitingForNetwork = false) }
                    val st = coordinator.state
                    val settings = ServiceLocator.settingsRepository.getSettings()
                    val newKey = ConnectivityHelper.currentNetworkOperatorKey(
                        applicationContext,
                        settings.manualOperatorOverride
                    )
                    val oldKey = activeSessionNetworkOperatorKey
                    val keyChanged = oldKey.isNotBlank() && newKey.isNotBlank() && newKey != oldKey
                    val deadTunnel = !coreManager.hasAliveProcess() ||
                        coreTunnelEndedJob?.isActive == true ||
                        st == VpnState.DEGRADED ||
                        st == VpnState.RECOVERING ||
                        trafficCheckInFlight
                    if (keyChanged && deadTunnel) {
                        releaseDeadTunnelAndRestartOnNetworkKeyChange(
                            oldKey = oldKey,
                            newKey = newKey,
                            settings = settings,
                            stateBefore = st
                        )
                        return@launch
                    }
                    val midConnect = st == VpnState.CONNECTING || st == VpnState.VALIDATING || trafficCheckInFlight
                    if (midConnect || st == VpnState.CONNECTED || st == VpnState.DEGRADED || st == VpnState.RECONNECTING || st == VpnState.RECOVERING) {
                        val switchStartMs = SystemClock.elapsedRealtime()
                        if (midConnect) {
                            val opKeyNow = activeSessionNetworkOperatorKey.ifBlank { newKey }
                            ServiceLocator.networkProfiler.clearCache(opKeyNow)
                            activeConnectJob?.cancel()
                            activeConnectJob = null
                            autoRestartJob?.cancel()
                            autoRestartJob = null
                            isAutomaticRestartInFlight = false
                            runCatchingCancellable { coreManager.stopAll(killOrphans = true) }
                            val abortMs = (SystemClock.elapsedRealtime() - switchStartMs).coerceAtLeast(0L)
                            LogRepository.i(
                                "TunnelStart",
                                "Network switch during $st (trafficCheck=$trafficCheckInFlight); aborted old core (reason=network_switch_during_connecting ms=$abortMs)"
                            )
                            LogRepository.i(
                                "ConnectBreakdown",
                                "reason=network_switch_during_connecting ms=$abortMs state=${st.name}"
                            )
                        }
                        requestSerializedAutoRestart(
                            trigger = if (midConnect) "network_switch_during_connecting" else "identity_trigger_reconnect",
                            useFreshScan = false,
                            keepTunOpen = settings.keepTunOnReconnect,
                            forceFreshStart = false
                        )
                    }
                }
            }
            is NetworkIdentityAction.EnterWaitingForNetwork -> Unit
        }
    }

    private suspend fun releaseDeadTunnelAndRestartOnNetworkKeyChange(
        oldKey: String,
        newKey: String,
        settings: AppSettings,
        stateBefore: VpnState
    ) {
        val hadPendingEndedJob = coreTunnelEndedJob?.isActive == true
        coreTunnelEndedJob?.cancel()
        coreTunnelEndedJob = null
        activeConnectJob?.cancel()
        activeConnectJob = null
        autoRestartJob?.cancel()
        autoRestartJob = null
        isAutomaticRestartInFlight = false
        ServiceLocator.networkProfiler.clearCache(oldKey)
        val stopStartMs = SystemClock.elapsedRealtime()
        runCatchingCancellable { coreManager.stopAll(killOrphans = true) }
        val releaseMs = (SystemClock.elapsedRealtime() - stopStartMs).coerceAtLeast(0L)
        LogRepository.w(
            "Watchdog",
            "Network key changed ($oldKey -> $newKey) with dead tunnel (state=${stateBefore.name} coreAlive=${coreManager.hasAliveProcess()} endedWait=$hadPendingEndedJob trafficCheck=$trafficCheckInFlight); released in ${releaseMs}ms without 25s wait"
        )
        requestSerializedAutoRestart(
            trigger = "network_key_changed_dead_tunnel",
            useFreshScan = false,
            keepTunOpen = settings.keepTunOnReconnect,
            forceFreshStart = false
        )
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
    }

    private fun buildNotification(text: String, isPaused: Boolean): Notification {
        val pauseOrResumeIntent = if (isPaused) resumePendingIntent else pausePendingIntent

        val builder = NotificationCompat.Builder(this, NovaVpnApplication.CHANNEL_VPN_STATUS)
            .setSmallIcon(R.drawable.ic_vpn_key)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(if (isPaused) resumePendingIntent else openPendingIntent)

        if (!isPaused) {
            builder.addAction(
                0,
                getString(R.string.notif_action_reconnect),
                reconnectPendingIntent
            )
        }
        return builder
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

    private fun removeForegroundNotificationAndCancel(reason: String) {
        isForegroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        LogRepository.i("NovaVpnService", "Foreground notification removed reason=$reason")
    }

    private fun stopForegroundAndSelf(reason: String) {
        removeForegroundNotificationAndCancel(reason)
        stopSelf()
    }

    private fun formatCompactRate(bps: Long): String {
        return when {
            bps < 1024L -> "$bps B/s"
            bps < 1024L * 1024L -> "${bps / 1024L} KB/s"
            else -> String.format("%.1f MB/s", bps / (1024.0 * 1024.0))
        }
    }

    private fun formatUnstableRouteNotice(exitCountry: String): String {
        val norm = InputValidators.normalizeExitCountry(exitCountry)
        return if (norm.isNotEmpty()) {
            getString(R.string.notice_unstable_line_fallback, norm)
        } else {
            getString(R.string.notice_unstable_line_fallback_generic)
        }
    }

    private fun schedulePostNetworkChangeTunProbes(reason: String) {
        if (coordinator.isUserStopping || coordinator.isPaused || activeSessionIsFirefox) return
        val st = coordinator.state
        if (st != VpnState.CONNECTED && st != VpnState.DEGRADED) return
        if (!::tunPathProbe.isInitialized) return
        val epoch = coordinator.currentStopEpoch()
        postNetChangeProbeJob?.cancel()
        postNetChangeProbeJob = serviceScope.launch {
            suspend fun runSingleCheck(stageLabel: String): Boolean {
                if (coordinator.isUserStopping ||
                    coordinator.isPaused ||
                    activeSessionIsFirefox ||
                    coordinator.currentStopEpoch() != epoch ||
                    isAutomaticRestartInFlight
                ) {
                    return true
                }
                val curState = coordinator.state
                if (curState != VpnState.CONNECTED && curState != VpnState.DEGRADED) return true
                val runtime = ServiceLocator.vpnController.status.value
                val socksPort = runtime.socksPort
                if (socksPort <= 0) return true
                val settings = ServiceLocator.settingsRepository.getSettings()
                val clashCfg = if (currentConnectedTunEngine == TunEngineType.SING_BOX_LIBBOX) {
                    tunManager.getSingBoxClashApiConfig()
                } else null
                val verdict = tunPathProbe.probe(
                    settings = settings,
                    clashPort = clashCfg?.port,
                    clashSecret = clashCfg?.secret,
                    socksPort = socksPort,
                    auth = ServiceLocator.vpnController.currentProxyAuth(),
                    socksHealthyHint = null
                )
                if (verdict.isDeadTunnel) {
                    LogRepository.w("TunPath", "Post-network probe ($reason@$stageLabel) detected dead tunnel: ${verdict.reason}")
                    triggerTunPathRecovery(trigger = "net_${reason}_$stageLabel", runStage0BeforeProbe = false)
                    return true
                }
                return false
            }

            delay(3_000L)
            if (runSingleCheck("3s")) return@launch
            delay(6_000L) // total 9s after network change
            runSingleCheck("9s")
        }
    }

    private fun triggerTunPathRecovery(trigger: String, runStage0BeforeProbe: Boolean) {
        if (coordinator.isUserStopping || coordinator.isPaused || activeSessionIsFirefox) return
        if (!::tunPathProbe.isInitialized) return
        if (isAutomaticRestartInFlight || tunPathRecoveryJob?.isActive == true) {
            LogRepository.i("TunPath", "Recovery [$trigger] deduplicated (already in flight)")
            return
        }
        val epoch = coordinator.currentStopEpoch()
        tunPathRecoveryJob = serviceScope.launch {
            val controller = ServiceLocator.vpnController
            val runtime = controller.status.value
            val tunEngine = runtime.activeTunEngine.takeIf { it != TunEngineType.NONE } ?: currentConnectedTunEngine
            val clashCfg = if (tunEngine == TunEngineType.SING_BOX_LIBBOX) {
                tunManager.getSingBoxClashApiConfig()
            } else null

            if (runStage0BeforeProbe) {
                val closed = if (clashCfg != null) {
                    tunnelHealthSampler.closeAllConnections(clashCfg.port, clashCfg.secret)
                } else false
                LogRepository.i("TunPath", "Stage 0 [$trigger] DELETE /connections closed=$closed; verifying in 3.5s")
                delay(3_500L)
                if (coordinator.isUserStopping || coordinator.isPaused || coordinator.currentStopEpoch() != epoch) {
                    return@launch
                }
                val settings = ServiceLocator.settingsRepository.getSettings()
                val verdict = tunPathProbe.probe(
                    settings = settings,
                    clashPort = clashCfg?.port,
                    clashSecret = clashCfg?.secret,
                    socksPort = runtime.socksPort,
                    auth = controller.currentProxyAuth(),
                    socksHealthyHint = null
                )
                if (!verdict.isDeadTunnel) {
                    LogRepository.i("TunPath", "Stage 0 [$trigger] verified healthy: ${verdict.reason}")
                    deadTunnelRecoveryTracker.recordHealthy(SystemClock.elapsedRealtime())
                    controller.updateRuntimeStatus { it.copy(deadTunnelRepairing = false) }
                    if (coordinator.state == VpnState.DEGRADED) {
                        coordinator.promoteDegradedToConnected(tunEngine, null)
                    }
                    return@launch
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (!deadTunnelRecoveryTracker.canRecover(now)) {
                LogRepository.w("Watchdog", "TunPath [$trigger] dead tunnel detected but recovery is rate-limited / on cooldown")
                return@launch
            }

            controller.updateRuntimeStatus { it.copy(deadTunnelRepairing = true) }
            coordinator.enterDegraded(tunEngine, getString(R.string.status_dead_tunnel_repairing), null)

            // Stage 0: flush all Clash connections & wait 4s before escalating to Stage 1
            val closed = if (clashCfg != null) {
                tunnelHealthSampler.closeAllConnections(clashCfg.port, clashCfg.secret)
            } else false
            LogRepository.w("TunPath", "Stage 0 [$trigger] DELETE /connections closed=$closed; waiting 4s before re-probe")
            delay(4_000L)
            if (coordinator.isUserStopping || coordinator.isPaused || coordinator.currentStopEpoch() != epoch) {
                return@launch
            }

            val settingsAfter = ServiceLocator.settingsRepository.getSettings()
            val recheck = tunPathProbe.probe(
                settings = settingsAfter,
                clashPort = clashCfg?.port,
                clashSecret = clashCfg?.secret,
                socksPort = runtime.socksPort,
                auth = controller.currentProxyAuth(),
                socksHealthyHint = null
            )
            if (!recheck.isDeadTunnel) {
                LogRepository.i("TunPath", "Stage 0 [$trigger] cleared dead tunnel without restart: ${recheck.reason}")
                deadTunnelRecoveryTracker.recordHealthy(SystemClock.elapsedRealtime())
                controller.updateRuntimeStatus { it.copy(deadTunnelRepairing = false) }
                if (coordinator.state == VpnState.DEGRADED) {
                    coordinator.promoteDegradedToConnected(tunEngine, null)
                }
                return@launch
            }

            val nowEscalate = SystemClock.elapsedRealtime()
            if (!deadTunnelRecoveryTracker.canRecover(nowEscalate)) {
                LogRepository.w("Watchdog", "TunPath [$trigger] Stage 1 skipped by anti-loop cooldown")
                return@launch
            }
            deadTunnelRecoveryTracker.recordRecovery(nowEscalate)
            recordDeadTunnelComboAndPrepareNext("tun_path_$trigger")
            LogRepository.w("TunPath", "Stage 0 [$trigger] still dead -> escalating to Stage 1 soft restart (keepTunOpen=true)")
            requestSerializedAutoRestart(
                trigger = "tun_path_$trigger",
                useFreshScan = nextAttemptSpecOverride?.useFreshScan == true,
                keepTunOpen = true,
                forceFreshStart = false,
                enableStage2Escalation = true
            )
        }
    }

    private suspend fun prepareSmartAutoDropSwitch(reason: String, isStage2: Boolean = false): Boolean {
        if (activeSessionIsFirefox) return false
        if (configuredRouteAtConnect != RouteChain.SMART_AUTO) {
            return false
        }
        val settings = ServiceLocator.settingsRepository.getSettings()
        val profile = activeSessionProfile ?: ServiceLocator.settingsRepository.getActiveProfile()
        val activeRoute = currentConnectedRoute ?: profile.routeChain
        val currentSpec = activeSessionAttemptSpec
        val currentH2 = activeSessionMasqueOverH2 ?: currentSpec?.masqueOverH2 ?: profile.masqueOverH2
        val opKey = ConnectivityHelper.currentNetworkOperatorKey(
            applicationContext,
            settings.manualOperatorOverride
        )
        val cachedProfile = ServiceLocator.networkProfiler.cached(opKey)
            ?: ServiceLocator.networkProfiler.latestProfile.value
        val quicViable = cachedProfile?.quicReachable ?: true

        val decision = DropCarrierPolicy.decideOnEstablishedDrop(
            configuredRoute = configuredRouteAtConnect,
            activeRoute = activeRoute,
            protocol = profile.aetherProtocol,
            currentMasqueOverH2 = currentH2,
            quicViable = quicViable,
            currentEndpoint = activeSessionDetectedEndpoint,
            h2PortRotationIndex = smartAutoDropH2PortCounter
        )
        if (!decision.shouldSwitch) {
            return decision.useFreshScan
        }
        if (decision.alternateGatewayPort != null) {
            smartAutoDropH2PortCounter++
        }
        smartAutoSwitchedInCurrentDrop = true

        val carrierLabel = if (decision.targetMasqueOverH2) "H2" else "H3"
        val portNote = decision.alternateGatewayPort?.let { " [alt port=$it]" }.orEmpty()
        LogRepository.i(
            "NovaVpnService",
            "Link dropped. Trying $carrierLabel on the next attempt (auto)$portNote ($reason)"
        )

        val currentTransport = ConnectivityHelper.resolveTransportState(
            getSystemService(ConnectivityManager::class.java)
        ).let { state ->
            when {
                state.hasValidatedWifi -> NetworkTransportKind.WIFI
                state.hasValidatedCellular -> NetworkTransportKind.CELLULAR
                else -> NetworkTransportKind.OTHER
            }
        }
        if ((activeSessionNetworkOperatorKey.isNotEmpty() && opKey != activeSessionNetworkOperatorKey) ||
            (activeSessionTransport != NetworkTransportKind.OTHER && currentTransport != NetworkTransportKind.OTHER && currentTransport != activeSessionTransport)
        ) {
            dropCachedGatewaySniNextAttempt = true
        }

        val hasTwoLetterExit = MasqueFallbackLadder.isTwoLetterCountryCode(profile.effectiveExitCountry)
        val sniForNext = if (dropCachedGatewaySniNextAttempt) "" else (currentSpec?.sni ?: profile.masqueSni.trim())
        nextAttemptSpecOverride = MasqueAttemptSpec(
            sni = sniForNext,
            masqueOverH2 = decision.targetMasqueOverH2,
            ipVersion = currentSpec?.ipVersion ?: MasqueFallbackLadder.baseIpVersion(profile),
            useFreshScan = true,
            suppressExitCountryH3 = currentSpec?.suppressExitCountryH3 ?: false,
            usesPsiphon = decision.targetMasqueOverH2 && (hasTwoLetterExit || activeRoute == RouteChain.AETHER_PSIPHON),
            protocolOverride = currentSpec?.protocolOverride,
            opener = if (decision.targetMasqueOverH2) "" else (currentSpec?.opener ?: ""),
            endpointOverride = decision.alternateEndpointOverride
        )
        ServiceLocator.vpnController.updateRuntimeStatus { st ->
            st.copy(
                autoSwitchedCarrier = decision.autoSwitched,
                activeMasqueOverH2 = decision.targetMasqueOverH2
            )
        }
        return true
    }

    private fun startAutoSelectSweepLoopIfNeeded() {
        autoSelectSweepJob?.cancel()
        autoSelectSweepJob = serviceScope.launch(Dispatchers.IO) {
            while (true) {
                val settings = runCatching { ServiceLocator.settingsRepository.getSettings() }.getOrNull() ?: break
                val prefs = settings.autoSelect
                if (!prefs.enabled || activeSessionIsFirefox || coordinator.isUserStopping) break
                val intervalMs = prefs.sweepIntervalMinutes.coerceIn(5, 60) * 60_000L
                delay(intervalMs)
                if (coordinator.state == VpnState.CONNECTED && !coordinator.isPaused && !isAutomaticRestartInFlight) {
                    runCatching { tryAutoSelectFailover("sweep") }
                }
            }
        }
    }

    private suspend fun tryAutoSelectFailover(reason: String, triggerRestart: Boolean = true): Boolean {
        if (activeSessionIsFirefox) return false
        return autoSelectSweepMutex.lock().let {
            try {
                val settings = ServiceLocator.settingsRepository.getSettings()
                val prefs = settings.autoSelect
                if (!prefs.enabled) return false

                val curStatus = ServiceLocator.vpnController.status.value
                val hasActiveDownload = (curStatus.downSpeedBps + curStatus.upSpeedBps) >= 100_000L
                if (hasActiveDownload) {
                    LogRepository.d("AutoSelect", "skip reason=$reason detail=dl_active")
                    return false
                }

                val allProfiles = ServiceLocator.settingsRepository.getProfiles()
                val groupProfiles = if (prefs.groupMode.equals("SELECTED", ignoreCase = true) && prefs.selectedProfileIds.isNotEmpty()) {
                    allProfiles.filter { it.id in prefs.selectedProfileIds }
                } else {
                    allProfiles
                }
                val config = AutoSelectConfig(
                    fullSweepIntervalMs = prefs.sweepIntervalMinutes.coerceIn(5, 60) * 60_000L,
                    switchMarginRatio = (prefs.switchMarginPercent.coerceIn(10, 50)) / 100.0,
                    excludedCountries = prefs.excludedCountries.map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
                )
                val eligible = AutoSelectPolicy.eligibleCandidates(groupProfiles, config)
                if (eligible.isEmpty()) {
                    LogRepository.d("AutoSelect", "skip reason=$reason detail=no_candidate")
                    return false
                }

                val currentProfile = activeSessionProfile ?: ServiceLocator.settingsRepository.getActiveProfile()
                val latencies = eligible.mapNotNull { p ->
                    p.lastPingMs?.takeIf { it > 0L }?.let { p.id to it }
                }.toMap()
                val triedSnapshot = synchronized(autoSelectTriedIds) { autoSelectTriedIds.toSet() }
                val candidate = AutoSelectPolicy.pickFailoverCandidate(
                    profiles = eligible,
                    probeLatenciesMs = latencies,
                    failedProfileId = currentProfile.id,
                    alreadyTriedIds = triedSnapshot,
                    config = config
                )
                if (candidate == null) {
                    LogRepository.d("AutoSelect", "skip reason=$reason detail=no_candidate")
                    return false
                }

                val curMs = currentProfile.lastPingMs?.takeIf { it > 0L } ?: curStatus.pingMs?.toLong()?.takeIf { it > 0L }
                val nextMs = latencies[candidate.id]
                if (reason == "sweep") {
                    val allowed = AutoSelectPolicy.shouldSwitchForSpeed(
                        currentLatencyMs = curMs,
                        candidateLatencyMs = nextMs,
                        hasActiveDownload = hasActiveDownload,
                        config = config
                    )
                    if (!allowed) {
                        LogRepository.d("AutoSelect", "skip reason=$reason detail=hysteresis cur=$curMs next=$nextMs")
                        return false
                    }
                }

                val deltaPct = if (curMs != null && curMs > 0L && nextMs != null && nextMs > 0L) {
                    (((curMs - nextMs).toDouble() / curMs.toDouble()) * 100.0).toInt()
                } else {
                    0
                }

                synchronized(autoSelectTriedIds) {
                    autoSelectTriedIds.add(currentProfile.id)
                }
                ServiceLocator.settingsRepository.updateSettings { it.copy(activeProfileId = candidate.id) }
                LogRepository.i(
                    "AutoSelect",
                    "AutoSelect switch from=${currentProfile.name} to=${candidate.name} reason=$reason deltaPct=$deltaPct"
                )
                if (triggerRestart && !coordinator.isUserStopping && !coordinator.isPaused) {
                    requestSerializedAutoRestart(
                        trigger = "autoselect_$reason",
                        useFreshScan = false,
                        keepTunOpen = settings.keepTunOnReconnect,
                        forceFreshStart = true,
                        enableStage2Escalation = true
                    )
                }
                true
            } finally {
                autoSelectSweepMutex.unlock()
            }
        }
    }

    private suspend fun recordDeadTunnelComboAndPrepareNext(reason: String) {
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastUnstableComboEventElapsedMs < 5_000L) return
        lastUnstableComboEventElapsedMs = nowElapsed

        val settings = ServiceLocator.settingsRepository.getSettings()
        val profile = activeSessionProfile ?: ServiceLocator.settingsRepository.getActiveProfile()
        val spec = activeSessionAttemptSpec
        val opKey = ConnectivityHelper.currentNetworkOperatorKey(applicationContext, settings.manualOperatorOverride)
        val carrier = spec?.carrierTag(profile.aetherProtocol, currentConnectedRoute ?: profile.routeChain)
            ?: if (profile.masqueOverH2) "h2" else "h3"
        val sni = spec?.sni ?: profile.masqueSni.trim()
        val exitCountry = if (spec?.suppressExitCountryH3 == true) {
            ""
        } else {
            InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        }
        val ipVer = spec?.ipVersion ?: MasqueFallbackLadder.baseIpVersion(profile)
        val isH2 = spec?.masqueOverH2 ?: profile.masqueOverH2
        val nowWall = System.currentTimeMillis()

        var becameUnstable = false
        runCatching {
            ServiceLocator.settingsRepository.updateSettings { s ->
                val (updatedMap, markedUnstable) = app.novavpn.core.net.diag.NetworkKnowledgeStore.recordDeadTunnelEvent(
                    existing = s.learnedMasqueCombos,
                    key = opKey,
                    carrier = carrier,
                    sni = sni,
                    exitCountry = exitCountry,
                    ipVersion = ipVer,
                    masqueOverH2 = isH2,
                    nowMs = nowWall
                )
                becameUnstable = markedUnstable
                s.copy(learnedMasqueCombos = updatedMap)
            }
        }
        val switchedAuto = prepareSmartAutoDropSwitch(reason)
        if (becameUnstable) {
            LogRepository.w(
                "Watchdog",
                "Unstable combo demoted for 30m: op=$opKey carrier=$carrier sni=${sni.ifEmpty { "default" }} exit=${exitCountry.ifEmpty { "none" }} ($reason)"
            )
            if (!switchedAuto && configuredRouteAtConnect == RouteChain.SMART_AUTO && !isH2 && exitCountry.isNotEmpty()) {
                nextAttemptSpecOverride = MasqueAttemptSpec(
                    sni = sni,
                    masqueOverH2 = false,
                    ipVersion = ipVer,
                    useFreshScan = true,
                    suppressExitCountryH3 = true
                )
            }
        }
    }

    private fun secondsSinceLastFirefoxChainRestart(): Long {
        val last = lastFirefoxChainRestartElapsedMs
        if (last <= 0L) return Long.MAX_VALUE / 1000L
        return ((SystemClock.elapsedRealtime() - last).coerceAtLeast(0L)) / 1000L
    }

    private fun attachFirefoxSessionListeners(fxSettings: FirefoxSettings?) {
        val sess = Fx.session ?: return
        sess.onProxyOffAgain = {
            if (activeSessionIsFirefox && !coordinator.isUserStopping && !coordinator.isPaused) {
                LogRepository.w("FirefoxNet", "fxcore logged 'connection attempts ended; the proxy is off again' -> restarting only fxcore")
                serviceScope.launch {
                    restartFxcoreOnly(trigger = "proxy_off_again_log", fxSettingsOverride = fxSettings)
                }
            }
        }
        sess.on502Burst = {
            if (activeSessionIsFirefox && !coordinator.isUserStopping && !coordinator.isPaused) {
                if (sess.hasConnectionTestPassed) {
                    LogRepository.d("FirefoxNet", "Ignoring 502_burst because connection test is passing")
                } else {
                    val now = SystemClock.elapsedRealtime()
                    val allowed = synchronized(fx502RestartTimestampsMs) {
                        while (fx502RestartTimestampsMs.isNotEmpty() && now - fx502RestartTimestampsMs.first() > 10 * 60_000L) {
                            fx502RestartTimestampsMs.removeFirst()
                        }
                        val last = fx502RestartTimestampsMs.lastOrNull() ?: 0L
                        if (fx502RestartTimestampsMs.size >= 2 || (last > 0L && now - last < 2 * 60_000L)) {
                            false
                        } else {
                            fx502RestartTimestampsMs.addLast(now)
                            true
                        }
                    }
                    if (!allowed) {
                        LogRepository.w("FirefoxNet", "502_burst restart suppressed (cooldown 2m or max 2 per 10m)")
                    } else {
                        LogRepository.w("FirefoxNet", "fxcore 502_burst (>=10 in 30s, >=3 dests, connection test failed) -> restarting only fxcore")
                        serviceScope.launch {
                            restartFxcoreOnly(trigger = "502_burst", fxSettingsOverride = fxSettings)
                        }
                    }
                }
            }
        }
        fxcoreExpiryJob?.cancel()
        fxcoreExpiryJob = serviceScope.launch {
            delay(9 * 60_000L)
            if (!isActive || coordinator.isUserStopping || !activeSessionIsFirefox) return@launch
            val expiryMs = System.currentTimeMillis() + 60_000L
            val expiryTimeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(expiryMs))
            LogRepository.i(
                "FirefoxNet",
                "Mozilla proxy_pass approaching ~10m expiry (expires ~$expiryTimeStr); no re-auth endpoint exposed, monitoring for 502 Bad Gateway bursts"
            )
        }
    }

    private suspend fun restartFxcoreOnly(
        trigger: String,
        fxSettingsOverride: FirefoxSettings? = null
    ) {
        if (!activeSessionIsFirefox || coordinator.isUserStopping || coordinator.isPaused) return
        fxcoreRecoveryMutex.withLock {
            if (!activeSessionIsFirefox || coordinator.isUserStopping || coordinator.isPaused) return
            val settings = ServiceLocator.settingsRepository.getSettings()
            val fx = fxSettingsOverride
                ?: activeSessionFirefoxSettings
                ?: ServiceLocator.firefoxSettingsRepository.getSettings().also { activeSessionFirefoxSettings = it }
            val listenPort = coordinator.activeSocksPort
            if (listenPort !in 1..65535) {
                LogRepository.w("FirefoxNet", "restartFxcoreOnly[$trigger]: invalid activeSocksPort=$listenPort")
                return
            }
            val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
            val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
            val upstreamPort = if (fx.viaAether) {
                activeAetherUpstreamPort ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
            } else null
            if (fx.viaAether && upstreamPort == null) {
                LogRepository.w("FirefoxNet", "restartFxcoreOnly[$trigger]: missing Aether upstream port")
                val secsSince = secondsSinceLastFirefoxChainRestart()
                if (FirefoxRecoveryDecision.decide(false, false, secsSince) == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                    lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                    requestSerializedAutoRestart(
                        trigger = "fxcore_only_missing_upstream",
                        useFreshScan = false,
                        keepTunOpen = true,
                        forceFreshStart = false
                    )
                }
                return
            }
            val upstreamStr = upstreamPort?.let { "127.0.0.1:$it" }
            val backoffsMs = longArrayOf(3_000L, 6_000L, 12_000L)

            for (attempt in 0..backoffsMs.size) {
                if (coordinator.isUserStopping || coordinator.isPaused) return
                LogRepository.i(
                    "FirefoxNet",
                    "restartFxcoreOnly[$trigger]: stopping/starting ONLY libfxcore.so (attempt=${attempt + 1}, listen=$bindHost:$listenPort, upstream=$upstreamStr, keepTunOpen=true)"
                )
                coreManager.stopExternalHandleOnly()
                Fx.waitUntilPortFree(bindHost, listenPort, 3_000L)
                if (coordinator.isUserStopping || coordinator.isPaused) return

                val newFx = FirefoxCore(applicationContext) { code ->
                    coreManager.notifyExternalUnexpectedExit(code, "libfxcore.so")
                }
                val useExtTun = activeExternalHevConfigPath != null && tunInterface != null
                newFx.start(
                    fxSettings = fx,
                    off = false,
                    upstream = upstreamStr,
                    listenAddress = "$bindHost:$listenPort",
                    useTun = useExtTun,
                    tunMtu = activeExternalHevMtu
                )
                Fx.registerSession(newFx)
                coreManager.attachExternalHandle(newFx)
                if (!hasPhysicalNetworkNow()) {
                    newFx.sendControl("NET 0")
                } else {
                    newFx.sendControl("NET 1")
                }

                val apiOk = newFx.awaitApi(15_000L)
                if (apiOk) {
                    val waitStart = SystemClock.elapsedRealtime()
                    var readyToServe = false
                    while (SystemClock.elapsedRealtime() - waitStart < 20_000L) {
                        if (coordinator.isUserStopping || coordinator.isPaused) return
                        if (!newFx.alive || newFx.proxyOffAgainDetected) break
                        val snap = runCatching { newFx.statusSnapshot() }.getOrNull()
                        if (snap != null && FirefoxCore.fatalStatusMessage(applicationContext, snap) != null) break
                        if (snap?.isReadyForConnect == true && CoreProcessManager.isTcpPortAccepting(probeHost, listenPort)) {
                            readyToServe = true
                            break
                        }
                        delay(250L)
                    }
                    if (readyToServe && newFx.alive && !newFx.proxyOffAgainDetected) {
                        if (useExtTun) {
                            val tunCfg = newFx.awaitTunConfig(10_000L)
                            val existingPfd = tunInterface
                            if (tunCfg != null && existingPfd != null) {
                                activeExternalHevConfigPath = tunCfg.configPath
                                activeExternalHevMtu = tunCfg.mtu
                                val dupFd = runCatching { ParcelFileDescriptor.dup(existingPfd.fileDescriptor) }.getOrNull()
                                if (dupFd != null) {
                                    tunManager.startExternalHev(tunCfg.configPath, dupFd)
                                }
                            } else {
                                LogRepository.w("FirefoxTun", "restartFxcoreOnly[$trigger]: missing FXCORE_TUN after restart")
                                readyToServe = false
                            }
                        }
                    }
                    if (readyToServe && newFx.alive && !newFx.proxyOffAgainDetected) {
                        firefoxStuckDetector.onSessionReady()
                        attachFirefoxSessionListeners(fx)
                        coordinator.restoreConnectedAfterRecovery(
                            engineType = currentConnectedTunEngine,
                            pingMs = null
                        )
                        LogRepository.i(
                            "FirefoxNet",
                            "restartFxcoreOnly[$trigger] connected via /status+SOCKS (keepAether=true, keepTunOpen=true, extTun=$useExtTun)"
                        )
                        return
                    }
                }

                if (attempt < backoffsMs.size) {
                    val backoffMs = backoffsMs[attempt]
                    LogRepository.w(
                        "FirefoxNet",
                        "restartFxcoreOnly[$trigger]: fxcore not ready / proxy off again -> waiting ${backoffMs / 1000}s before retry ${attempt + 1}/${backoffsMs.size}"
                    )
                    delay(backoffMs)
                }
            }

            val aetherStillAlive = if (upstreamPort != null) {
                FirefoxCore.pollSocks5UpstreamReady(
                    socksHost = "127.0.0.1",
                    socksPort = upstreamPort,
                    targetHost = "vpn.mozilla.org",
                    targetPort = 443,
                    maxWaitMs = 15_000L,
                    intervalMs = 1_000L
                )
            } else {
                false
            }
            val secsSince = secondsSinceLastFirefoxChainRestart()
            val action = FirefoxRecoveryDecision.decide(
                aetherAlive = aetherStillAlive,
                fxcoreOk = false,
                secondsSinceLastRestart = secsSince
            )
            LogRepository.w(
                "FirefoxNet",
                "restartFxcoreOnly[$trigger] exhausted retries (aetherAlive=$aetherStillAlive, secsSinceChainRestart=$secsSince) -> decision=$action"
            )
            if (action == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                requestSerializedAutoRestart(
                    trigger = "fxcore_only_exhausted_$trigger",
                    useFreshScan = trigger == "fx_stuck_rotate",
                    keepTunOpen = settings.keepTunOnReconnect,
                    forceFreshStart = false
                )
            }
        }
    }

    private suspend fun handleFirefoxStuckRecovery(trigger: String) {
        val currentRoute = coordinator.activeRoute
        if (!FirefoxStuckDetector.shouldMonitor(currentRoute, activeSessionIsFirefox && Fx.sessionRunning)) {
            LogRepository.i("FirefoxStuck", "Ignoring $trigger because active route=$currentRoute is not a Firefox tunnel with fxcore")
            return
        }
        val aetherPort = activeAetherUpstreamPort
            ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
        if (aetherPort != null) {
            LogRepository.i(
                "FirefoxNet",
                "handleFirefoxStuckRecovery[$trigger]: polling Aether SOCKS port=$aetherPort up to 15s (SOCKS5 CONNECT vpn.mozilla.org:443)"
            )
            val aetherAlive = FirefoxCore.pollSocks5UpstreamReady(
                socksHost = "127.0.0.1",
                socksPort = aetherPort,
                targetHost = "vpn.mozilla.org",
                targetPort = 443,
                maxWaitMs = 15_000L,
                intervalMs = 1_000L
            )
            if (aetherAlive) {
                LogRepository.i(
                    "FirefoxNet",
                    "handleFirefoxStuckRecovery[$trigger]: Aether answered SOCKS5 CONNECT -> keeping Aether & TUN, restarting ONLY fxcore"
                )
                restartFxcoreOnly(trigger = trigger)
                return
            }
            val secsSince = secondsSinceLastFirefoxChainRestart()
            val action = FirefoxRecoveryDecision.decide(
                aetherAlive = false,
                fxcoreOk = false,
                secondsSinceLastRestart = secsSince
            )
            LogRepository.w(
                "FirefoxNet",
                "handleFirefoxStuckRecovery[$trigger]: Aether dead (secsSince=$secsSince) -> decision=$action"
            )
            if (action == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                telemetryJob?.cancel()
                requestSerializedAutoRestart(
                    trigger = trigger,
                    useFreshScan = trigger == "fx_stuck_rotate",
                    keepTunOpen = true,
                    forceFreshStart = false
                )
            }
        } else {
            if (trigger != "fx_stuck_rotate") {
                LogRepository.i("FirefoxNet", "handleFirefoxStuckRecovery[$trigger]: direct mode -> restarting ONLY fxcore")
                restartFxcoreOnly(trigger = trigger)
            } else {
                val secsSince = secondsSinceLastFirefoxChainRestart()
                val action = FirefoxRecoveryDecision.decide(
                    aetherAlive = false,
                    fxcoreOk = false,
                    secondsSinceLastRestart = secsSince
                )
                LogRepository.w(
                    "FirefoxNet",
                    "handleFirefoxStuckRecovery[$trigger]: direct exhausted -> decision=$action"
                )
                if (action == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                    lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                    telemetryJob?.cancel()
                    requestSerializedAutoRestart(
                        trigger = trigger,
                        useFreshScan = true,
                        keepTunOpen = false,
                        forceFreshStart = true
                    )
                }
            }
        }
    }

    private suspend fun handleFirefoxPhysicalNetworkChanged() {
        val currentKey = ConnectivityHelper.currentNetworkKey(applicationContext)
        if (!activeSessionIsFirefox || coordinator.isUserStopping || coordinator.isPaused) {
            LogRepository.i("FirefoxNet", "Firefox physical network change ignored (isFirefox=$activeSessionIsFirefox, stopping=${coordinator.isUserStopping}, paused=${coordinator.isPaused}, network=$currentKey)")
            return
        }
        val st = coordinator.state
        if (st != VpnState.CONNECTED && st != VpnState.DEGRADED && st != VpnState.RECONNECTING && st != VpnState.RECOVERING) {
            LogRepository.i("FirefoxNet", "Firefox physical network change ignored because state=${st.name}, network=$currentKey")
            return
        }
        refreshUnderlyingNetworks()
        Fx.session?.sendControl("NET 1")
        val settings = ServiceLocator.settingsRepository.getSettings()
        val fx = activeSessionFirefoxSettings ?: ServiceLocator.firefoxSettingsRepository.getSettings().also { activeSessionFirefoxSettings = it }
        LogRepository.i("FirefoxNet", "viaAether network change observed (network=$currentKey, viaAether=${fx.viaAether})")

        fxNetRecoveryJob?.cancel()
        fxNetRecoveryJob = serviceScope.launch {
            if (fx.viaAether) {
                val aetherPort = activeAetherUpstreamPort
                    ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
                LogRepository.i(
                    "FirefoxNet",
                    "viaAether network change: polling Aether SOCKS port=$aetherPort up to 15s (6s SOCKS5 CONNECT to vpn.mozilla.org:443)"
                )
                val aetherAlive = if (aetherPort != null) {
                    FirefoxCore.pollSocks5UpstreamReady(
                        socksHost = "127.0.0.1",
                        socksPort = aetherPort,
                        targetHost = "vpn.mozilla.org",
                        targetPort = 443,
                        maxWaitMs = 15_000L,
                        intervalMs = 1_000L,
                        perTryTimeoutMs = 6_000
                    )
                } else {
                    false
                }

                if (coordinator.isUserStopping || coordinator.isPaused || !activeSessionIsFirefox) return@launch

                if (aetherAlive) {
                    LogRepository.i("FirefoxNet", "viaAether network change: Aether SOCKS5 probe succeeded; keeping existing Aether process")
                    Fx.session?.resetConnectionTestSignal()
                    runCatching { Fx.session?.reconnect() }

                    val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
                    val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
                    val fxSocksPort = coordinator.activeSocksPort
                    var fxcoreOk = false
                    val fxDeadline = SystemClock.elapsedRealtime() + 20_000L
                    while (SystemClock.elapsedRealtime() < fxDeadline && isActive) {
                        if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                        val curFx = Fx.session
                        if (curFx == null || !curFx.alive || curFx.proxyOffAgainDetected) {
                            break
                        }
                        if (curFx.hasConnectionTestPassed) {
                            fxcoreOk = true
                            break
                        }
                        val snap = runCatching { curFx.statusSnapshot() }.getOrNull()
                        if (snap?.isReadyForConnect == true && fxSocksPort in 1..65535) {
                            val probeOk = withContext(Dispatchers.IO) {
                                FirefoxCore.probeSocks5Connect(
                                    socksHost = probeHost,
                                    socksPort = fxSocksPort,
                                    targetHost = "vpn.mozilla.org",
                                    targetPort = 443,
                                    timeoutMs = 4_000
                                )
                            }
                            if (probeOk) {
                                fxcoreOk = true
                                break
                            }
                        }
                        delay(1_000L)
                    }

                    val secsSince = secondsSinceLastFirefoxChainRestart()
                    val decision = FirefoxRecoveryDecision.decide(
                        aetherAlive = true,
                        fxcoreOk = fxcoreOk,
                        secondsSinceLastRestart = secsSince
                    )
                    LogRepository.i(
                        "FirefoxNet",
                        "viaAether network change: decision=$decision (aetherAlive=true, fxcoreOk=$fxcoreOk, secsSinceChainRestart=$secsSince)"
                    )
                    when (decision) {
                        FirefoxRecoveryAction.NONE -> Unit
                        FirefoxRecoveryAction.RESTART_FXCORE_ONLY -> {
                            restartFxcoreOnly(trigger = "viaAether_net_change", fxSettingsOverride = fx)
                        }
                        FirefoxRecoveryAction.FULL_CHAIN_RESTART -> {
                            lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                            requestSerializedAutoRestart(
                                trigger = "firefox_via_aether_net_change",
                                useFreshScan = false,
                                keepTunOpen = settings.keepTunOnReconnect,
                                forceFreshStart = false
                            )
                        }
                    }
                } else {
                    val secsSince = secondsSinceLastFirefoxChainRestart()
                    val decision = FirefoxRecoveryDecision.decide(
                        aetherAlive = false,
                        fxcoreOk = false,
                        secondsSinceLastRestart = secsSince
                    )
                    LogRepository.w(
                        "FirefoxNet",
                        "viaAether network change: Aether unresponsive after 15s -> decision=$decision (secsSinceChainRestart=$secsSince)"
                    )
                    if (decision == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                        lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                        requestSerializedAutoRestart(
                            trigger = "firefox_via_aether_net_change",
                            useFreshScan = false,
                            keepTunOpen = settings.keepTunOnReconnect,
                            forceFreshStart = false
                        )
                    }
                }
            } else {
                val netChangeStart = SystemClock.elapsedRealtime()
                val fxDeadline = netChangeStart + 20_000L
                var readyOk = false
                while (SystemClock.elapsedRealtime() < fxDeadline && isActive) {
                    if (coordinator.isUserStopping || coordinator.isPaused) return@launch
                    val curFx = Fx.session
                    if (curFx == null || !curFx.alive) break
                    val snap = runCatching { curFx.statusSnapshot() }.getOrNull()
                    if (snap?.isReadyForConnect == true) {
                        readyOk = true
                        break
                    }
                    delay(1_000L)
                }
                val procAlive = Fx.session?.alive == true
                val elapsed = SystemClock.elapsedRealtime() - netChangeStart
                if (readyOk) {
                    LogRepository.i("FirefoxNet", "Firefox Direct recovered after network change in ${elapsed}ms (no restart)")
                    return@launch
                }
                val secsSince = secondsSinceLastFirefoxChainRestart()
                val decision = FirefoxRecoveryDecision.decide(
                    aetherAlive = procAlive,
                    fxcoreOk = false,
                    secondsSinceLastRestart = secsSince
                )
                LogRepository.i(
                    "FirefoxNet",
                    "Firefox Direct /status not ready after ${elapsed}ms (alive=$procAlive, secsSince=$secsSince) -> decision=$decision"
                )
                when (decision) {
                    FirefoxRecoveryAction.NONE -> Unit
                    FirefoxRecoveryAction.RESTART_FXCORE_ONLY -> {
                        restartFxcoreOnly(trigger = "firefox_direct_net_change", fxSettingsOverride = fx)
                    }
                    FirefoxRecoveryAction.FULL_CHAIN_RESTART -> {
                        lastFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                        requestSerializedAutoRestart(
                            trigger = "firefox_direct_net_change",
                            useFreshScan = false,
                            keepTunOpen = settings.keepTunOnReconnect,
                            forceFreshStart = false
                        )
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_START = "app.novavpn.ACTION_START"
        const val ACTION_RESTART_TUN_ONLY = "app.novavpn.ACTION_RESTART_TUN_ONLY"
        const val ACTION_STOP = "app.novavpn.ACTION_STOP"
        const val ACTION_PAUSE = "app.novavpn.ACTION_PAUSE"
        const val ACTION_RESUME = "app.novavpn.ACTION_RESUME"
        const val ACTION_RECONNECT_NOW = "app.novavpn.ACTION_RECONNECT_NOW"
        const val EXTRA_FRESH_SCAN = "extra_fresh_scan"
        const val EXTRA_FORCE_FRESH_TUN = "extra_force_fresh_tun"
        const val EXTRA_FIREFOX_SESSION = "extra_firefox_session"
        const val EXTRA_FIREFOX_SETTINGS_JSON = "extra_firefox_settings_json"
        const val EXTRA_RESTORE_CAUSE = "extra_restore_cause"
        const val EXTRA_RESTORE_PATH = "extra_restore_path"
        const val EXTRA_RESTORE_KILL_TS = "extra_restore_kill_ts"
        const val EXTRA_STOP_SOURCE = "extra_stop_source"
        const val EXTRA_TASK_REMOVED_RESTART_AT_MS = "extra_task_removed_restart_at_ms"
        private const val NOTIFICATION_ID = 4201
        private const val CONSISTENCY_CHECK_INTERVAL_MS = 10_000L
        private const val CORE_TUNNEL_ENDED_WAIT_MS = 25_000L
        private const val WAKELOCK_TIMEOUT_MS = 10 * 60_000L
        private const val WAKELOCK_RENEW_INTERVAL_MS = 8 * 60_000L

        @Volatile
        private var activeInstance: NovaVpnService? = null

        fun isRunning(): Boolean = activeInstance != null

        @Volatile
        private var temporaryDiagnosticsOverride: Pair<VpnProfile, Long>? = null

        /** W5: Applies a time-bounded in-memory profile override for remedy verification without mutating disk profiles. */
        fun setTemporaryDiagnosticsOverride(profile: VpnProfile, ttlMs: Long = 120_000L) {
            temporaryDiagnosticsOverride = profile to (System.currentTimeMillis() + ttlMs.coerceAtLeast(1_000L))
        }

        fun clearTemporaryDiagnosticsOverride() {
            temporaryDiagnosticsOverride = null
        }

        fun resolveActiveProfileWithTempOverride(
            fallback: VpnProfile,
            nowMs: Long = System.currentTimeMillis()
        ): VpnProfile {
            val pair = temporaryDiagnosticsOverride ?: return fallback
            return if (nowMs <= pair.second) {
                pair.first
            } else {
                temporaryDiagnosticsOverride = null
                fallback
            }
        }

        fun markActiveStopRequested() {
            activeInstance?.markIntentionalStopImmediate()
        }

        internal fun resolveFinalizedTunMtu(
            route: RouteChain,
            protocol: AetherProtocol,
            masqueOverH2: Boolean,
            customNetworkMtu: Int? = null
        ): Int {
            val isNonQuicRoute = route == RouteChain.PSIPHON_ONLY ||
                route == RouteChain.TOR_ONLY ||
                route == RouteChain.PSIPHON_REVERSE ||
                route == RouteChain.TOR_REVERSE ||
                route == RouteChain.FIREFOX ||
                route == RouteChain.AETHER_FIREFOX
            val isMasqueQuicH3 = !isNonQuicRoute && !masqueOverH2 && (
                protocol == AetherProtocol.MASQUE ||
                    protocol == AetherProtocol.WARP_IN_MASQUE ||
                    protocol == AetherProtocol.MASQUE_IN_MASQUE
                )
            val carrierCap = if (isMasqueQuicH3) MtuOverhead.QUIC_H3_CAP_MTU else MtuOverhead.MAX_MTU
            val override = customNetworkMtu?.takeIf { it in MtuOverhead.MIN_MTU..carrierCap }
            return override ?: carrierCap
        }
    }
}
