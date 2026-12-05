package app.novavpn.service

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import app.novavpn.core.DevicePlatform
import app.novavpn.core.ProcessUtils
import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.reconnect.SessionDurationTracker
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.TunnelStartOrchestrator
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.data.store.StatsRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

enum class ToggleAction {
    CONNECT,
    DISCONNECT
}

/**
 * Thin command/state facade between the UI/QuickSettings/Widgets and the underlying tunnel owner:
 * - In [VpnMode.VPN]: delegates tunnel lifecycle directly to [NovaVpnService].
 * - In [VpnMode.PROXY_ONLY]: delegates route probing/core startup to [TunnelStartOrchestrator].
 */
class VpnController(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val statsRepo: StatsRepository,
    private val diagnostics: DiagnosticsEngine,
    private val orchestrator: TunnelStartOrchestrator,
    private val isVpnProcess: Boolean = false
) {
    private val useRemoteVpnIpc = !isVpnProcess && !ProcessUtils.isRobolectricRuntime()
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        LogRepository.e("VpnController", "Uncaught coroutine error: ${throwable::class.java.simpleName}: ${throwable.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)
    private val stateMutex = Mutex()

    private val _status = MutableStateFlow(VpnRuntimeStatus())
    val status: StateFlow<VpnRuntimeStatus> = _status.asStateFlow()

    // Last 30 samples of (downBps, upBps) for sparkline
    private val _speedHistory = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val speedHistory: StateFlow<List<Pair<Long, Long>>> = _speedHistory.asStateFlow()

    private val _testingTelemetry = MutableStateFlow(false)
    val testingTelemetry: StateFlow<Boolean> = _testingTelemetry.asStateFlow()

    private val _telemetryUpdatedAtMs = MutableStateFlow(0L)
    val telemetryUpdatedAtMs: StateFlow<Long> = _telemetryUpdatedAtMs.asStateFlow()

    private val _userNotices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val userNotices: SharedFlow<String> = _userNotices.asSharedFlow()

    @Volatile
    private var ipcServer: VpnIpcServer? = null

    @Volatile
    private var outboundIpcMessenger: Messenger? = null

    @Volatile
    private var isIpcBound: Boolean = false

    private val ipcIncomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val bundle = msg.data
            when (msg.what) {
                VpnIpcProtocol.MSG_STATUS_UPDATE -> {
                    val raw = bundle.getString(VpnIpcProtocol.KEY_STATUS_JSON) ?: return
                    val parsed = runCatching {
                        VpnIpcProtocol.json.decodeFromString<VpnRuntimeStatus>(raw)
                    }.getOrNull() ?: return
                    applySyncedRemoteStatus(parsed)
                }
                VpnIpcProtocol.MSG_SPEED_HISTORY -> {
                    val down = bundle.getLongArray(VpnIpcProtocol.KEY_SPEED_DOWN) ?: return
                    val up = bundle.getLongArray(VpnIpcProtocol.KEY_SPEED_UP) ?: return
                    val count = minOf(down.size, up.size)
                    val list = List(count) { idx -> down[idx] to up[idx] }
                    _speedHistory.value = list
                }
                VpnIpcProtocol.MSG_USER_NOTICE -> {
                    val notice = bundle.getString(VpnIpcProtocol.KEY_NOTICE) ?: return
                    if (notice.isNotBlank()) {
                        _userNotices.tryEmit(notice)
                    }
                }
                VpnIpcProtocol.MSG_LOG_BATCH -> {
                    val raw = bundle.getString(VpnIpcProtocol.KEY_LOGS_JSON) ?: return
                    val entries = runCatching {
                        VpnIpcProtocol.json.decodeFromString<List<app.novavpn.domain.model.LogEntry>>(raw)
                    }.getOrNull() ?: return
                    LogRepository.mergeRemoteEntries(entries)
                }
                VpnIpcProtocol.MSG_LOG_ENTRY -> {
                    val raw = bundle.getString(VpnIpcProtocol.KEY_LOGS_JSON) ?: return
                    val entry = runCatching {
                        VpnIpcProtocol.json.decodeFromString<app.novavpn.domain.model.LogEntry>(raw)
                    }.getOrNull() ?: return
                    LogRepository.mergeRemoteEntries(listOf(entry))
                }
                else -> super.handleMessage(msg)
            }
        }
    }

    private val clientIpcMessenger by lazy { Messenger(ipcIncomingHandler) }

    private val ipcConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val remote = Messenger(service)
            outboundIpcMessenger = remote
            sendIpcCommand(VpnIpcProtocol.MSG_REGISTER_CLIENT, includeReplyTo = true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            outboundIpcMessenger = null
            isIpcBound = false
            handleRemoteDisconnectIfProcessDead()
        }

        override fun onBindingDied(name: ComponentName?) {
            outboundIpcMessenger = null
            isIpcBound = false
            handleRemoteDisconnectIfProcessDead()
        }
    }

    init {
        if (useRemoteVpnIpc) {
            refreshStatusFromSnapshot()
            registerIpcReadyReceiver()
            ensureIpcBound()
        }
    }

    internal fun attachIpcServer(server: VpnIpcServer?) {
        ipcServer = server
    }

    internal fun emitUserNotice(message: String) {
        if (message.isNotBlank()) {
            _userNotices.tryEmit(message)
            ipcServer?.publishNotice(message)
        }
    }

    @Volatile
    private var currentSessionAuth: SessionProxyAuth? = null

    @Volatile
    private var proxyUserCancelled: Boolean = false

    private val proxyProcessManager: CoreProcessManager = CoreProcessManager(
        context = context,
        scope = scope,
        onUnexpectedExit = { code, bin ->
            scope.launch {
                if (!proxyUserCancelled && _status.value.state == VpnState.CONNECTED) {
                    LogRepository.w("ProxyMode", "$bin exited ($code), disconnecting proxy mode")
                    stateMutex.withLock {
                        handleProxyStopLocked(DropReason.CORE_EXITED, "Core exited (code $code)", SuggestedFixAction.RUN_DIAGNOSTICS)
                    }
                }
            }
        },
        onFatalTunnelError = { summary ->
            scope.launch {
                if (!proxyUserCancelled && _status.value.state == VpnState.CONNECTED) {
                    LogRepository.w("ProxyMode", "Fatal tunnel error ($summary), stopping proxy mode")
                    runCatching {
                        val redacted = app.novavpn.domain.validation.InputValidators.redactSensitiveForLog(summary)
                        settingsRepo.updateSettings { it.copy(lastConnectFailed = true, lastConnectError = redacted) }
                    }
                    stateMutex.withLock {
                        handleProxyStopLocked(
                            DropReason.CORE_EXITED,
                            "Tunnel connection lost: $summary",
                            SuggestedFixAction.FRESH_SCAN
                        )
                    }
                }
            }
        }
    )

    private var proxyMonitorJob: Job? = null
    private val proxySessionTracker = SessionDurationTracker(
        elapsedMs = { SystemClock.elapsedRealtime() },
        wallMs = { System.currentTimeMillis() }
    )

    private data class PendingSettingsReconnect(
        val tunOnly: Boolean,
        val forceFreshTunRebuild: Boolean,
        val useFreshScan: Boolean
    )

    @Volatile
    private var pendingSettingsReconnect: PendingSettingsReconnect? = null

    @Volatile
    private var lastSurfaceNotifyMs: Long = 0L

    fun currentProxyAuth(): SessionProxyAuth? = currentSessionAuth

    internal fun updateSessionProxyAuth(auth: SessionProxyAuth?) {
        currentSessionAuth = auth
    }

    fun toggleConnect(useFreshScan: Boolean = false) {
        scope.launch {
            when (decideToggleAction(_status.value.state)) {
                ToggleAction.CONNECT -> connectInternal(useFreshScan)
                ToggleAction.DISCONNECT -> {
                    proxyUserCancelled = true
                    requestRemoteOrLocalStopSignal()
                    proxyProcessManager.markIntentionalStop()
                    proxyProcessManager.forceAbort()
                    disconnectInternal(DropReason.USER_DISCONNECTED)
                }
            }
        }
    }

    fun connect(useFreshScan: Boolean = false) {
        scope.launch { connectInternal(useFreshScan) }
    }

    suspend fun connectSyncOrThrow(useFreshScan: Boolean = false) {
        connectInternal(useFreshScan)
    }

    fun disconnect(reason: DropReason = DropReason.USER_DISCONNECTED) {
        proxyUserCancelled = true
        requestRemoteOrLocalStopSignal()
        proxyProcessManager.markIntentionalStop()
        proxyProcessManager.forceAbort()
        scope.launch { disconnectInternal(reason) }
    }

    fun pause() {
        scope.launch {
            val settings = settingsRepo.getSettings()
            if (settings.vpnMode == VpnMode.VPN) {
                sendServiceAction(NovaVpnService.ACTION_PAUSE)
            } else {
                disconnectInternal(DropReason.USER_DISCONNECTED)
            }
        }
    }

    fun resume() {
        scope.launch {
            val settings = settingsRepo.getSettings()
            if (settings.vpnMode == VpnMode.VPN) {
                sendServiceAction(NovaVpnService.ACTION_RESUME)
            } else {
                connectInternal(false)
            }
        }
    }

    fun reconnectFreshScan() {
        scope.launch {
            val settings = settingsRepo.getSettings()
            if (settings.vpnMode == VpnMode.VPN) {
                if (needsVpnPermission(settings)) {
                    connectInternal(useFreshScan = true)
                } else {
                    // NovaVpnService handles reconnecting directly while honoring keepTunOnReconnect
                    sendServiceAction(NovaVpnService.ACTION_START, useFreshScan = true)
                }
            } else {
                if (_status.value.state != VpnState.DISCONNECTED) {
                    disconnectInternal(DropReason.USER_DISCONNECTED)
                    delay(250)
                }
                connectInternal(useFreshScan = true)
            }
        }
    }

    fun switchModeAndReconnectIfActive(previousMode: VpnMode, targetMode: VpnMode) {
        scope.launch {
            val curState = _status.value.state
            if (curState == VpnState.DISCONNECTED || curState == VpnState.ERROR) return@launch
            if (previousMode == targetMode) {
                reconnectForSettingsChange(forceFreshTunRebuild = true, useFreshScan = false)
                return@launch
            }
            if (previousMode == VpnMode.VPN) {
                requestRemoteOrLocalStopSignal()
                sendServiceAction(NovaVpnService.ACTION_STOP)
                var waitedMs = 0L
                while (waitedMs < 3_000L) {
                    val s = _status.value.state
                    if (s == VpnState.DISCONNECTED || s == VpnState.ERROR) break
                    delay(100)
                    waitedMs += 100
                }
            } else {
                proxyUserCancelled = true
                proxyProcessManager.forceAbort()
                stateMutex.withLock {
                    handleProxyStopLocked(DropReason.NETWORK_SWITCHED, null, SuggestedFixAction.NONE)
                }
                delay(150)
            }
            connectInternal(useFreshScan = true)
        }
    }

    fun reconnectForSettingsChange(
        forceFreshTunRebuild: Boolean = false,
        useFreshScan: Boolean = false,
        tunOnly: Boolean = false
    ) {
        scope.launch {
            val curState = _status.value.state
            if (curState == VpnState.CONNECTING) {
                val existing = pendingSettingsReconnect
                pendingSettingsReconnect = if (existing == null) {
                    PendingSettingsReconnect(tunOnly, forceFreshTunRebuild, useFreshScan)
                } else {
                    PendingSettingsReconnect(
                        tunOnly = existing.tunOnly && tunOnly,
                        forceFreshTunRebuild = existing.forceFreshTunRebuild || forceFreshTunRebuild,
                        useFreshScan = existing.useFreshScan || useFreshScan
                    )
                }
                _status.update { it.copy(applyingChanges = true) }
                return@launch
            }
            if (curState != VpnState.CONNECTED &&
                curState != VpnState.RECONNECTING &&
                curState != VpnState.RECOVERING &&
                curState != VpnState.PAUSED
            ) {
                return@launch
            }
            applySettingsReconnectNow(tunOnly, forceFreshTunRebuild, useFreshScan)
        }
    }

    private suspend fun applySettingsReconnectNow(
        tunOnly: Boolean,
        forceFreshTunRebuild: Boolean,
        useFreshScan: Boolean
    ) {
        _status.update { it.copy(applyingChanges = true) }
        val settings = settingsRepo.getSettings()
        if (settings.vpnMode == VpnMode.VPN) {
            if (needsVpnPermission(settings)) {
                connectInternal(useFreshScan = useFreshScan)
            } else if (tunOnly && _status.value.state == VpnState.CONNECTED) {
                sendServiceAction(action = NovaVpnService.ACTION_RESTART_TUN_ONLY)
            } else {
                sendServiceAction(
                    action = NovaVpnService.ACTION_START,
                    useFreshScan = useFreshScan,
                    forceFreshTun = forceFreshTunRebuild
                )
            }
        } else {
            proxyUserCancelled = true
            proxyProcessManager.forceAbort()
            stateMutex.withLock {
                handleProxyStopLocked(DropReason.NETWORK_SWITCHED, null, SuggestedFixAction.NONE)
            }
            delay(200)
            connectInternal(useFreshScan = useFreshScan)
            _status.update { it.copy(applyingChanges = false) }
        }
    }

    fun clearError() {
        _status.update {
            if (it.state == VpnState.ERROR) {
                it.copy(state = VpnState.DISCONNECTED, errorMessage = null, suggestedFix = SuggestedFixAction.NONE)
            } else {
                it.copy(errorMessage = null, suggestedFix = SuggestedFixAction.NONE)
            }
        }
        notifySystemSurfaces()
    }

    fun refreshTelemetry() {
        if (!_testingTelemetry.compareAndSet(false, true)) return
        scope.launch {
            try {
                val st = _status.value
                if (st.state != VpnState.CONNECTED) return@launch
                val auth = currentSessionAuth
                coroutineScope {
                    val pingDeferred = async { diagnostics.verifyRealHttpsConnectivity(st.socksPort, auth) }
                    val geoDeferred = async { diagnostics.fetchExitIpInfo(st.socksPort, auth) }
                    val pingMs = pingDeferred.await().getOrNull()
                    val geo = geoDeferred.await()
                    if (_status.value.state == VpnState.CONNECTED) {
                        _status.update { cur ->
                            cur.copy(
                                pingMs = pingMs ?: cur.pingMs,
                                exitIp = geo?.ip ?: cur.exitIp,
                                exitCountryCode = geo?.countryCode ?: cur.exitCountryCode,
                                exitCity = geo?.city ?: cur.exitCity
                            )
                        }
                        _telemetryUpdatedAtMs.value = System.currentTimeMillis()
                        notifySystemSurfaces()
                    }
                }
            } finally {
                _testingTelemetry.value = false
            }
        }
    }

    fun needsVpnPermission(settings: AppSettings? = null): Boolean {
        val effective = settings ?: return VpnService.prepare(context) != null
        return effective.vpnMode == VpnMode.VPN && VpnService.prepare(context) != null
    }

    private suspend fun connectInternal(useFreshScan: Boolean) = stateMutex.withLock {
        val current = _status.value.state
        if (current == VpnState.CONNECTING || current == VpnState.CONNECTED) return@withLock

        proxyUserCancelled = false
        val settings = settingsRepo.getSettings()
        val profile = settingsRepo.getActiveProfile()

        if (settings.vpnMode == VpnMode.VPN && VpnService.prepare(context) != null) {
            _status.update {
                it.copy(
                    state = VpnState.ERROR,
                    activeProfileName = profile.name,
                    errorMessage = "VPN permission is required before starting tunnel.",
                    suggestedFix = SuggestedFixAction.GRANT_VPN_PERMISSION
                )
            }
            notifySystemSurfaces()
            return@withLock
        }

        _speedHistory.value = emptyList()
        _status.update {
            it.copy(
                state = VpnState.CONNECTING,
                activeProfileName = profile.name,
                activeRoute = profile.routeChain,
                activeProtocol = profile.aetherProtocol,
                errorMessage = null,
                suggestedFix = SuggestedFixAction.NONE,
                smartAutoDecisionReason = null,
                lastDropReason = DropReason.NONE,
                uptimeSeconds = 0L,
                sessionDownBytes = 0L,
                sessionUpBytes = 0L,
                downSpeedBps = 0L,
                upSpeedBps = 0L,
                pingMs = null,
                exitIp = null,
                exitCountryCode = null,
                exitCity = null
            )
        }
        notifySystemSurfaces()

        if (settings.vpnMode == VpnMode.VPN) {
            sendServiceAction(NovaVpnService.ACTION_START, useFreshScan)
        } else {
            startProxyOnlyLocked(settings, profile, useFreshScan)
        }
    }

    private suspend fun disconnectInternal(reason: DropReason) = stateMutex.withLock {
        pendingSettingsReconnect = null
        requestRemoteOrLocalStopSignal()
        val settings = settingsRepo.getSettings()
        if (settings.vpnMode == VpnMode.VPN || _status.value.activeTunEngine != TunEngineType.NONE) {
            sendServiceAction(NovaVpnService.ACTION_STOP)
            // Never scan /proc with killOrphans=true here: NovaVpnService owns the active VPN core
            // process and must shut it down intentionally via SIGTERM without triggering 143 crash alerts.
            proxyMonitorJob?.cancel()
            proxyMonitorJob = null
            proxyProcessManager.stopAll(killOrphans = false)
            if (proxySessionTracker.isActive) {
                handleProxyStopLocked(reason, null, SuggestedFixAction.NONE)
            }
        } else {
            handleProxyStopLocked(reason, null, SuggestedFixAction.NONE)
        }
    }

    private suspend fun startProxyOnlyLocked(settings: AppSettings, profile: VpnProfile, useFreshScan: Boolean) {
        val connectStartMs = SystemClock.elapsedRealtime()
        val networkKey = ConnectivityHelper.currentNetworkKey(context)
        val outcome = orchestrator.startCoreAndProbe(
            coreManager = proxyProcessManager,
            settings = settings,
            profile = profile,
            networkKey = networkKey,
            useFreshScan = useFreshScan,
            isCancelled = { proxyUserCancelled },
            onProbeProgress = { label -> updateSmartProbeStatus(label) },
            verifyHttpsAfterCoreStart = true
        )

        when (outcome) {
            is CoreProbeOutcome.Ready -> {
                val elapsedMs = SystemClock.elapsedRealtime() - connectStartMs
                val effectiveCarrier = outcome.carrierLabel.ifBlank { profile.aetherProtocol.name }
                LogRepository.i(
                    "ConnectSummary",
                    TunnelStartOrchestrator.formatConnectSummary(
                        route = outcome.route,
                        carrier = effectiveCarrier,
                        usedSavedEndpoint = outcome.usedSavedEndpoint,
                        usedQuickCache = outcome.usedQuickCache,
                        winningCandidate = outcome.winningCandidate,
                        timeToConnectedMs = elapsedMs
                    )
                )
                LogRepository.i(
                    "ConnectBreakdown",
                    TunnelStartOrchestrator.formatConnectBreakdownLine(
                        probeMeta = outcome,
                        route = outcome.route,
                        carrier = effectiveCarrier,
                        totalMs = elapsedMs,
                        engineTag = "none",
                        engineStartMs = 0L
                    )
                )
                currentSessionAuth = outcome.auth
                proxySessionTracker.onConnected(outcome.route, TunEngineType.NONE)
                _status.update {
                    it.copy(
                        state = VpnState.CONNECTED,
                        activeProfileName = profile.name,
                        activeRoute = outcome.route,
                        activeProtocol = profile.aetherProtocol,
                        activeTunEngine = TunEngineType.NONE,
                        pingMs = outcome.initialPingMs,
                        smartProbeStatus = null,
                        smartAutoDecisionReason = outcome.smartAutoDecisionReason,
                        applyingChanges = false,
                        waitingForNetwork = false,
                        socksPort = outcome.socksPort,
                        httpPort = outcome.httpPort,
                        lanShareActive = settings.shareProxyOnLan,
                        sessionProxyUser = outcome.auth?.username,
                        sessionProxyPass = outcome.auth?.password
                    )
                }
                notifySystemSurfaces()
                startProxyOnlyTelemetry(outcome.socksPort, outcome.auth, profile)
            }
            is CoreProbeOutcome.Failure -> {
                handleProxyStopLocked(outcome.dropReason, outcome.errorMessage, outcome.suggestedFix)
            }
        }
    }

    private fun startProxyOnlyTelemetry(socksPort: Int, auth: SessionProxyAuth?, profile: VpnProfile) {
        proxyMonitorJob?.cancel()
        proxyMonitorJob = scope.launch {
            var lastRx = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
            var lastTx = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
            var tick = 0
            val startRx = lastRx
            val startTx = lastTx

            launch {
                val geo = diagnostics.fetchExitIpInfo(socksPort, auth)
                if (geo != null) {
                    _status.update {
                        it.copy(exitIp = geo.ip, exitCountryCode = geo.countryCode, exitCity = geo.city)
                    }
                    _telemetryUpdatedAtMs.value = System.currentTimeMillis()
                }
            }

            var pingProbeInFlight = false
            while (isActive && _status.value.state == VpnState.CONNECTED) {
                delay(1000)
                tick++
                val nowRx = TrafficStats.getUidRxBytes(Process.myUid()).coerceAtLeast(0L)
                val nowTx = TrafficStats.getUidTxBytes(Process.myUid()).coerceAtLeast(0L)
                val downBps = (nowRx - lastRx).coerceAtLeast(0L)
                val upBps = (nowTx - lastTx).coerceAtLeast(0L)
                lastRx = nowRx
                lastTx = nowTx

                val totalDown = (nowRx - startRx).coerceAtLeast(0L)
                val totalUp = (nowTx - startTx).coerceAtLeast(0L)

                pushSpeedSample(downBps, upBps)
                _status.update {
                    it.copy(
                        uptimeSeconds = proxySessionTracker.currentUptimeSeconds(),
                        downSpeedBps = downBps,
                        upSpeedBps = upBps,
                        sessionDownBytes = totalDown,
                        sessionUpBytes = totalUp
                    )
                }

                if (!pingProbeInFlight && tick % profile.pingIntervalSec.coerceIn(5, 120) == 0) {
                    pingProbeInFlight = true
                    launch {
                        try {
                            val ping = diagnostics.verifyRealHttpsConnectivity(socksPort, auth).getOrNull()
                            if (_status.value.state == VpnState.CONNECTED) {
                                _status.update { it.copy(pingMs = ping) }
                                if (ping != null) {
                                    _telemetryUpdatedAtMs.value = System.currentTimeMillis()
                                }
                            }
                        } finally {
                            pingProbeInFlight = false
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleProxyStopLocked(
        reason: DropReason,
        errorMsg: String?,
        suggestedFix: SuggestedFixAction
    ): Unit = withContext(NonCancellable) {
        proxyMonitorJob?.cancel()
        proxyMonitorJob = null
        proxyProcessManager.stopAll()
        currentSessionAuth = null

        val prev = _status.value
        val finished = proxySessionTracker.finishAndReset()
        if (finished != null) {
            statsRepo.recordSession(
                SessionRecord(
                    id = UUID.randomUUID().toString(),
                    profileName = prev.activeProfileName.ifBlank { "Nova" },
                    routeChain = finished.routeChain,
                    tunEngine = TunEngineType.NONE,
                    startedAtMs = finished.startedAtWallMs,
                    durationSec = finished.durationSec,
                    downloadBytes = prev.sessionDownBytes,
                    uploadBytes = prev.sessionUpBytes,
                    exitCountryCode = prev.exitCountryCode,
                    dropReason = reason
                )
            )
        }

        val finalState = if (errorMsg != null) VpnState.ERROR else VpnState.DISCONNECTED
        _status.update {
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
                errorMessage = errorMsg,
                suggestedFix = suggestedFix,
                sessionProxyUser = null,
                sessionProxyPass = null
            )
        }
        notifySystemSurfaces()
    }

    internal fun updateRuntimeStatus(transform: (VpnRuntimeStatus) -> VpnRuntimeStatus) {
        val before = _status.value
        val after = transform(before)
        _status.value = after
        if (!useRemoteVpnIpc) {
            ipcServer?.publishStatus(after)
            val shouldPersistSnapshot = after.state != before.state ||
                after.activeRoute != before.activeRoute ||
                after.activeTunEngine != before.activeTunEngine ||
                after.exitIp != before.exitIp ||
                after.socksPort != before.socksPort ||
                after.sessionProxyUser != before.sessionProxyUser
            if (shouldPersistSnapshot && !ProcessUtils.isRobolectricRuntime()) {
                if (after.state == VpnState.DISCONNECTED) {
                    VpnRuntimeSnapshotStore.clear(context)
                } else {
                    VpnRuntimeSnapshotStore.write(context, after)
                }
            }
        }
        onStatusUpdated(before, after)
    }

    private fun applySyncedRemoteStatus(after: VpnRuntimeStatus) {
        val before = _status.value
        _status.value = after
        val user = after.sessionProxyUser
        val pass = after.sessionProxyPass
        currentSessionAuth = if (!user.isNullOrBlank() && !pass.isNullOrBlank()) {
            SessionProxyAuth(user, pass)
        } else {
            null
        }
        onStatusUpdated(before, after)
    }

    private fun onStatusUpdated(before: VpnRuntimeStatus, after: VpnRuntimeStatus) {
        if ((after.exitIp != null && after.exitIp != before.exitIp) ||
            (after.pingMs != null && after.pingMs != before.pingMs)
        ) {
            _telemetryUpdatedAtMs.value = System.currentTimeMillis()
        }
        if (before.state == VpnState.CONNECTING && after.state == VpnState.CONNECTED) {
            val queued = pendingSettingsReconnect
            if (queued != null) {
                pendingSettingsReconnect = null
                scope.launch {
                    applySettingsReconnectNow(
                        tunOnly = queued.tunOnly,
                        forceFreshTunRebuild = queued.forceFreshTunRebuild,
                        useFreshScan = queued.useFreshScan
                    )
                }
            }
        }
        val stateChanged = after.state != before.state ||
            after.activeRoute != before.activeRoute ||
            after.activeProfileName != before.activeProfileName ||
            after.exitIp != before.exitIp
        val now = System.currentTimeMillis()
        if (stateChanged || now - lastSurfaceNotifyMs >= 5_000L) {
            lastSurfaceNotifyMs = now
            notifySystemSurfaces()
        }
    }

    internal fun updateSmartProbeStatus(label: String?) {
        updateRuntimeStatus { it.copy(smartProbeStatus = label) }
    }

    internal fun pushSpeedSample(downBps: Long, upBps: Long) {
        val updated = (_speedHistory.value + (downBps to upBps)).takeLast(30)
        _speedHistory.value = updated
        ipcServer?.publishSpeedHistory(updated)
    }

    fun refreshStatusFromSnapshot() {
        if (!useRemoteVpnIpc) return
        val live = VpnRuntimeSnapshotStore.readLiveStatus(context)
        if (live != null) {
            applySyncedRemoteStatus(live)
        }
        ensureIpcBound()
    }

    fun clearLogs() {
        LogRepository.clear()
        if (useRemoteVpnIpc) {
            sendIpcCommand(VpnIpcProtocol.MSG_CLEAR_LOGS, includeReplyTo = false)
        }
    }

    private fun requestRemoteOrLocalStopSignal() {
        NovaVpnService.markActiveStopRequested()
        if (useRemoteVpnIpc) {
            sendIpcCommand(VpnIpcProtocol.MSG_MARK_STOP_REQUESTED, includeReplyTo = false)
        }
    }

    private fun handleRemoteDisconnectIfProcessDead() {
        if (!useRemoteVpnIpc) return
        val live = VpnRuntimeSnapshotStore.readLiveStatus(context)
        if (live == null && _status.value.state != VpnState.DISCONNECTED) {
            _status.update {
                it.copy(
                    state = VpnState.DISCONNECTED,
                    activeTunEngine = TunEngineType.NONE,
                    downSpeedBps = 0L,
                    upSpeedBps = 0L,
                    waitingForNetwork = false,
                    optimizingConnection = false,
                    applyingChanges = false,
                    sessionProxyUser = null,
                    sessionProxyPass = null
                )
            }
            notifySystemSurfaces()
        }
    }

    private fun registerIpcReadyReceiver() {
        val filter = IntentFilter(VpnIpcProtocol.ACTION_VPN_IPC_READY)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                refreshStatusFromSnapshot()
                ensureIpcBound(forceRebind = true)
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }
    }

    private fun ensureIpcBound(forceRebind: Boolean = false) {
        if (!useRemoteVpnIpc) return
        if (outboundIpcMessenger != null && !forceRebind) return
        if (isIpcBound && !forceRebind) return
        val bindIntent = Intent(context, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_BIND_IPC
        }
        runCatching {
            val bound = context.bindService(bindIntent, ipcConnection, 0)
            isIpcBound = bound
        }
    }

    private fun sendIpcCommand(what: Int, includeReplyTo: Boolean) {
        val target = outboundIpcMessenger ?: return
        val msg = Message.obtain(null, what).apply {
            if (includeReplyTo) {
                replyTo = clientIpcMessenger
            }
        }
        runCatching { target.send(msg) }.onFailure {
            outboundIpcMessenger = null
            isIpcBound = false
        }
    }

    fun checkAutoConnectRules() {
        scope.launch {
            if (_status.value.state != VpnState.DISCONNECTED) return@launch
            val settings = settingsRepo.getSettings()
            if (settings.autoConnect.onUntrustedWifi && ConnectivityHelper.isUntrustedWifi(context, settings)) {
                if (!needsVpnPermission(settings)) {
                    LogRepository.i("AutoConnect", "Untrusted Wi-Fi detected; auto-connecting VPN")
                    connectInternal(false)
                }
            }
        }
    }

    private fun sendServiceAction(
        action: String,
        useFreshScan: Boolean = false,
        forceFreshTun: Boolean = false
    ) {
        val intent = Intent(context, NovaVpnService::class.java).apply {
            this.action = action
            putExtra(NovaVpnService.EXTRA_FRESH_SCAN, useFreshScan)
            putExtra(NovaVpnService.EXTRA_FORCE_FRESH_TUN, forceFreshTun)
        }
        if (action == NovaVpnService.ACTION_STOP) {
            runCatching {
                context.startService(intent)
            }.onFailure {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        } else {
            ContextCompat.startForegroundService(context, intent)
            ensureIpcBound(forceRebind = true)
        }
    }

    internal fun notifySystemSurfaces() {
        if (DevicePlatform.isTv(context)) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, NovaTileService::class.java)
                )
            }
        }
        runCatching {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, NovaVpnWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                val intent = Intent(context, NovaVpnWidgetProvider::class.java).apply {
                    action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
                }
                context.sendBroadcast(intent)
            }
        }
    }

    companion object {
        fun decideToggleAction(state: VpnState): ToggleAction = when (state) {
            VpnState.DISCONNECTED,
            VpnState.ERROR -> ToggleAction.CONNECT
            VpnState.CONNECTED,
            VpnState.PAUSED,
            VpnState.CONNECTING,
            VpnState.RECONNECTING,
            VpnState.RECOVERING -> ToggleAction.DISCONNECT
        }
    }
}
