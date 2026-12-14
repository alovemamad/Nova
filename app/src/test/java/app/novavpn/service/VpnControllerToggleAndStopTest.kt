package app.novavpn.service

import app.novavpn.core.SessionProxyAuth
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnControllerToggleAndStopTest {

    @Test
    fun `decideToggleAction maps active and busy states to DISCONNECT and idle or error to CONNECT`() {
        assertEquals(ToggleAction.CONNECT, VpnController.decideToggleAction(VpnState.DISCONNECTED))
        assertEquals(ToggleAction.CONNECT, VpnController.decideToggleAction(VpnState.ERROR))

        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.CONNECTED))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.DEGRADED))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.PAUSED))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.CONNECTING))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.VALIDATING))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.RECONNECTING))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.RECOVERING))
        assertEquals(ToggleAction.DISCONNECT, VpnController.decideToggleAction(VpnState.DISCONNECTING))
    }

    @Test
    fun `stop start stop cycle with sing-box hanging stop stays bounded and returns to DISCONNECTED`() = runBlocking {
        var coreStarts = 0
        var tunOpen = false
        var stopAllCalls = 0
        var lastStoppedReason: DropReason? = null

        val coordinator = TunnelLifecycleCoordinator(
            ops = object : TunnelLifecycleCoordinator.Ops {
                override suspend fun onConnecting() = Unit

                override suspend fun startCoreAndProbe(
                    useFreshScan: Boolean,
                    isUserStopping: () -> Boolean
                ): TunnelLifecycleCoordinator.CoreStepResult {
                    coreStarts++
                    return TunnelLifecycleCoordinator.CoreStepResult.Ready(
                        route = RouteChain.AETHER,
                        socksPort = 24808,
                        httpPort = 24809,
                        auth = null,
                        pingMs = 45
                    )
                }

                override suspend fun hasTunOpen(): Boolean = tunOpen

                override suspend fun openAndStartTun(
                    socksPort: Int,
                    auth: SessionProxyAuth?,
                    preferenceOverride: TunEnginePreference?
                ): TunnelLifecycleCoordinator.TunStepResult {
                    tunOpen = true
                    return TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)
                }

                override suspend fun stopTunOnly(closeTunFd: Boolean) {
                    if (closeTunFd) tunOpen = false
                }

                override suspend fun stopAllCoreAndTun() {
                    stopAllCalls++
                    // Simulate a wedged/hanging sing-box teardown that takes longer than coordinator's bound
                    delay(3_200L)
                    tunOpen = false
                }

                override suspend fun onConnected(
                    route: RouteChain,
                    tunEngine: TunEngineType,
                    socksPort: Int,
                    httpPort: Int?,
                    auth: SessionProxyAuth?,
                    pingMs: Int?,
                    resumed: Boolean
                ) = Unit

                override suspend fun onPaused() = Unit

                override suspend fun onStopped(
                    reason: DropReason,
                    errorMessage: String?,
                    suggestedFix: SuggestedFixAction,
                    stopService: Boolean
                ) {
                    lastStoppedReason = reason
                }
            }
        )

        // 1. Start (sing-box) -> CONNECTED
        coordinator.start(useFreshScan = false)
        assertEquals(VpnState.CONNECTED, coordinator.state)
        assertEquals(1, coreStarts)

        // 2. Stop with slow/hanging teardown must stay bounded and finish as DISCONNECTED
        withTimeout(4_500L) {
            coordinator.stop(DropReason.USER_DISCONNECTED, errorMessage = null, stopService = true)
        }
        assertEquals(VpnState.DISCONNECTED, coordinator.state)
        assertTrue(coordinator.isUserStopping)
        assertEquals(DropReason.USER_DISCONNECTED, lastStoppedReason)

        // 3. Re-start cleanly after previous sing-box stop -> CONNECTED
        coordinator.start(useFreshScan = false)
        assertEquals(VpnState.CONNECTED, coordinator.state)
        assertEquals(2, coreStarts)

        // 4. Stop a second time -> DISCONNECTED
        withTimeout(4_500L) {
            coordinator.stop(DropReason.USER_DISCONNECTED, errorMessage = null, stopService = true)
        }
        assertEquals(VpnState.DISCONNECTED, coordinator.state)
        assertTrue(stopAllCalls >= 2)
    }

    @Test
    fun `requestStop mid-connect aborts transition and classifies exit 143 as USER_STOP`() = runBlocking {
        val startedGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        lateinit var coordinator: TunnelLifecycleCoordinator
        coordinator = TunnelLifecycleCoordinator(
            ops = object : TunnelLifecycleCoordinator.Ops {
                override suspend fun onConnecting() = Unit
                override suspend fun startCoreAndProbe(
                    useFreshScan: Boolean,
                    isUserStopping: () -> Boolean
                ): TunnelLifecycleCoordinator.CoreStepResult {
                    startedGate.complete(Unit)
                    delay(200L)
                    return TunnelLifecycleCoordinator.CoreStepResult.Ready(
                        route = RouteChain.AETHER,
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        pingMs = 30
                    )
                }

                override suspend fun hasTunOpen(): Boolean = false
                override suspend fun openAndStartTun(
                    socksPort: Int,
                    auth: SessionProxyAuth?,
                    preferenceOverride: TunEnginePreference?
                ): TunnelLifecycleCoordinator.TunStepResult =
                    TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)

                override suspend fun stopTunOnly(closeTunFd: Boolean) = Unit
                override suspend fun stopAllCoreAndTun() = Unit
                override suspend fun onConnected(
                    route: RouteChain,
                    tunEngine: TunEngineType,
                    socksPort: Int,
                    httpPort: Int?,
                    auth: SessionProxyAuth?,
                    pingMs: Int?,
                    resumed: Boolean
                ) = Unit

                override suspend fun onPaused() = Unit
                override suspend fun onStopped(
                    reason: DropReason,
                    errorMessage: String?,
                    suggestedFix: SuggestedFixAction,
                    stopService: Boolean
                ) = Unit
            }
        )

        val connectJob = launch { coordinator.start(useFreshScan = false) }
        startedGate.await()
        coordinator.requestStop()
        coordinator.stop(DropReason.USER_DISCONNECTED, errorMessage = null, stopService = true)
        connectJob.join()

        assertEquals(VpnState.DISCONNECTED, coordinator.state)
        assertTrue(coordinator.isUserStopping)

        val exitClassification = ExitReasonClassifier.classify(
            exitCode = 143,
            intentionalStop = coordinator.isUserStopping,
            processName = "libaether.so"
        )
        assertEquals(ClassifiedExitCategory.USER_STOP, exitClassification.category)
        assertNotEquals(ClassifiedExitCategory.SYSTEM_KILLED, exitClassification.category)
        assertNotEquals(ClassifiedExitCategory.CRASH, exitClassification.category)
    }
}
