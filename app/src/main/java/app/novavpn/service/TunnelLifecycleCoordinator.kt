package app.novavpn.service

import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.runCatchingCancellable
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnState
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure coroutine coordinator owning `lifecycleMutex` for all VPN tunnel transitions.
 *
 * Invariant:
 * - Public entrypoints (`start`, `pause`, `resume`, `reconnect`, `restartTunOnly`, `stop`)
 *   acquire `lifecycleMutex` ONCE.
 * - Internal helpers (`*Locked`) NEVER acquire `lifecycleMutex`, eliminating re-entrant deadlocks.
 * - Cleanup runs under `withContext(NonCancellable)` so external cancellation cannot leave half-torn state.
 */
class TunnelLifecycleCoordinator(
    private val ops: Ops
) {
    interface Ops {
        suspend fun onConnecting()
        suspend fun onRecovering() {}
        suspend fun startCoreAndProbe(
            useFreshScan: Boolean,
            isUserStopping: () -> Boolean
        ): CoreStepResult

        suspend fun hasTunOpen(): Boolean
        suspend fun probeCoreAlive(socksPort: Int, auth: SessionProxyAuth?): Boolean = true
        suspend fun openAndStartTun(
            socksPort: Int,
            auth: SessionProxyAuth?,
            preferenceOverride: TunEnginePreference? = null
        ): TunStepResult

        suspend fun stopTunOnly(closeTunFd: Boolean)
        suspend fun stopAllCoreAndTun()
        suspend fun onConnected(
            route: RouteChain,
            tunEngine: TunEngineType,
            socksPort: Int,
            httpPort: Int?,
            auth: SessionProxyAuth?,
            pingMs: Int?,
            resumed: Boolean
        )
        suspend fun onPaused()
        suspend fun onStopped(
            reason: DropReason,
            errorMessage: String?,
            suggestedFix: SuggestedFixAction,
            stopService: Boolean
        )
    }

    sealed class CoreStepResult {
        data class Ready(
            val route: RouteChain,
            val socksPort: Int,
            val httpPort: Int?,
            val auth: SessionProxyAuth?,
            val pingMs: Int?
        ) : CoreStepResult()

        data class Failed(
            val reason: DropReason,
            val errorMessage: String,
            val suggestedFix: SuggestedFixAction
        ) : CoreStepResult()
    }

    sealed class TunStepResult {
        data class Ready(val engineType: TunEngineType) : TunStepResult()
        data class Failed(
            val reason: DropReason,
            val errorMessage: String,
            val suggestedFix: SuggestedFixAction
        ) : TunStepResult()
    }

    private val lifecycleMutex = Mutex()
    private val stopEpoch = AtomicLong(0L)

    @Volatile
    var isUserStopping: Boolean = false
        private set

    @Volatile
    var isPaused: Boolean = false
        private set

    @Volatile
    var state: VpnState = VpnState.DISCONNECTED
        private set

    @Volatile
    var activeSocksPort: Int = 24808
        private set

    @Volatile
    var activeAuth: SessionProxyAuth? = null
        private set

    @Volatile
    private var hasActiveCoreSession: Boolean = false

    @Volatile
    private var activeRoute: RouteChain = RouteChain.SMART_AUTO

    @Volatile
    private var activeHttpPort: Int? = null

    fun currentStopEpoch(): Long = stopEpoch.get()

    fun requestStop() {
        stopEpoch.incrementAndGet()
        isUserStopping = true
    }

    suspend fun enterRecovering(): Boolean = lifecycleMutex.withLock {
        if (isUserStopping || isPaused || state != VpnState.CONNECTED) return@withLock false
        state = VpnState.RECOVERING
        ops.onRecovering()
        true
    }

    suspend fun restoreConnectedAfterRecovery(engineType: TunEngineType, pingMs: Int? = null) = lifecycleMutex.withLock {
        if (isUserStopping || isPaused || !hasActiveCoreSession) return@withLock
        state = VpnState.CONNECTED
        ops.onConnected(
            route = activeRoute,
            tunEngine = engineType,
            socksPort = activeSocksPort,
            httpPort = activeHttpPort,
            auth = activeAuth,
            pingMs = pingMs,
            resumed = true
        )
    }

    suspend fun restartCoreOnly(useFreshScan: Boolean): CoreStepResult = lifecycleMutex.withLock {
        if (isUserStopping || isPaused) {
            return@withLock CoreStepResult.Failed(DropReason.USER_DISCONNECTED, "Stopped", SuggestedFixAction.NONE)
        }
        val coreRes = runCatchingCancellable {
            ops.startCoreAndProbe(useFreshScan) { isUserStopping }
        }.getOrElse {
            CoreStepResult.Failed(
                DropReason.CORE_EXITED,
                it.message ?: "Core failed to start",
                SuggestedFixAction.RUN_DIAGNOSTICS
            )
        }
        if (coreRes is CoreStepResult.Ready) {
            hasActiveCoreSession = true
            activeSocksPort = coreRes.socksPort
            activeHttpPort = coreRes.httpPort
            activeAuth = coreRes.auth
            activeRoute = coreRes.route
        }
        coreRes
    }

    suspend fun restartTunOnly(
        closeTunFd: Boolean = false,
        preferenceOverride: TunEnginePreference? = null,
        stopOnFailure: Boolean = false
    ): TunStepResult = lifecycleMutex.withLock {
        if (isUserStopping || isPaused || !hasActiveCoreSession) {
            return@withLock TunStepResult.Failed(
                DropReason.TUN_START_FAILED,
                "No active core session for TUN restart",
                SuggestedFixAction.SWITCH_TO_HEV_TUN
            )
        }
        runCatchingCancellable { ops.stopTunOnly(closeTunFd = closeTunFd) }
        val auth = activeAuth
        val tunRes = runCatchingCancellable {
            ops.openAndStartTun(activeSocksPort, auth, preferenceOverride)
        }.getOrElse {
            TunStepResult.Failed(
                DropReason.TUN_START_FAILED,
                it.message ?: "TUN restart failed",
                SuggestedFixAction.SWITCH_TO_HEV_TUN
            )
        }
        if (isUserStopping) {
            stopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE, stopService = true)
            return@withLock TunStepResult.Failed(DropReason.USER_DISCONNECTED, "Stopped by user", SuggestedFixAction.NONE)
        }
        when (tunRes) {
            is TunStepResult.Ready -> {
                state = VpnState.CONNECTED
                ops.onConnected(
                    route = activeRoute,
                    tunEngine = tunRes.engineType,
                    socksPort = activeSocksPort,
                    httpPort = activeHttpPort,
                    auth = auth,
                    pingMs = null,
                    resumed = true
                )
            }
            is TunStepResult.Failed -> {
                if (stopOnFailure) {
                    stopLocked(tunRes.reason, tunRes.errorMessage, tunRes.suggestedFix, stopService = true)
                }
            }
        }
        tunRes
    }

    suspend fun start(useFreshScan: Boolean, preCapturedEpoch: Long? = null) {
        val enqueueEpoch = preCapturedEpoch ?: stopEpoch.get()
        if (preCapturedEpoch != null && stopEpoch.get() != preCapturedEpoch) return
        lifecycleMutex.withLock {
            if (stopEpoch.get() != enqueueEpoch) return@withLock
            startLocked(useFreshScan = useFreshScan, keepExistingTun = false, enqueueEpoch = enqueueEpoch)
        }
    }

    suspend fun reconnect(
        useFreshScan: Boolean,
        keepTunOpen: Boolean,
        forceFreshStart: Boolean = false
    ) {
        val enqueueEpoch = stopEpoch.get()
        lifecycleMutex.withLock {
            if (stopEpoch.get() != enqueueEpoch || isUserStopping || (isPaused && !forceFreshStart)) return@withLock
            startLocked(useFreshScan = useFreshScan, keepExistingTun = keepTunOpen, enqueueEpoch = enqueueEpoch)
        }
    }

    suspend fun pause() = lifecycleMutex.withLock {
        if (isPaused || (state != VpnState.CONNECTED && state != VpnState.RECOVERING)) return@withLock
        isPaused = true
        state = VpnState.PAUSED
        withContext(NonCancellable) {
            runCatchingCancellable { ops.stopTunOnly(closeTunFd = true) }
            ops.onPaused()
        }
    }

    suspend fun resume() = lifecycleMutex.withLock {
        if (!isPaused || isUserStopping) return@withLock
        val enqueueEpoch = stopEpoch.get()
        if (!hasActiveCoreSession) {
            startLocked(useFreshScan = false, keepExistingTun = false, enqueueEpoch = enqueueEpoch)
            return@withLock
        }

        val auth = activeAuth
        val coreHealthy = runCatchingCancellable { ops.probeCoreAlive(activeSocksPort, auth) }
            .getOrDefault(false)
        if (!coreHealthy) {
            startLocked(useFreshScan = false, keepExistingTun = false, enqueueEpoch = enqueueEpoch)
            return@withLock
        }

        val tunRes = runCatchingCancellable { ops.openAndStartTun(activeSocksPort, auth) }
            .getOrElse { TunStepResult.Failed(DropReason.TUN_START_FAILED, it.message ?: "TUN resume failed", SuggestedFixAction.SWITCH_TO_HEV_TUN) }

        when (tunRes) {
            is TunStepResult.Ready -> {
                isPaused = false
                state = VpnState.CONNECTED
                ops.onConnected(
                    route = activeRoute,
                    tunEngine = tunRes.engineType,
                    socksPort = activeSocksPort,
                    httpPort = activeHttpPort,
                    auth = auth,
                    pingMs = null,
                    resumed = true
                )
            }
            is TunStepResult.Failed -> {
                stopLocked(tunRes.reason, tunRes.errorMessage, tunRes.suggestedFix, stopService = true)
            }
        }
    }

    suspend fun stop(
        reason: DropReason,
        errorMessage: String?,
        suggestedFix: SuggestedFixAction = SuggestedFixAction.NONE,
        stopService: Boolean = true
    ) {
        stopEpoch.incrementAndGet()
        isUserStopping = true
        var stopExecuted = false
        val completedWithinTimeout = withTimeoutOrNull(2_900L) {
            lifecycleMutex.withLock {
                stopExecuted = true
                stopLocked(reason, errorMessage, suggestedFix, stopService)
                true
            }
        } ?: false
        if (!completedWithinTimeout && !stopExecuted) {
            withContext(NonCancellable) {
                isUserStopping = true
                isPaused = false
                hasActiveCoreSession = false
                activeAuth = null
                state = if (errorMessage != null) VpnState.ERROR else VpnState.DISCONNECTED
                withTimeoutOrNull(1_200L) {
                    runCatchingCancellable { ops.stopAllCoreAndTun() }
                }
                ops.onStopped(reason, errorMessage, suggestedFix, stopService)
            }
        }
    }

    private suspend fun startLocked(
        useFreshScan: Boolean,
        keepExistingTun: Boolean,
        enqueueEpoch: Long = stopEpoch.get()
    ) {
        if (stopEpoch.get() != enqueueEpoch) {
            stopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE, stopService = true)
            return
        }
        isUserStopping = false
        isPaused = false
        state = VpnState.CONNECTING
        ops.onConnecting()

        if (!keepExistingTun) {
            runCatchingCancellable { ops.stopTunOnly(closeTunFd = true) }
        } else {
            // Keep the existing TUN fd open (blackholing traffic) while restarting only the TUN consumer + core
            runCatchingCancellable { ops.stopTunOnly(closeTunFd = false) }
        }

        val coreRes = runCatchingCancellable {
            ops.startCoreAndProbe(useFreshScan) { isUserStopping || stopEpoch.get() != enqueueEpoch }
        }.getOrElse {
            CoreStepResult.Failed(
                DropReason.CORE_EXITED,
                it.message ?: "Core failed to start",
                SuggestedFixAction.RUN_DIAGNOSTICS
            )
        }

        if (isUserStopping || stopEpoch.get() != enqueueEpoch) {
            stopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE, stopService = true)
            return
        }

        when (coreRes) {
            is CoreStepResult.Failed -> {
                stopLocked(coreRes.reason, coreRes.errorMessage, coreRes.suggestedFix, stopService = true)
            }
            is CoreStepResult.Ready -> {
                hasActiveCoreSession = true
                activeSocksPort = coreRes.socksPort
                activeHttpPort = coreRes.httpPort
                activeAuth = coreRes.auth
                activeRoute = coreRes.route

                val tunRes = runCatchingCancellable {
                    ops.openAndStartTun(coreRes.socksPort, coreRes.auth)
                }.getOrElse {
                    TunStepResult.Failed(
                        DropReason.TUN_START_FAILED,
                        it.message ?: "TUN engine failed",
                        SuggestedFixAction.SWITCH_TO_HEV_TUN
                    )
                }

                if (isUserStopping || stopEpoch.get() != enqueueEpoch) {
                    stopLocked(DropReason.USER_DISCONNECTED, null, SuggestedFixAction.NONE, stopService = true)
                    return
                }

                when (tunRes) {
                    is TunStepResult.Ready -> {
                        state = VpnState.CONNECTED
                        ops.onConnected(
                            route = coreRes.route,
                            tunEngine = tunRes.engineType,
                            socksPort = coreRes.socksPort,
                            httpPort = coreRes.httpPort,
                            auth = coreRes.auth,
                            pingMs = coreRes.pingMs,
                            resumed = false
                        )
                    }
                    is TunStepResult.Failed -> {
                        stopLocked(tunRes.reason, tunRes.errorMessage, tunRes.suggestedFix, stopService = true)
                    }
                }
            }
        }
    }

    private suspend fun stopLocked(
        reason: DropReason,
        errorMessage: String?,
        suggestedFix: SuggestedFixAction,
        stopService: Boolean
    ) = withContext(NonCancellable) {
        isUserStopping = true
        isPaused = false
        hasActiveCoreSession = false
        activeAuth = null
        state = if (errorMessage != null) VpnState.ERROR else VpnState.DISCONNECTED
        withTimeoutOrNull(2_700L) {
            runCatchingCancellable { ops.stopAllCoreAndTun() }
        }
        ops.onStopped(reason, errorMessage, suggestedFix, stopService)
    }
}
