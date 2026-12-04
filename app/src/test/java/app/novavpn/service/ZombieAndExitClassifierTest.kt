package app.novavpn.service

import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.reconnect.ReconnectActionType
import app.novavpn.core.reconnect.ReconnectMachineState
import app.novavpn.core.reconnect.ReconnectStateMachine
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ZombieAndExitClassifierTest {

    @Test
    fun `ExitReasonClassifier distinguishes SIGKILL SIGTERM CRASH VPN_REVOKED NETWORK_LOST and USER_STOP`() {
        val sigkill = ExitReasonClassifier.classify(exitCode = 137, intentionalStop = false, processName = "libaether.so")
        assertEquals(ClassifiedExitCategory.SYSTEM_KILLED, sigkill.category)
        assertEquals("SIGKILL", sigkill.signalName)
        assertTrue(sigkill.summary.contains("137"))

        val sigtermUnintended = ExitReasonClassifier.classify(exitCode = 143, intentionalStop = false, processName = "libaether.so")
        assertEquals(ClassifiedExitCategory.SYSTEM_KILLED, sigtermUnintended.category)
        assertEquals("SIGTERM", sigtermUnintended.signalName)

        val crash = ExitReasonClassifier.classify(exitCode = 139, intentionalStop = false, processName = "libaether.so")
        assertEquals(ClassifiedExitCategory.CRASH, crash.category)
        assertEquals("SIGSEGV", crash.signalName)

        val revoked = ExitReasonClassifier.classify(
            exitCode = 143,
            intentionalStop = false,
            permissionRevoked = true,
            processName = "vpn"
        )
        assertEquals(ClassifiedExitCategory.VPN_REVOKED, revoked.category)

        val netLost = ExitReasonClassifier.classify(
            exitCode = null,
            intentionalStop = false,
            networkLost = true,
            processName = "libaether.so"
        )
        assertEquals(ClassifiedExitCategory.NETWORK_LOST, netLost.category)

        val userStop = ExitReasonClassifier.classify(
            exitCode = 143,
            intentionalStop = true,
            processName = "libaether.so"
        )
        assertEquals(ClassifiedExitCategory.USER_STOP, userStop.category)
    }

    @Test
    fun `TunnelConsistencyEvaluator flags dead core or missing tun while avoiding false teardown during active recovery`() {
        // Healthy connected session
        assertEquals(
            TunnelConsistencyAction.NO_OP,
            TunnelConsistencyEvaluator.evaluate(
                state = VpnState.CONNECTED,
                isUserStopping = false,
                isPaused = false,
                coreDeadDurationMs = 0L,
                tunEngineRunning = true,
                hasTunInterface = true,
                isRecoveryLadderActive = false
            )
        )

        // Core dead beyond grace window without active recovery -> zombie teardown with notice
        assertEquals(
            TunnelConsistencyAction.TEARDOWN_WITH_NOTICE,
            TunnelConsistencyEvaluator.evaluate(
                state = VpnState.CONNECTED,
                isUserStopping = false,
                isPaused = false,
                coreDeadDurationMs = 9_500L,
                tunEngineRunning = true,
                hasTunInterface = true,
                isRecoveryLadderActive = false
            )
        )

        // Missing TUN or stopped engine while CONNECTED and no ladder -> teardown with notice
        assertEquals(
            TunnelConsistencyAction.TEARDOWN_WITH_NOTICE,
            TunnelConsistencyEvaluator.evaluate(
                state = VpnState.CONNECTED,
                isUserStopping = false,
                isPaused = false,
                coreDeadDurationMs = 0L,
                tunEngineRunning = false,
                hasTunInterface = false,
                isRecoveryLadderActive = false
            )
        )

        // Actively recovering -> ensure recovering notification instead of aborting ladder
        assertEquals(
            TunnelConsistencyAction.ENSURE_RECOVERING_NOTIFICATION,
            TunnelConsistencyEvaluator.evaluate(
                state = VpnState.RECOVERING,
                isUserStopping = false,
                isPaused = false,
                coreDeadDurationMs = 2_000L,
                tunEngineRunning = false,
                hasTunInterface = true,
                isRecoveryLadderActive = true
            )
        )
    }

    @Test
    fun `exhausted recovery ladder triggers STOP_FAILED and full teardown with no zombie state`() = runBlocking {
        val sm = ReconnectStateMachine(ReconnectMachineState(maxAttempts = 2))
        val d1 = sm.onCoreDied()
        val d2 = sm.onCoreDied()
        val d3 = sm.onCoreDied()
        assertEquals(ReconnectActionType.RECONNECT_WITH_DELAY, d1.action)
        assertEquals(ReconnectActionType.RECONNECT_WITH_DELAY, d2.action)
        assertEquals(ReconnectActionType.STOP_FAILED, d3.action)

        var serviceStopped = false
        val coordinator = TunnelLifecycleCoordinator(
            ops = object : TunnelLifecycleCoordinator.Ops {
                override suspend fun onConnecting() = Unit
                override suspend fun startCoreAndProbe(
                    useFreshScan: Boolean,
                    isUserStopping: () -> Boolean
                ) = TunnelLifecycleCoordinator.CoreStepResult.Ready(RouteChain.AETHER, 24808, null, null, 30)
                override suspend fun hasTunOpen() = true
                override suspend fun openAndStartTun(
                    socksPort: Int,
                    auth: SessionProxyAuth?,
                    preferenceOverride: TunEnginePreference?
                ) = TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)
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
                ) {
                    serviceStopped = stopService
                }
            }
        )

        coordinator.start(useFreshScan = false)
        assertEquals(VpnState.CONNECTED, coordinator.state)

        // Mimic exhausted recovery ladder calling full stop without leaving ERROR/CONNECTED zombie
        coordinator.stop(DropReason.CORE_EXITED, errorMessage = null, stopService = true)
        assertEquals(VpnState.DISCONNECTED, coordinator.state)
        assertTrue(serviceStopped)
    }
}
