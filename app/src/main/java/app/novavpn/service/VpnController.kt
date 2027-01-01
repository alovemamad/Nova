package app.novavpn.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.VpnService
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import app.novavpn.core.DevicePlatform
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
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.CoreProcessManager
import app.novavpn.core.reconnect.AutoHealPolicy
import app.novavpn.core.reconnect.SessionDurationTracker
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.TunnelStartOrchestrator
import app.novavpn.data.log.LogRepository
import app.novavpn.data.store.FirefoxSettingsRepository
import app.novavpn.data.store.SettingsRepository
import app.novavpn.data.store.StatsRepository
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SessionRecord
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import com.example.R
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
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
    private val firefoxSettingsRepo: FirefoxSettingsRepository? = null
) {
    private val scopeExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val frames = throwable.stackTrace.take(8).joinToString(" | ") { el ->
            "${el.className.substringAfterLast('.')}.${el.methodName}:${el.lineNumber}"
        }
        val causeFrames = throwable.cause?.let { c ->
            " cause=${c::class.java.simpleName}: ${c.message} @ " +
                c.stackTrace.take(4).joinToString(" | ") { el ->
                    "${el.className.substringAfterLast('.')}.${el.methodName}:${el.lineNumber}"
                }
        }.orEmpty()
        LogRepository.e(
            "VpnController",
            "Uncaught coroutine error: ${throwable::class.java.simpleName}: ${throwable.message} | stack=[$frames]$causeFrames"
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + scopeExceptionHandler)

    init {
        scope.launch {
            while (isActive) {
                delay(60_000L)
                runCatching {
                    val settings = settingsRepo.getSettings()
                    val st = _status.value.state
                    if (st == VpnState.DISCONNECTED || st == VpnState.ERROR) {
                        val ac = settings.autoConnect
                        if (ac.onCellular || ac.onWifi || ac.onUntrustedWifi || ac.onAnyNetwork || ac.onAppLaunchEnabled || ac.startOnBoot) {
                            val cm = context.getSystemService(ConnectivityManager::class.java)
                            val transport = ConnectivityHelper.resolveTransportState(cm, null)
                            val decision = AutoConnectDecider.evaluate(
                                trigger = AutoConnectTrigger.PERIODIC,
                                settings = ac,
                                vpnState = st,
                                hasValidatedWifi = transport.hasValidatedWifi,
                                hasValidatedCellular = transport.hasValidatedCellular,
                                userStoppedAtMs = userStoppedAtMs,
                                nowMs = System.currentTimeMillis(),
                                hasVpnPermission = !needsVpnPermission(settings),
                                isProxyOnly = settings.vpnMode == VpnMode.PROXY_ONLY,
                                hasValidatedNonVpnNetwork = transport.hasValidatedAnyNonVpn
                            )
                            if (decision.shouldConnect) {
                                LogRepository.i("AutoConnect", "trigger=PERIODIC matchedRule=${decision.matchedRule ?: "periodic"} | ${decision.logMessage}")
                                connectInternal(false)
                            }
                        }
                    }
                }
            }
        }
    }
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

    internal fun emitUserNotice(message: String) {
        if (message.isNotBlank()) {
            _userNotices.tryEmit(message)
        }
    }

    @Volatile
    private var currentSessionAuth: SessionProxyAuth? = null

    @Volatile
    private var proxyUserCancelled: Boolean = false

    @Volatile
    var userStoppedAtMs: Long = 0L
        private set

    @Volatile
    private var lastUserStopLogAtMs: Long = 0L

    fun markUserStopped(
        nowMs: Long = System.currentTimeMillis(),
        isExplicitUserDisconnect: Boolean = true
    ) {
        if (!isExplicitUserDisconnect) return
        userStoppedAtMs = nowMs
        if (nowMs - lastUserStopLogAtMs >= 3_000L) {
            lastUserStopLogAtMs = nowMs
            LogRepository.i("AutoConnect", "User intentionally stopped VPN; auto-connect cooldown active for 10 min")
        }
    }

    fun clearUserStoppedCooldown() {
        userStoppedAtMs = 0L
    }

    private val proxyProcessManager: CoreProcessManager = CoreProcessManager(
        context = context,
        scope = scope,
        onUnexpectedExit = { code, bin ->
            scope.launch {
                val st = _status.value.state
                if (!proxyUserCancelled && (st == VpnState.CONNECTED || st == VpnState.DEGRADED || st == VpnState.VALIDATING)) {
                    val fx = proxyFirefoxSettings
                    if (proxyIsFirefoxSession && fx?.viaAether == true && bin == "libfxcore.so") {
                        if (!fxcoreProxyRecoveryMutex.isLocked) {
                            LogRepository.w("FirefoxNet", "Proxy libfxcore.so exited unexpectedly ($code) under AETHER_FIREFOX; trying fxcore-only recovery")
                            restartFxcoreOnlyProxy(trigger = "proxy_unexpected_exit_$code", fxSettings = fx)
                        }
                    } else {
                        LogRepository.w("ProxyMode", "$bin exited ($code), disconnecting proxy mode")
                        stateMutex.withLock {
                            handleProxyStopLocked(DropReason.CORE_EXITED, "Core exited (code $code)", SuggestedFixAction.RUN_DIAGNOSTICS)
                        }
                    }
                }
            }
        },
        onFatalTunnelError = { summary ->
            scope.launch {
                val st = _status.value.state
                if (!proxyUserCancelled && (st == VpnState.CONNECTED || st == VpnState.DEGRADED || st == VpnState.VALIDATING)) {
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
    private var proxyConnectJob: Job? = null
    private var firefoxProxyNetObserver: FirefoxPhysicalNetworkObserver? = null
    private val firefoxStuckDetector = FirefoxStuckDetector()
    @Volatile
    private var proxyFirefoxSettings: FirefoxSettings? = null
    @Volatile
    private var proxyIsFirefoxSession: Boolean = false
    @Volatile
    private var proxyAetherUpstreamPort: Int? = null
    @Volatile
    private var lastProxyFirefoxChainRestartElapsedMs: Long = 0L
    private val proxy502RestartTimestampsMs = ArrayDeque<Long>()
    private val fxcoreProxyRecoveryMutex = Mutex()
    private var fxProxyNetRecoveryJob: Job? = null
    private var fxcoreProxyExpiryJob: Job? = null
    private val fxJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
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

    private val fixedRelay = app.novavpn.core.net.FixedPortSocksRelay()

    fun currentProxyAuth(): SessionProxyAuth? = currentSessionAuth

    internal fun updateSessionProxyAuth(auth: SessionProxyAuth?) {
        currentSessionAuth = auth
    }

    fun currentFixedRelayPort(): Int = fixedRelay.listeningPort.takeIf { it > 0 } ?: 0

    internal suspend fun syncFixedRelay(
        settings: AppSettings,
        upstreamPort: Int,
        upstreamAuth: SessionProxyAuth?
    ): app.novavpn.core.net.FixedPortSocksRelay.StartResult? {
        // A2/A3: Always active whenever tunnel/proxy runs; no password locally or on LAN (guarded by private LAN ACL).
        val creds: SessionProxyAuth? = null
        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val requestedPort = settings.localSocksPort.coerceIn(1024, 65535)
        val upstream = if (upstreamPort in 1..65535) {
            app.novavpn.core.net.FixedPortSocksRelay.UpstreamTarget(
                host = "127.0.0.1",
                port = upstreamPort,
                auth = upstreamAuth
            )
        } else {
            null
        }
        val res = runCatching {
            fixedRelay.startOrUpdate(
                bindHost = bindHost,
                requestedPort = requestedPort,
                clientAuth = creds,
                upstream = upstream,
                enforcePrivateLanAcl = settings.shareProxyOnLan
            )
        }.onFailure { err ->
            LogRepository.e("FixedRelay", "Failed to start FixedPortSocksRelay: ${err.message}")
        }.getOrNull() ?: return null

        _status.update {
            it.copy(
                fixedRelayActive = true,
                fixedRelayRequestedPort = res.requestedPort,
                fixedRelayPort = res.actualPort,
                fixedRelayAuthRequired = res.authRequired,
                fixedRelayUser = creds?.username,
                fixedRelayPass = creds?.password,
                fixedRelayPortFallbackUsed = res.portFallbackUsed
            )
        }
        return res
    }

    internal fun clearFixedRelayUpstream() {
        if (fixedRelay.isRunning) {
            fixedRelay.updateUpstream(null)
        }
    }

    internal fun stopFixedRelay() {
        fixedRelay.stop()
        _status.update {
            it.copy(
                fixedRelayActive = false,
                fixedRelayRequestedPort = 0,
                fixedRelayPort = 0,
                fixedRelayAuthRequired = false,
                fixedRelayUser = null,
                fixedRelayPass = null,
                fixedRelayPortFallbackUsed = false
            )
        }
    }

    fun reconfigureFixedRelayIfActive() {
        scope.launch {
            val st = _status.value
            val active = st.state == VpnState.CONNECTED ||
                st.state == VpnState.DEGRADED ||
                st.state == VpnState.RECONNECTING
            if (!active) {
                stopFixedRelay()
                return@launch
            }
            val latest = settingsRepo.getSettings()
            syncFixedRelay(latest, st.tunnelSocksPort, currentSessionAuth)
        }
    }

    fun toggleFirefoxConnect(
        fxSettings: FirefoxSettings? = null,
        source: app.novavpn.domain.model.StopSource = app.novavpn.domain.model.StopSource.UI_BUTTON
    ) {
        scope.launch {
            val st = _status.value
            if (st.isFirefoxSession && st.state != VpnState.DISCONNECTED && st.state != VpnState.ERROR) {
                app.novavpn.domain.model.StopSource.logStopRequest(
                    source = source,
                    caller = "VpnController.toggleFirefoxConnect",
                    state = st.state,
                    connectedForMs = st.uptimeSeconds.coerceAtLeast(0L) * 1_000L
                )
                if (app.novavpn.domain.model.StopSource.isExplicitUserDisconnect(source)) {
                    markUserStopped()
                }
                proxyUserCancelled = true
                NovaVpnService.markActiveStopRequested()
                proxyProcessManager.markIntentionalStop()
                proxyProcessManager.forceAbort()
                proxyConnectJob?.cancel()
                disconnectInternal(DropReason.USER_DISCONNECTED, source = source)
            } else {
                connectFirefoxInternal(fxSettings = fxSettings, useFreshScan = false)
            }
        }
    }

    fun connectFirefox(fxSettings: FirefoxSettings? = null, useFreshScan: Boolean = false) {
        scope.launch {
            connectFirefoxInternal(fxSettings = fxSettings, useFreshScan = useFreshScan)
        }
    }

    fun applyAndReconnectFirefox(fxSettings: FirefoxSettings) {
        scope.launch {
            val normalized = fxSettings.normalized()
            val st = _status.value
            if (!st.isFirefoxSession || st.state == VpnState.DISCONNECTED || st.state == VpnState.ERROR) {
                connectFirefoxInternal(fxSettings = normalized, useFreshScan = false)
                return@launch
            }
            val settings = settingsRepo.getSettings()
            if (settings.vpnMode == VpnMode.VPN) {
                if (needsVpnPermission(settings)) {
                    connectFirefoxInternal(fxSettings = normalized, useFreshScan = false)
                } else {
                    sendServiceAction(
                        action = NovaVpnService.ACTION_START,
                        useFreshScan = false,
                        forceFreshTun = false,
                        isFirefoxSession = true,
                        firefoxSettings = normalized
                    )
                }
            } else {
                restartFirefoxProxySession(normalized)
            }
        }
    }

    fun toggleConnect(
        useFreshScan: Boolean = false,
        source: app.novavpn.domain.model.StopSource = app.novavpn.domain.model.StopSource.UI_BUTTON
    ) {
        scope.launch {
            val st = _status.value
            when (decideToggleAction(st.state)) {
                ToggleAction.CONNECT -> connectInternal(useFreshScan)
                ToggleAction.DISCONNECT -> {
                    app.novavpn.domain.model.StopSource.logStopRequest(
                        source = source,
                        caller = "VpnController.toggleConnect",
                        state = st.state,
                        connectedForMs = st.uptimeSeconds.coerceAtLeast(0L) * 1_000L
                    )
                    if (app.novavpn.domain.model.StopSource.isExplicitUserDisconnect(source)) {
                        markUserStopped()
                    }
                    proxyUserCancelled = true
                    NovaVpnService.markActiveStopRequested()
                    proxyProcessManager.markIntentionalStop()
                    proxyProcessManager.forceAbort()
                    proxyConnectJob?.cancel()
                    disconnectInternal(DropReason.USER_DISCONNECTED, source = source)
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

    fun disconnect(
        reason: DropReason = DropReason.USER_DISCONNECTED,
        source: app.novavpn.domain.model.StopSource = app.novavpn.domain.model.StopSource.UI_BUTTON
    ) {
        val st = _status.value
        app.novavpn.domain.model.StopSource.logStopRequest(
            source = source,
            caller = "VpnController.disconnect",
            state = st.state,
            connectedForMs = st.uptimeSeconds.coerceAtLeast(0L) * 1_000L
        )
        if (reason == DropReason.USER_DISCONNECTED &&
            app.novavpn.domain.model.StopSource.isExplicitUserDisconnect(source)
        ) {
            markUserStopped()
            app.novavpn.core.ProcessExitTracker.setLastSessionConnected(context, false)
        }
        proxyUserCancelled = true
        NovaVpnService.markActiveStopRequested()
        proxyProcessManager.markIntentionalStop()
        proxyProcessManager.forceAbort()
        proxyConnectJob?.cancel()
        scope.launch { disconnectInternal(reason, source = source) }
    }

    suspend fun cancelInFlightConnectAndWait(
        timeoutMs: Long = 3_500L,
        source: app.novavpn.domain.model.StopSource = app.novavpn.domain.model.StopSource.SETTINGS_CHANGE
    ) {
        pendingSettingsReconnect = null
        val curStatus = _status.value
        val curState = curStatus.state
        if (curState == VpnState.DISCONNECTED || curState == VpnState.ERROR) {
            proxyProcessManager.markIntentionalStop()
            proxyProcessManager.forceAbort()
            return
        }
        app.novavpn.domain.model.StopSource.logStopRequest(
            source = source,
            caller = "VpnController.cancelInFlightConnectAndWait",
            state = curState,
            connectedForMs = curStatus.uptimeSeconds.coerceAtLeast(0L) * 1_000L
        )
        proxyUserCancelled = true
        NovaVpnService.markActiveStopRequested()
        proxyProcessManager.markIntentionalStop()
        proxyProcessManager.forceAbort()
        proxyConnectJob?.cancel()

        val settings = settingsRepo.getSettings()
        if (settings.vpnMode == VpnMode.VPN || _status.value.activeTunEngine != TunEngineType.NONE) {
            sendServiceAction(NovaVpnService.ACTION_STOP, stopSource = source)
        } else {
            scope.launch { disconnectInternal(DropReason.USER_DISCONNECTED, source = source) }
        }
        withTimeoutOrNull(timeoutMs) {
            _status.first { it.state == VpnState.DISCONNECTED || it.state == VpnState.ERROR }
        }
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
            val isFx = _status.value.isFirefoxSession
            val fx = if (isFx) (firefoxSettingsRepo?.getSettings() ?: proxyFirefoxSettings ?: FirefoxSettings()) else null
            if (settings.vpnMode == VpnMode.VPN) {
                if (needsVpnPermission(settings)) {
                    if (isFx) connectFirefoxInternal(fx, useFreshScan = true) else connectInternal(useFreshScan = true)
                } else {
                    // NovaVpnService handles reconnecting directly while honoring keepTunOnReconnect
                    sendServiceAction(
                        NovaVpnService.ACTION_START,
                        useFreshScan = true,
                        isFirefoxSession = isFx,
                        firefoxSettings = fx
                    )
                }
            } else {
                if (_status.value.state != VpnState.DISCONNECTED) {
                    disconnectInternal(DropReason.USER_DISCONNECTED)
                    delay(250)
                }
                if (isFx) connectFirefoxInternal(fx, useFreshScan = true) else connectInternal(useFreshScan = true)
            }
        }
    }

    fun retryPreferredRouteAfterUnstable() {
        scope.launch {
            val settings = settingsRepo.getSettings()
            val opKey = _status.value.unstableRouteNetworkOpKey?.takeIf { it.isNotBlank() }
                ?: ConnectivityHelper.currentNetworkOperatorKey(context, settings.manualOperatorOverride)
            runCatching {
                settingsRepo.updateSettings { s ->
                    s.copy(
                        learnedMasqueCombos = app.novavpn.core.net.diag.NetworkKnowledgeStore.clearUnstableForNetwork(
                            existing = s.learnedMasqueCombos,
                            key = opKey
                        )
                    )
                }
            }
            updateRuntimeStatus {
                it.copy(
                    unstableRouteNotice = null,
                    unstableRouteNetworkOpKey = null,
                    canRetryPreferredRoute = false
                )
            }
            reconnectFreshScan()
        }
    }

    fun reconnectNowFromNotification() {
        scope.launch {
            val settings = settingsRepo.getSettings()
            val st = _status.value
            if (st.state == VpnState.DISCONNECTED || st.state == VpnState.ERROR) return@launch
            val isFx = st.isFirefoxSession
            val fx = if (isFx) (firefoxSettingsRepo?.getSettings() ?: proxyFirefoxSettings ?: FirefoxSettings()) else null
            if (settings.vpnMode == VpnMode.VPN || st.activeTunEngine != TunEngineType.NONE) {
                sendServiceAction(
                    action = NovaVpnService.ACTION_RECONNECT_NOW,
                    useFreshScan = false,
                    isFirefoxSession = isFx,
                    firefoxSettings = fx
                )
            } else if (isFx && fx != null) {
                Fx.session?.sendControl("NET 1")
                val softOk = runCatching {
                    Fx.session?.retryProxy()?.ok == true || Fx.session?.reconnect()?.ok == true
                }.getOrDefault(false)
                if (softOk) {
                    LogRepository.i("FirefoxProxy", "Notification reconnect soft /retry succeeded")
                } else {
                    restartFirefoxProxySession(fx)
                }
            } else {
                NovaProxyForegroundService.startOrUpdate(context, context.getString(R.string.status_reconnecting))
                disconnectInternal(DropReason.NETWORK_SWITCHED)
                delay(250L)
                connectInternal(useFreshScan = false, isAutomaticRestart = true)
            }
        }
    }

    fun switchModeAndReconnectIfActive(previousMode: VpnMode, targetMode: VpnMode) {
        scope.launch {
            val curState = _status.value.state
            if (curState == VpnState.DISCONNECTED || curState == VpnState.ERROR) return@launch
            val wasFx = _status.value.isFirefoxSession
            val fx = if (wasFx) (firefoxSettingsRepo?.getSettings() ?: proxyFirefoxSettings ?: FirefoxSettings()) else null
            if (previousMode == targetMode) {
                reconnectForSettingsChange(forceFreshTunRebuild = true, useFreshScan = false)
                return@launch
            }
            if (previousMode == VpnMode.VPN) {
                app.novavpn.domain.model.StopSource.logStopRequest(
                    source = app.novavpn.domain.model.StopSource.MODE_SWITCH,
                    caller = "VpnController.switchModeAndReconnectIfActive",
                    state = curState,
                    connectedForMs = _status.value.uptimeSeconds.coerceAtLeast(0L) * 1_000L
                )
                NovaVpnService.markActiveStopRequested()
                sendServiceAction(
                    NovaVpnService.ACTION_STOP,
                    stopSource = app.novavpn.domain.model.StopSource.MODE_SWITCH
                )
                var waitedMs = 0L
                while (waitedMs < 6_500L) {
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
            if (wasFx) connectFirefoxInternal(fx, useFreshScan = true) else connectInternal(useFreshScan = true)
        }
    }

    fun reconnectForSettingsChange(
        forceFreshTunRebuild: Boolean = false,
        useFreshScan: Boolean = false,
        tunOnly: Boolean = false
    ) {
        scope.launch {
            val curState = _status.value.state
            if (curState == VpnState.CONNECTING || curState == VpnState.VALIDATING) {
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
                curState != VpnState.DEGRADED &&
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
        val isFx = _status.value.isFirefoxSession
        val fx = if (isFx) (firefoxSettingsRepo?.getSettings() ?: proxyFirefoxSettings ?: FirefoxSettings()) else null
        if (settings.vpnMode == VpnMode.VPN) {
            if (needsVpnPermission(settings)) {
                if (isFx) connectFirefoxInternal(fx, useFreshScan = useFreshScan) else connectInternal(useFreshScan = useFreshScan)
            } else if (tunOnly && (_status.value.state == VpnState.CONNECTED || _status.value.state == VpnState.DEGRADED)) {
                sendServiceAction(action = NovaVpnService.ACTION_RESTART_TUN_ONLY)
            } else {
                sendServiceAction(
                    action = NovaVpnService.ACTION_START,
                    useFreshScan = useFreshScan,
                    forceFreshTun = forceFreshTunRebuild,
                    isFirefoxSession = isFx,
                    firefoxSettings = fx
                )
            }
        } else {
            proxyUserCancelled = true
            proxyProcessManager.forceAbort()
            stateMutex.withLock {
                handleProxyStopLocked(DropReason.NETWORK_SWITCHED, null, SuggestedFixAction.NONE)
            }
            delay(200)
            if (isFx) {
                connectFirefoxInternal(fx, useFreshScan = useFreshScan, isAutomaticRestart = true)
            } else {
                connectInternal(useFreshScan = useFreshScan, isAutomaticRestart = true)
            }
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
                if (st.state != VpnState.CONNECTED && st.state != VpnState.DEGRADED) return@launch
                val auth = currentSessionAuth
                coroutineScope {
                    val tunnelPort = st.tunnelSocksPort.takeIf { it in 1..65535 }
                    val tunnelAuth = auth.takeIf { st.tunnelSocksUsesAuth }
                    if (tunnelPort == null) {
                        LogRepository.w("Telemetry", "skipping tunnel probes: final SOCKS endpoint unavailable")
                    }
                    val pingDeferred = async {
                        tunnelPort?.let { diagnostics.verifyRealHttpsConnectivity(it, tunnelAuth) }?.getOrNull()
                    }
                    val geoDeferred = async {
                        tunnelPort?.let { diagnostics.fetchExitIpInfo(it, tunnelAuth) }
                    }
                    val pingMs = pingDeferred.await()
                    val geo = geoDeferred.await()
                    val curState = _status.value.state
                    if (curState == VpnState.CONNECTED || curState == VpnState.DEGRADED) {
                        val promotedState = if (curState == VpnState.DEGRADED && pingMs != null) VpnState.CONNECTED else curState
                        _status.update { cur ->
                            cur.copy(
                                state = promotedState,
                                pingMs = pingMs ?: cur.pingMs,
                                exitIp = geo?.ip ?: cur.exitIp,
                                exitCountryCode = geo?.countryCode ?: cur.exitCountryCode,
                                exitCountryVerified = !geo?.countryCode.isNullOrBlank() || cur.exitCountryVerified,
                                exitCity = geo?.city ?: cur.exitCity,
                                tunnelValidationNote = if (promotedState == VpnState.CONNECTED) null else cur.tunnelValidationNote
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

    private suspend fun stopActiveOtherSessionIfNeeded(targetIsFirefox: Boolean) {
        val current = _status.value
        val active = current.state != VpnState.DISCONNECTED && current.state != VpnState.ERROR
        if (!active || current.isFirefoxSession == targetIsFirefox) return
        LogRepository.i(
            "VpnController",
            "Stopping active ${if (current.isFirefoxSession) "Firefox" else "normal"} session before starting ${if (targetIsFirefox) "Firefox" else "normal"} session"
        )
        cancelInFlightConnectAndWait(timeoutMs = 5_500L)
        if (current.isFirefoxSession) {
            runCatching { Fx.clearSessionAndRelease() }
        }
        delay(300L)
    }

    private suspend fun connectInternal(
        useFreshScan: Boolean,
        isAutomaticRestart: Boolean = false
    ) {
        stopActiveOtherSessionIfNeeded(targetIsFirefox = false)
        stateMutex.withLock {
            val current = _status.value.state
            if (current == VpnState.CONNECTING ||
                current == VpnState.VALIDATING ||
                current == VpnState.CONNECTED ||
                current == VpnState.DEGRADED
            ) {
                return@withLock
            }

            proxyUserCancelled = false
            proxyIsFirefoxSession = false
            proxyFirefoxSettings = null
            val settings = settingsRepo.getSettings()
            val profile = settingsRepo.getActiveProfile()
            val opInfo = OperatorDetector.detect(context, settings.manualOperatorOverride)
            val isFa = Locale.getDefault().language.equals("fa", ignoreCase = true)
            val opLabel = OperatorDetector.displayLabel(opInfo.operatorId, opInfo.carrierName, isFa)

            if (settings.vpnMode == VpnMode.VPN && VpnService.prepare(context) != null) {
                _status.update {
                    it.copy(
                        state = VpnState.ERROR,
                        activeProfileName = profile.name,
                        isFirefoxSession = false,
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
                    activeSni = profile.masqueSni.ifBlank { null },
                    isFirefoxSession = false,
                    errorMessage = null,
                    suggestedFix = SuggestedFixAction.NONE,
                    smartAutoDecisionReason = null,
                    lastDropReason = DropReason.NONE,
                    uptimeSeconds = 0L,
                    sessionDownBytes = 0L,
                    sessionUpBytes = 0L,
                    downSpeedBps = 0L,
                    upSpeedBps = 0L,
                    trafficStatsAvailable = false,
                    trafficStatsSource = "",
                    pingMs = null,
                    exitIp = null,
                    exitCountryCode = null,
                    exitCountryVerified = false,
                    exitCity = null,
                    activeOperator = opInfo.operatorId,
                    activeOperatorName = opLabel,
                    tunnelValidationNote = null
                )
            }
            notifySystemSurfaces()

            if (settings.vpnMode == VpnMode.VPN) {
                try {
                    sendServiceAction(NovaVpnService.ACTION_START, useFreshScan, isFirefoxSession = false)
                } catch (t: Throwable) {
                    _status.update {
                        it.copy(
                            state = VpnState.DISCONNECTED,
                            smartProbeStatus = null,
                            applyingChanges = false
                        )
                    }
                    notifySystemSurfaces()
                    throw t
                }
            } else {
                try {
                    NovaProxyForegroundService.startOrUpdate(context, context.getString(R.string.status_connecting))
                } catch (t: Throwable) {
                    _status.update {
                        it.copy(
                            state = VpnState.DISCONNECTED,
                            smartProbeStatus = null,
                            applyingChanges = false
                        )
                    }
                    notifySystemSurfaces()
                    throw t
                }
                val job = scope.launch {
                    stateMutex.withLock {
                        if (!proxyUserCancelled) {
                            startProxyOnlyLocked(settings, profile, useFreshScan, isAutomaticRestart)
                        }
                    }
                }
                proxyConnectJob = job
            }
        }
    }

    private suspend fun connectFirefoxInternal(
        fxSettings: FirefoxSettings? = null,
        useFreshScan: Boolean = false,
        isAutomaticRestart: Boolean = false
    ) {
        stopActiveOtherSessionIfNeeded(targetIsFirefox = true)
        stateMutex.withLock {
            val current = _status.value.state
            if (current == VpnState.CONNECTING ||
                current == VpnState.VALIDATING ||
                current == VpnState.CONNECTED ||
                current == VpnState.DEGRADED
            ) {
                return@withLock
            }

            proxyUserCancelled = false
            val resolvedFx = (fxSettings ?: firefoxSettingsRepo?.getSettings() ?: FirefoxSettings()).normalized()
            val settings = settingsRepo.getSettings()
            val fxProfile = resolvedFx.toTransientProfile()
            val opInfo = OperatorDetector.detect(context, settings.manualOperatorOverride)
            val isFa = Locale.getDefault().language.equals("fa", ignoreCase = true)
            val opLabel = OperatorDetector.displayLabel(opInfo.operatorId, opInfo.carrierName, isFa)
            proxyIsFirefoxSession = true
            proxyFirefoxSettings = resolvedFx
            if (!isAutomaticRestart) {
                firefoxStuckDetector.resetAll()
            }

            if (settings.vpnMode == VpnMode.VPN && VpnService.prepare(context) != null) {
                _status.update {
                    it.copy(
                        state = VpnState.ERROR,
                        activeProfileName = FirefoxSettings.TRANSIENT_PROFILE_NAME,
                        activeRoute = fxProfile.routeChain,
                        isFirefoxSession = true,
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
                    activeProfileName = FirefoxSettings.TRANSIENT_PROFILE_NAME,
                    activeRoute = fxProfile.routeChain,
                    activeProtocol = fxProfile.aetherProtocol,
                    activeSni = null,
                    isFirefoxSession = true,
                    errorMessage = null,
                    suggestedFix = SuggestedFixAction.NONE,
                    smartAutoDecisionReason = null,
                    lastDropReason = DropReason.NONE,
                    uptimeSeconds = 0L,
                    sessionDownBytes = 0L,
                    sessionUpBytes = 0L,
                    downSpeedBps = 0L,
                    upSpeedBps = 0L,
                    trafficStatsAvailable = false,
                    trafficStatsSource = "",
                    pingMs = null,
                    exitIp = null,
                    exitCountryCode = null,
                    exitCountryVerified = false,
                    exitCity = null,
                    activeOperator = opInfo.operatorId,
                    activeOperatorName = opLabel,
                    tunnelValidationNote = null
                )
            }
            notifySystemSurfaces()

            if (settings.vpnMode == VpnMode.VPN) {
                sendServiceAction(
                    action = NovaVpnService.ACTION_START,
                    useFreshScan = useFreshScan,
                    forceFreshTun = false,
                    isFirefoxSession = true,
                    firefoxSettings = resolvedFx
                )
            } else {
                NovaProxyForegroundService.startOrUpdate(context, context.getString(R.string.status_connecting))
                val job = scope.launch {
                    stateMutex.withLock {
                        if (!proxyUserCancelled) {
                            startProxyOnlyLocked(
                                settings = settings,
                                profile = fxProfile,
                                useFreshScan = useFreshScan,
                                isAutomaticRestart = isAutomaticRestart,
                                fxSettingsOverride = resolvedFx
                            )
                        }
                    }
                }
                proxyConnectJob = job
            }
        }
    }

    private suspend fun restartFirefoxProxySession(
        fxSettings: FirefoxSettings,
        onSecondStuckError: Boolean = false
    ) {
        LogRepository.i("FirefoxProxy", "Restarting Firefox proxy session (viaAether=${fxSettings.viaAether})")
        proxyUserCancelled = true
        proxyProcessManager.markIntentionalStop()
        proxyProcessManager.forceAbort()
        proxyConnectJob?.cancel()
        stateMutex.withLock {
            handleProxyStopLocked(
                reason = DropReason.NETWORK_SWITCHED,
                errorMsg = null,
                suggestedFix = SuggestedFixAction.NONE,
                keepFirefoxStuckCount = true,
                keepForegroundService = !onSecondStuckError
            )
        }
        delay(300L)
        if (!onSecondStuckError) {
            connectFirefoxInternal(fxSettings = fxSettings, useFreshScan = false, isAutomaticRestart = true)
        }
    }

    private suspend fun disconnectInternal(
        reason: DropReason,
        source: app.novavpn.domain.model.StopSource = app.novavpn.domain.model.StopSource.SYSTEM_UNKNOWN
    ) = stateMutex.withLock {
        pendingSettingsReconnect = null
        NovaVpnService.markActiveStopRequested()
        val settings = settingsRepo.getSettings()
        if (settings.vpnMode == VpnMode.VPN || _status.value.activeTunEngine != TunEngineType.NONE) {
            sendServiceAction(NovaVpnService.ACTION_STOP, stopSource = source)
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

    private suspend fun startProxyOnlyLocked(
        settings: AppSettings,
        profile: VpnProfile,
        useFreshScan: Boolean,
        isAutomaticRestart: Boolean = false,
        fxSettingsOverride: FirefoxSettings? = null
    ) {
        val connectStartMs = SystemClock.elapsedRealtime()
        val networkKey = ConnectivityHelper.currentNetworkKey(context)
        val opInfo = OperatorDetector.detect(context, settings.manualOperatorOverride)
        val networkOperatorKey = ConnectivityHelper.currentNetworkOperatorKey(context, settings.manualOperatorOverride)
        val hasGlobalIpv6 = ConnectivityHelper.hasGlobalIpv6Address(context)
        val outcome = try {
            orchestrator.startCoreAndProbe(
                coreManager = proxyProcessManager,
                settings = settings,
                profile = profile,
                networkKey = networkKey,
                useFreshScan = useFreshScan,
                isCancelled = { proxyUserCancelled },
                onProbeProgress = { label -> updateSmartProbeStatus(label) },
                verifyHttpsAfterCoreStart = true,
                networkOperatorKey = networkOperatorKey,
                hasGlobalIpv6 = hasGlobalIpv6,
                isAutomaticRestart = isAutomaticRestart || useFreshScan,
                firefoxSettingsOverride = fxSettingsOverride,
                onExitCountryFallbackNotice = { notice -> emitUserNotice(notice) },
                isPhysicalLinkHealthy = {
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                },
                waitForValidatedOnline = { timeoutMs ->
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    if (ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)) {
                        true
                    } else {
                        val deadline = SystemClock.elapsedRealtime() + timeoutMs
                        while (SystemClock.elapsedRealtime() < deadline && !proxyUserCancelled) {
                            if (ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)) break
                            delay(250L)
                        }
                        ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                    }
                }
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                handleProxyStopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE)
            }
            throw ce
        }

        when (outcome) {
            is CoreProbeOutcome.Ready -> {
                val elapsedMs = SystemClock.elapsedRealtime() - connectStartMs
                val winningProfile = outcome.sessionProfile ?: profile
                val isFxSession = fxSettingsOverride != null || RouteChain.isFirefoxRoute(outcome.route)
                val effectiveCarrier = outcome.carrierLabel.ifBlank { winningProfile.aetherProtocol.name }
                val activeSniValue = (outcome.sessionAttemptSpec?.sni ?: winningProfile.masqueSni).ifBlank { null }
                val latestSettings = settingsRepo.getSettings()
                val activeProf = if (isFxSession) null else settingsRepo.getActiveProfile()
                val isDerived = false
                val aetherArgs = outcome.plan.stages.flatMap { it.args }
                val aetherVer = if (outcome.route != RouteChain.FIREFOX &&
                    outcome.route != RouteChain.PSIPHON_ONLY &&
                    outcome.route != RouteChain.TOR_ONLY
                ) {
                    AetherCoreAdapter.displayVersion()
                } else {
                    ""
                }
                LogRepository.i(
                    "ConnectSummary",
                    TunnelStartOrchestrator.formatConnectSummary(
                        route = outcome.route,
                        carrier = effectiveCarrier,
                        usedSavedEndpoint = outcome.usedSavedEndpoint,
                        usedQuickCache = outcome.usedQuickCache,
                        winningCandidate = outcome.winningCandidate,
                        timeToConnectedMs = elapsedMs,
                        activeProfileId = activeProf?.id ?: FirefoxSettings.TRANSIENT_PROFILE_ID,
                        activeProfileName = activeProf?.name ?: FirefoxSettings.TRANSIENT_PROFILE_NAME,
                        isNetworkDerived = isDerived,
                        aetherArgs = aetherArgs,
                        aetherVersion = aetherVer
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
                if (isFxSession) {
                    proxyAetherUpstreamPort = outcome.plan.internalChainPort
                    firefoxStuckDetector.onSessionReady()
                    attachProxyFirefoxSessionListeners(fxSettingsOverride ?: proxyFirefoxSettings)
                } else {
                    proxyAetherUpstreamPort = null
                }
                _status.update {
                    it.copy(
                        state = VpnState.VALIDATING,
                        activeProfileName = if (isFxSession) FirefoxSettings.TRANSIENT_PROFILE_NAME else profile.name,
                        activeRoute = outcome.route,
                        activeProtocol = winningProfile.aetherProtocol,
                        activeSni = activeSniValue,
                        activeTunEngine = TunEngineType.NONE,
                        isFirefoxSession = isFxSession,
                        smartProbeStatus = context.getString(R.string.status_validating),
                        smartAutoDecisionReason = outcome.smartAutoDecisionReason,
                        applyingChanges = false,
                        waitingForNetwork = false,
                        socksPort = outcome.socksPort,
                        tunnelSocksHost = "127.0.0.1",
                        tunnelSocksPort = outcome.socksPort,
                        tunnelSocksUsesAuth = outcome.auth != null,
                        httpPort = outcome.httpPort,
                        lanShareActive = latestSettings.shareProxyOnLan,
                        sessionProxyUser = outcome.auth?.username,
                        sessionProxyPass = outcome.auth?.password,
                        activeOperator = opInfo.operatorId,
                        activeOperatorName = OperatorDetector.displayLabel(
                            opInfo.operatorId,
                            opInfo.carrierName,
                            Locale.getDefault().language.equals("fa", ignoreCase = true)
                        ),
                        exitCountryVerified = false,
                        trafficStatsAvailable = false,
                        trafficStatsSource = ""
                    )
                }
                notifySystemSurfaces()
                val probeRes = diagnostics.verifyTunnelTraffic(
                    socksPort = outcome.socksPort,
                    auth = outcome.auth,
                    route = outcome.route.name
                )
                if (proxyUserCancelled) {
                    handleProxyStopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE)
                    return
                }
                if (probeRes.isFailure) {
                    val reason = probeRes.exceptionOrNull()?.message ?: "TrafficCheck failed"
                    LogRepository.w("TrafficCheck", "proxy-only connection rejected route=${outcome.route} reason=$reason")
                    handleProxyStopLocked(DropReason.CORE_EXITED, reason, SuggestedFixAction.RUN_DIAGNOSTICS)
                    return
                }
                val finalState = VpnState.CONNECTED
                val validationNote = null
                val validatedPing = probeRes.getOrNull() ?: outcome.initialPingMs
                _status.update {
                    it.copy(
                        state = finalState,
                        pingMs = validatedPing,
                        smartProbeStatus = null,
                        tunnelValidationNote = validationNote,
                        trafficStatsAvailable = true,
                        trafficStatsSource = "uid_proxy"
                    )
                }
                app.novavpn.core.ProcessExitTracker.onTunnelConnectedAfterKill(context)
                NovaProxyForegroundService.startOrUpdate(
                    context,
                    context.getString(
                        if (finalState == VpnState.DEGRADED) R.string.status_degraded else R.string.status_connected
                    ) + " · ${outcome.route.name}"
                )
                notifySystemSurfaces()
                syncFixedRelay(latestSettings, outcome.socksPort, outcome.auth)
                startProxyOnlyTelemetry(outcome.socksPort, outcome.auth, winningProfile, fxSettingsOverride)
            }
            is CoreProbeOutcome.Failure -> {
                handleProxyStopLocked(outcome.dropReason, outcome.errorMessage, outcome.suggestedFix)
            }
        }
    }

    private fun startProxyOnlyTelemetry(
        socksPort: Int,
        auth: SessionProxyAuth?,
        profile: VpnProfile,
        fxSettings: FirefoxSettings? = null
    ) {
        if (fxSettings != null) {
            firefoxProxyNetObserver?.stop()
            firefoxProxyNetObserver = FirefoxPhysicalNetworkObserver(
                context = context,
                scope = scope,
                debounceMs = 2_000L,
                onLinkDown = { reason ->
                    LogRepository.w("NetEvent", "Firefox Proxy LinkDown($reason) -> NET 0 sent")
                },
                onLinkRecovered = { downForMs, reason ->
                    LogRepository.i("NetEvent", "Firefox Proxy LinkRecovered(downForMs=${downForMs}ms, reason=$reason) -> NET 1 sent")
                },
                onPhysicalNetworkChanged = {
                    if (_status.value.state == VpnState.CONNECTED && _status.value.isFirefoxSession && !proxyUserCancelled) {
                        Fx.session?.sendControl("NET 1")
                        handleProxyFirefoxPhysicalNetworkChanged(fxSettings)
                    }
                }
            ).also { it.start() }
        }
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
                        it.copy(
                            exitIp = geo.ip,
                            exitCountryCode = geo.countryCode,
                            exitCountryVerified = !geo.countryCode.isNullOrBlank(),
                            exitCity = geo.city
                        )
                    }
                    _telemetryUpdatedAtMs.value = System.currentTimeMillis()
                }
            }

            var pingProbeInFlight = false
            while (isActive && (_status.value.state == VpnState.CONNECTED || _status.value.state == VpnState.DEGRADED)) {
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
                        sessionUpBytes = totalUp,
                        trafficStatsAvailable = true,
                        trafficStatsSource = "uid_proxy"
                    )
                }
                if (tick % 2 == 0) {
                    runCatching { NovaWidgetUpdater.updateAll(context) }
                }

                if (fxSettings != null && (tick == 8 || tick % 60 == 0)) {
                    val alertPct = fxSettings.alertPercent
                    launch {
                        runCatching {
                            val sess = Fx.session
                            sess?.accounts()?.let { list ->
                                FxUsage.record(context, list, alertPct, alertPct > 0)
                            }
                            sess?.usage()?.let { report ->
                                FxUsage.syncCoreUsage(context, report)
                            }
                        }
                    }
                }

                val fxMonitorActive = FirefoxStuckDetector.shouldMonitor(
                    activeRoute = profile.routeChain,
                    hasFxcoreUpstream = fxSettings != null && Fx.sessionRunning
                )
                if (!fxMonitorActive && fxSettings != null) {
                    firefoxStuckDetector.resetAll()
                }
                if (fxMonitorActive && tick % 5 == 0) {
                    val snap = Fx.session?.statusSnapshot()
                    val coreErr = listOfNotNull(snap?.connectFailure, snap?.stateReason).firstOrNull { it.isNotBlank() }
                    val rxGrew = downBps > 0L
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    val isValidated = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                    val stuckAction = firefoxStuckDetector.evaluatePoll(
                        exitCountry = snap?.exitCountry.orEmpty(),
                        isNetworkValidated = isValidated,
                        rxGrew = rxGrew,
                        coreErrorReason = coreErr,
                        activeRoute = profile.routeChain,
                        hasFxcoreUpstream = fxSettings != null && Fx.sessionRunning
                    )
                    when (stuckAction) {
                        is FirefoxStuckAction.RESTART_CHAIN_ONCE -> {
                            val softRetryOk = runCatching { Fx.session?.retryProxy()?.ok == true }.getOrDefault(false)
                            if (softRetryOk) {
                                LogRepository.i("FirefoxNet", "Proxy fxcore soft /retry succeeded; keeping session")
                            } else {
                                fxSettings?.let { fs -> launch { handleProxyFirefoxStuckRecovery("fx_stuck_once", fs) } }
                                return@launch
                            }
                        }
                        is FirefoxStuckAction.RESTART_CHAIN_FRESH -> {
                            val softRestartOk = runCatching { Fx.session?.restartProxy()?.ok == true }.getOrDefault(false)
                            if (softRestartOk) {
                                LogRepository.i("FirefoxNet", "Proxy fxcore soft /proxy/restart succeeded; keeping session")
                            } else {
                                fxSettings?.let { fs -> launch { handleProxyFirefoxStuckRecovery("fx_stuck_fresh", fs) } }
                                return@launch
                            }
                        }
                        is FirefoxStuckAction.RESTART_CHAIN_ROTATE -> {
                            fxSettings?.let { fs -> launch { handleProxyFirefoxStuckRecovery("fx_stuck_rotate", fs) } }
                            return@launch
                        }
                        is FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE -> {
                            LogRepository.w("FirefoxStuck", "Proxy Firefox failure persisted >= 10m with healthy network; showing soft notice")
                            emitUserNotice(context.getString(R.string.fx_stuck_failed))
                        }
                        is FirefoxStuckAction.STOP_PERMANENT -> {
                            val reason = (stuckAction as FirefoxStuckAction.STOP_PERMANENT).reason
                            val permMsg = if (reason.lowercase().contains("x509") || reason.lowercase().contains("certificate")) {
                                "گواهی ریشهٔ سرور روی این گوشی شناخته نمی‌شود؛ برنامه را به‌روزرسانی کنید یا تاریخ/ساعت گوشی را بررسی کنید"
                            } else {
                                reason
                            }
                            launch {
                                stateMutex.withLock {
                                    handleProxyStopLocked(
                                        DropReason.CORE_EXITED,
                                        permMsg,
                                        SuggestedFixAction.NONE,
                                        keepFirefoxStuckCount = false
                                    )
                                }
                            }
                            return@launch
                        }
                        else -> Unit
                    }
                }

                val probeTimeoutMs = AutoHealPolicy.monitorProbeTimeoutMs(profile.routeChain)
                val minIntervalSec = if (probeTimeoutMs > 8_000L) 8 else 1
                val effectiveTickInterval = if (fxSettings != null) 15 else profile.pingIntervalSec.coerceIn(minIntervalSec, 120)
                if (!pingProbeInFlight && tick % effectiveTickInterval == 0) {
                    pingProbeInFlight = true
                    launch {
                        try {
                            val ping = if (fxMonitorActive) {
                                val cmProbe = context.getSystemService(ConnectivityManager::class.java)
                                val isValidatedProbe = cmProbe != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cmProbe)
                                val multiOk = if (isValidatedProbe) FirefoxStuckDetector.probeMultiSource(diagnostics, socksPort) else true
                                val rxGrew = downBps > 0L
                                val stuckRes = firefoxStuckDetector.onMultiProbeResult(
                                    allProbesFailed = !multiOk,
                                    rxGrew = rxGrew,
                                    isNetworkValidated = isValidatedProbe,
                                    coreErrorReason = null,
                                    activeRoute = profile.routeChain,
                                    hasFxcoreUpstream = fxSettings != null && Fx.sessionRunning
                                )
                                when (stuckRes) {
                                    is FirefoxStuckAction.RESTART_CHAIN_ONCE -> {
                                        val softOk = runCatching { Fx.session?.retryProxy()?.ok == true }.getOrDefault(false)
                                        if (!softOk) fxSettings?.let { fs -> handleProxyFirefoxStuckRecovery("fx_stuck_once", fs) }
                                    }
                                    is FirefoxStuckAction.RESTART_CHAIN_FRESH -> {
                                        val softOk = runCatching { Fx.session?.restartProxy()?.ok == true }.getOrDefault(false)
                                        if (!softOk) fxSettings?.let { fs -> handleProxyFirefoxStuckRecovery("fx_stuck_fresh", fs) }
                                    }
                                    is FirefoxStuckAction.RESTART_CHAIN_ROTATE -> {
                                        fxSettings?.let { fs -> handleProxyFirefoxStuckRecovery("fx_stuck_rotate", fs) }
                                    }
                                    is FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE -> {
                                        LogRepository.w("FirefoxStuck", "Proxy Firefox multi-probe failed >= 10m; showing soft notice without disconnecting")
                                        emitUserNotice(context.getString(R.string.fx_stuck_failed))
                                    }
                                    is FirefoxStuckAction.STOP_PERMANENT -> {
                                        val reason = (stuckRes as FirefoxStuckAction.STOP_PERMANENT).reason
                                        stateMutex.withLock {
                                            handleProxyStopLocked(DropReason.CORE_EXITED, reason, SuggestedFixAction.NONE)
                                        }
                                    }
                                    else -> Unit
                                }
                                null
                            } else {
                                diagnostics.verifyMonitorConnectivity(socksPort, auth, probeTimeoutMs).getOrNull()
                            }
                            val curState = _status.value.state
                            if (curState == VpnState.CONNECTED || curState == VpnState.DEGRADED) {
                                _status.update { st ->
                                    val nextState = when {
                                        fxSettings != null -> st.state
                                        ping != null -> VpnState.CONNECTED
                                        else -> VpnState.DEGRADED
                                    }
                                    st.copy(
                                        state = nextState,
                                        pingMs = ping,
                                        tunnelValidationNote = if (nextState == VpnState.CONNECTED) null else st.tunnelValidationNote
                                    )
                                }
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
        suggestedFix: SuggestedFixAction,
        keepFirefoxStuckCount: Boolean = false,
        keepForegroundService: Boolean = false
    ): Unit = withContext(NonCancellable) {
        firefoxProxyNetObserver?.stop()
        firefoxProxyNetObserver = null
        fxProxyNetRecoveryJob?.cancel()
        fxProxyNetRecoveryJob = null
        fxcoreProxyExpiryJob?.cancel()
        fxcoreProxyExpiryJob = null
        proxyMonitorJob?.cancel()
        proxyMonitorJob = null
        if (!keepForegroundService) {
            NovaProxyForegroundService.stop(context)
        }
        val wasFx = proxyIsFirefoxSession
        proxyIsFirefoxSession = false
        proxyAetherUpstreamPort = null
        if (!keepFirefoxStuckCount) {
            firefoxStuckDetector.resetAll()
            proxyFirefoxSettings = null
        }
        proxyProcessManager.stopAll()
        if (wasFx) {
            runCatching {
                Fx.session?.usage()?.let { FxUsage.syncCoreUsage(context, it) }
            }
            runCatching { Fx.clearSessionAndRelease() }
        }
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
                isFirefoxSession = false,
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
                sessionProxyPass = null,
                tunnelSocksPort = 0,
                tunnelSocksUsesAuth = false
            )
        }
        if (keepForegroundService) {
            clearFixedRelayUpstream()
        } else {
            stopFixedRelay()
        }
        notifySystemSurfaces()
    }

    internal fun updateRuntimeStatus(transform: (VpnRuntimeStatus) -> VpnRuntimeStatus) {
        val before = _status.value
        val after = transform(before)
        if (after == before) return
        _status.value = after
        if ((after.exitIp != null && after.exitIp != before.exitIp) ||
            (after.pingMs != null && after.pingMs != before.pingMs)
        ) {
            _telemetryUpdatedAtMs.value = System.currentTimeMillis()
        }
        if ((before.state == VpnState.CONNECTING || before.state == VpnState.VALIDATING) &&
            (after.state == VpnState.CONNECTED || after.state == VpnState.DEGRADED)
        ) {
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
            after.isFirefoxSession != before.isFirefoxSession ||
            after.exitIp != before.exitIp
        val now = System.currentTimeMillis()
        if (stateChanged || now - lastSurfaceNotifyMs >= 2_000L) {
            lastSurfaceNotifyMs = now
            notifySystemSurfaces()
        }
    }

    internal fun updateSmartProbeStatus(label: String?) {
        _status.update { it.copy(smartProbeStatus = label) }
    }

    internal fun pushSpeedSample(downBps: Long, upBps: Long) {
        _speedHistory.update { existing ->
            (existing + (downBps to upBps)).takeLast(30)
        }
    }

    fun checkAutoConnectRules() {
        scope.launch {
            evaluateAndMaybeAutoConnectWifi(capsOverride = null)
        }
    }

    suspend fun evaluateAndMaybeAutoConnectWifi(capsOverride: NetworkCapabilities? = null): AutoConnectDecision {
        val settings = settingsRepo.getSettings()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val transport = ConnectivityHelper.resolveTransportState(cm, capsOverride)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.NETWORK_CHANGE,
            settings = settings.autoConnect,
            vpnState = _status.value.state,
            hasValidatedWifi = transport.hasValidatedWifi,
            hasValidatedCellular = transport.hasValidatedCellular,
            userStoppedAtMs = userStoppedAtMs,
            nowMs = System.currentTimeMillis(),
            hasVpnPermission = !needsVpnPermission(settings),
            isProxyOnly = settings.vpnMode == VpnMode.PROXY_ONLY,
            hasValidatedNonVpnNetwork = transport.hasValidatedAnyNonVpn
        )
        LogRepository.i(
            "AutoConnect",
            "trigger=NETWORK_CHANGE matchedRule=${decision.matchedRule ?: "none"} skipReason=${decision.skipReason} detail=${decision.reasonDetail} | ${decision.logMessage}"
        )
        AutoConnectCoordinator.recordEvaluation(context, decision)
        if (decision.shouldConnect) {
            try {
                connectInternal(false)
                AutoConnectCoordinator.recordAutoConnect(
                    context = context,
                    rule = decision.matchedRule ?: "network",
                    detail = decision.reasonDetail
                )
            } catch (t: Throwable) {
                LogRepository.w("AutoConnect", "[NETWORK_CHANGE] Could not start VPN from background: ${t.message}")
            }
        }
        return decision
    }

    suspend fun evaluateAndMaybeAutoConnectAppLaunch(
        foregroundPackage: String?,
        suppressDuplicateSkipLog: Boolean = false
    ): AutoConnectDecision {
        val settings = settingsRepo.getSettings()
        val hasUsageAccess = AutoConnectCoordinator.hasUsageAccess(context)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.APP_LAUNCH,
            settings = settings.autoConnect,
            vpnState = _status.value.state,
            userStoppedAtMs = userStoppedAtMs,
            nowMs = System.currentTimeMillis(),
            hasVpnPermission = !needsVpnPermission(settings),
            isProxyOnly = settings.vpnMode == VpnMode.PROXY_ONLY,
            hasUsageAccess = hasUsageAccess,
            foregroundPackage = foregroundPackage
        )
        if (!suppressDuplicateSkipLog || decision.shouldConnect) {
            LogRepository.i(
                "AutoConnect",
                "trigger=APP_LAUNCH matchedRule=${decision.matchedRule ?: "none"} skipReason=${decision.skipReason} detail=${decision.reasonDetail} | ${decision.logMessage}"
            )
            AutoConnectCoordinator.recordEvaluation(context, decision)
        }
        if (decision.shouldConnect) {
            try {
                connectInternal(false)
                AutoConnectCoordinator.recordAutoConnect(
                    context = context,
                    rule = decision.matchedRule ?: "app_launch",
                    detail = decision.reasonDetail
                )
            } catch (t: Throwable) {
                LogRepository.w("AutoConnect", "[APP_LAUNCH] Could not start VPN for $foregroundPackage: ${t.message}")
            }
        }
        return decision
    }

    suspend fun evaluateAutoConnectPreview(draftSettings: app.novavpn.domain.model.AutoConnectSettings): AutoConnectDecision {
        val appSettings = settingsRepo.getSettings()
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val transport = ConnectivityHelper.resolveTransportState(cm)
        val hasUsageAccess = AutoConnectCoordinator.hasUsageAccess(context)
        val decision = AutoConnectDecider.evaluate(
            trigger = AutoConnectTrigger.MANUAL_CHECK,
            settings = draftSettings,
            vpnState = _status.value.state,
            hasValidatedWifi = transport.hasValidatedWifi,
            hasValidatedCellular = transport.hasValidatedCellular,
            userStoppedAtMs = userStoppedAtMs,
            nowMs = System.currentTimeMillis(),
            hasVpnPermission = !needsVpnPermission(appSettings),
            isProxyOnly = appSettings.vpnMode == VpnMode.PROXY_ONLY,
            hasUsageAccess = hasUsageAccess,
            foregroundPackage = null,
            hasValidatedNonVpnNetwork = transport.hasValidatedAnyNonVpn
        )
        LogRepository.i(
            "AutoConnect",
            "trigger=MANUAL_CHECK matchedRule=${decision.matchedRule ?: "none"} skipReason=${decision.skipReason} detail=${decision.reasonDetail} | ${decision.logMessage}"
        )
        AutoConnectCoordinator.recordEvaluation(context, decision)
        return decision
    }

    private fun sendServiceAction(
        action: String,
        useFreshScan: Boolean = false,
        forceFreshTun: Boolean = false,
        isFirefoxSession: Boolean = false,
        firefoxSettings: FirefoxSettings? = null,
        stopSource: app.novavpn.domain.model.StopSource? = null
    ) {
        val intent = Intent(context, NovaVpnService::class.java).apply {
            this.action = action
            putExtra(NovaVpnService.EXTRA_FRESH_SCAN, useFreshScan)
            putExtra(NovaVpnService.EXTRA_FORCE_FRESH_TUN, forceFreshTun)
            putExtra(NovaVpnService.EXTRA_FIREFOX_SESSION, isFirefoxSession)
            if (isFirefoxSession && firefoxSettings != null) {
                putExtra(NovaVpnService.EXTRA_FIREFOX_SETTINGS_JSON, fxJson.encodeToString(firefoxSettings))
            }
            if (stopSource != null) {
                putExtra(NovaVpnService.EXTRA_STOP_SOURCE, stopSource.name)
            }
        }
        if (action == NovaVpnService.ACTION_STOP) {
            runCatching {
                context.startService(intent)
            }.onFailure {
                runCatching { ContextCompat.startForegroundService(context, intent) }
            }
        } else {
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private fun secondsSinceLastProxyFirefoxChainRestart(): Long {
        val last = lastProxyFirefoxChainRestartElapsedMs
        if (last <= 0L) return Long.MAX_VALUE / 1000L
        return ((SystemClock.elapsedRealtime() - last).coerceAtLeast(0L)) / 1000L
    }

    private fun attachProxyFirefoxSessionListeners(fxSettings: FirefoxSettings?) {
        val sess = Fx.session ?: return
        sess.onProxyOffAgain = {
            if (proxyIsFirefoxSession && !proxyUserCancelled && fxSettings != null) {
                LogRepository.w("FirefoxNet", "Proxy fxcore logged 'connection attempts ended; the proxy is off again' -> restarting only fxcore")
                scope.launch {
                    restartFxcoreOnlyProxy(trigger = "proxy_off_again_log", fxSettings = fxSettings)
                }
            }
        }
        sess.on502Burst = {
            if (proxyIsFirefoxSession && !proxyUserCancelled && fxSettings != null) {
                if (sess.hasConnectionTestPassed) {
                    LogRepository.d("FirefoxNet", "Proxy ignoring 502_burst because connection test is passing")
                } else {
                    val now = SystemClock.elapsedRealtime()
                    val allowed = synchronized(proxy502RestartTimestampsMs) {
                        while (proxy502RestartTimestampsMs.isNotEmpty() && now - proxy502RestartTimestampsMs.first() > 10 * 60_000L) {
                            proxy502RestartTimestampsMs.removeFirst()
                        }
                        val last = proxy502RestartTimestampsMs.lastOrNull() ?: 0L
                        if (proxy502RestartTimestampsMs.size >= 2 || (last > 0L && now - last < 2 * 60_000L)) {
                            false
                        } else {
                            proxy502RestartTimestampsMs.addLast(now)
                            true
                        }
                    }
                    if (!allowed) {
                        LogRepository.w("FirefoxNet", "Proxy 502_burst restart suppressed (cooldown 2m or max 2 per 10m)")
                    } else {
                        LogRepository.w("FirefoxNet", "Proxy fxcore 502_burst (>=10 in 30s, >=3 dests, connection test failed) -> restarting only fxcore")
                        scope.launch {
                            restartFxcoreOnlyProxy(trigger = "502_burst", fxSettings = fxSettings)
                        }
                    }
                }
            }
        }
        fxcoreProxyExpiryJob?.cancel()
        fxcoreProxyExpiryJob = scope.launch {
            delay(9 * 60_000L)
            if (!isActive || proxyUserCancelled || !proxyIsFirefoxSession) return@launch
            val expiryMs = System.currentTimeMillis() + 60_000L
            val expiryTimeStr = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(expiryMs))
            LogRepository.i(
                "FirefoxNet",
                "Mozilla proxy_pass approaching ~10m expiry (expires ~$expiryTimeStr); no re-auth endpoint exposed, monitoring for 502 Bad Gateway bursts"
            )
        }
    }

    private suspend fun restartFxcoreOnlyProxy(
        trigger: String,
        fxSettings: FirefoxSettings
    ) {
        if (!proxyIsFirefoxSession || proxyUserCancelled) return
        fxcoreProxyRecoveryMutex.withLock {
            if (!proxyIsFirefoxSession || proxyUserCancelled) return
            val listenPort = _status.value.socksPort
            if (listenPort !in 1..65535) {
                LogRepository.w("FirefoxNet", "Proxy restartFxcoreOnly[$trigger]: invalid socksPort=$listenPort")
                return
            }
            val latestSettings = settingsRepo.getSettings()
            val bindHost = if (latestSettings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
            val probeHost = if (bindHost == "0.0.0.0") "127.0.0.1" else bindHost
            val upstreamPort = if (fxSettings.viaAether) {
                proxyAetherUpstreamPort ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
            } else null
            if (fxSettings.viaAether && upstreamPort == null) {
                val secsSince = secondsSinceLastProxyFirefoxChainRestart()
                if (FirefoxRecoveryDecision.decide(false, false, secsSince) == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                    lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                    restartFirefoxProxySession(fxSettings)
                }
                return
            }
            val upstreamStr = upstreamPort?.let { "127.0.0.1:$it" }
            val backoffsMs = longArrayOf(3_000L, 6_000L, 12_000L)

            for (attempt in 0..backoffsMs.size) {
                if (proxyUserCancelled) return
                LogRepository.i(
                    "FirefoxNet",
                    "Proxy restartFxcoreOnly[$trigger]: stopping/starting ONLY libfxcore.so (attempt=${attempt + 1}, listen=$bindHost:$listenPort, upstream=$upstreamStr)"
                )
                proxyProcessManager.stopExternalHandleOnly()
                Fx.waitUntilPortFree(bindHost, listenPort, 3_000L)
                if (proxyUserCancelled) return

                val newFx = FirefoxCore(context) { code ->
                    proxyProcessManager.notifyExternalUnexpectedExit(code, "libfxcore.so")
                }
                newFx.start(
                    fxSettings = fxSettings,
                    off = false,
                    upstream = upstreamStr,
                    listenAddress = "$bindHost:$listenPort"
                )
                Fx.registerSession(newFx)
                proxyProcessManager.attachExternalHandle(newFx)
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val online = cm != null && ConnectivityHelper.isPhysicalValidatedAndNotSuspended(cm)
                newFx.sendControl(if (online) "NET 1" else "NET 0")

                if (newFx.awaitApi(15_000L)) {
                    val waitStart = SystemClock.elapsedRealtime()
                    var readyToServe = false
                    while (SystemClock.elapsedRealtime() - waitStart < 20_000L) {
                        if (proxyUserCancelled) return
                        if (!newFx.alive || newFx.proxyOffAgainDetected) break
                        val snap = runCatching { newFx.statusSnapshot() }.getOrNull()
                        if (snap != null && FirefoxCore.fatalStatusMessage(context, snap) != null) break
                        if (snap?.isReadyForConnect == true && CoreProcessManager.isTcpPortAccepting(probeHost, listenPort)) {
                            readyToServe = true
                            break
                        }
                        delay(250L)
                    }
                    if (readyToServe && newFx.alive && !newFx.proxyOffAgainDetected) {
                        firefoxStuckDetector.onSessionReady()
                        attachProxyFirefoxSessionListeners(fxSettings)
                        _status.update { it.copy(state = VpnState.CONNECTED, tunnelValidationNote = null) }
                        LogRepository.i(
                            "FirefoxNet",
                            "Proxy restartFxcoreOnly[$trigger] connected via /status+SOCKS (keepAether=true)"
                        )
                        return
                    }
                }
                if (attempt < backoffsMs.size) {
                    val backoffMs = backoffsMs[attempt]
                    LogRepository.w(
                        "FirefoxNet",
                        "Proxy restartFxcoreOnly[$trigger]: fxcore not ready / proxy off again -> waiting ${backoffMs / 1000}s"
                    )
                    delay(backoffMs)
                }
            }

            val aetherAlive = if (upstreamPort != null) {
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
            val secsSince = secondsSinceLastProxyFirefoxChainRestart()
            val action = FirefoxRecoveryDecision.decide(
                aetherAlive = aetherAlive,
                fxcoreOk = false,
                secondsSinceLastRestart = secsSince
            )
            LogRepository.w(
                "FirefoxNet",
                "Proxy restartFxcoreOnly[$trigger] exhausted retries (aetherAlive=$aetherAlive, secsSinceChainRestart=$secsSince) -> decision=$action"
            )
            if (action == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                restartFirefoxProxySession(fxSettings)
            }
        }
    }

    private suspend fun handleProxyFirefoxStuckRecovery(
        trigger: String,
        fxSettings: FirefoxSettings
    ) {
        val aetherPort = proxyAetherUpstreamPort
            ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
        if (aetherPort != null) {
            LogRepository.i(
                "FirefoxNet",
                "Proxy handleFirefoxStuckRecovery[$trigger]: polling Aether SOCKS port=$aetherPort up to 15s (vpn.mozilla.org:443)"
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
                LogRepository.i("FirefoxNet", "Proxy handleFirefoxStuckRecovery[$trigger]: Aether alive -> restarting ONLY fxcore")
                restartFxcoreOnlyProxy(trigger = trigger, fxSettings = fxSettings)
                return
            }
        }
        val secsSince = secondsSinceLastProxyFirefoxChainRestart()
        val action = FirefoxRecoveryDecision.decide(
            aetherAlive = false,
            fxcoreOk = false,
            secondsSinceLastRestart = secsSince
        )
        LogRepository.w(
            "FirefoxNet",
            "Proxy handleFirefoxStuckRecovery[$trigger]: full chain check (secsSince=$secsSince) -> decision=$action"
        )
        if (action == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
            lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
            restartFirefoxProxySession(fxSettings)
        } else if (aetherPort == null && trigger != "fx_stuck_rotate") {
            restartFxcoreOnlyProxy(trigger = trigger, fxSettings = fxSettings)
        }
    }

    private fun handleProxyFirefoxPhysicalNetworkChanged(fxSettings: FirefoxSettings) {
        fxProxyNetRecoveryJob?.cancel()
        fxProxyNetRecoveryJob = scope.launch {
            if (fxSettings.viaAether) {
                val aetherPort = proxyAetherUpstreamPort
                    ?: FirefoxCore.parseUpstreamPort(Fx.session?.upstreamAddress)
                LogRepository.i(
                    "FirefoxNet",
                    "Proxy viaAether network change: polling Aether SOCKS port=$aetherPort up to 15s (6s SOCKS5 CONNECT to vpn.mozilla.org:443)"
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
                } else false

                if (proxyUserCancelled || !proxyIsFirefoxSession) return@launch

                if (aetherAlive) {
                    LogRepository.i("FirefoxNet", "Proxy viaAether network change: Aether SOCKS5 probe succeeded; keeping existing Aether")
                    Fx.session?.resetConnectionTestSignal()
                    runCatching { Fx.session?.reconnect() }
                    val latestSettings = settingsRepo.getSettings()
                    val probeHost = if (latestSettings.shareProxyOnLan) "127.0.0.1" else "127.0.0.1"
                    val fxSocksPort = _status.value.socksPort
                    var fxcoreOk = false
                    val deadline = SystemClock.elapsedRealtime() + 20_000L
                    while (SystemClock.elapsedRealtime() < deadline && isActive) {
                        if (proxyUserCancelled) return@launch
                        val curFx = Fx.session
                        if (curFx == null || !curFx.alive || curFx.proxyOffAgainDetected) break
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
                    val secsSince = secondsSinceLastProxyFirefoxChainRestart()
                    val decision = FirefoxRecoveryDecision.decide(true, fxcoreOk, secsSince)
                    LogRepository.i("FirefoxNet", "Proxy viaAether network change decision=$decision (fxcoreOk=$fxcoreOk, secsSince=$secsSince)")
                    when (decision) {
                        FirefoxRecoveryAction.NONE -> Unit
                        FirefoxRecoveryAction.RESTART_FXCORE_ONLY -> {
                            restartFxcoreOnlyProxy(trigger = "proxy_viaAether_net_change", fxSettings = fxSettings)
                        }
                        FirefoxRecoveryAction.FULL_CHAIN_RESTART -> {
                            lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                            restartFirefoxProxySession(fxSettings)
                        }
                    }
                } else {
                    val secsSince = secondsSinceLastProxyFirefoxChainRestart()
                    val decision = FirefoxRecoveryDecision.decide(false, false, secsSince)
                    LogRepository.w("FirefoxNet", "Proxy viaAether network change: Aether unresponsive after 15s -> decision=$decision")
                    if (decision == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                        lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                        restartFirefoxProxySession(fxSettings)
                    }
                }
            } else {
                val reconnected = runCatching {
                    Fx.session?.reconnect()?.ok == true || Fx.session?.retryProxy()?.ok == true
                }.getOrDefault(false)
                if (reconnected) {
                    LogRepository.i("FirefoxNet", "Proxy Firefox Direct soft reconnect succeeded after network change")
                    return@launch
                }
                val secsSince = secondsSinceLastProxyFirefoxChainRestart()
                val decision = FirefoxRecoveryDecision.decide(false, false, secsSince)
                LogRepository.i("FirefoxNet", "Proxy fxcore reconnect failed -> decision=$decision")
                if (decision == FirefoxRecoveryAction.FULL_CHAIN_RESTART) {
                    lastProxyFirefoxChainRestartElapsedMs = SystemClock.elapsedRealtime()
                    restartFirefoxProxySession(fxSettings)
                }
            }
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
            NovaWidgetUpdater.updateAll(context)
        }
    }

    companion object {
        fun decideToggleAction(state: VpnState): ToggleAction = when (state) {
            VpnState.DISCONNECTED,
            VpnState.ERROR -> ToggleAction.CONNECT
            VpnState.CONNECTED,
            VpnState.DEGRADED,
            VpnState.PAUSED,
            VpnState.CONNECTING,
            VpnState.VALIDATING,
            VpnState.RECONNECTING,
            VpnState.RECOVERING,
            VpnState.DISCONNECTING -> ToggleAction.DISCONNECT
        }
    }
}
