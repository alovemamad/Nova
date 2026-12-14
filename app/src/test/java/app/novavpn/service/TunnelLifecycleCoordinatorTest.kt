package app.novavpn.service

import app.novavpn.core.SessionProxyAuth
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelLifecycleCoordinatorTest {

    private class FakeOps : TunnelLifecycleCoordinator.Ops {
        var coreResult: TunnelLifecycleCoordinator.CoreStepResult =
            TunnelLifecycleCoordinator.CoreStepResult.Ready(
                route = RouteChain.AETHER,
                socksPort = 24808,
                httpPort = null,
                auth = null,
                pingMs = 42
            )
        var tunResult: TunnelLifecycleCoordinator.TunStepResult =
            TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)
        var tunOpen = false
        val stopTunCalls = mutableListOf<Boolean>()
        var stopAllCalls = 0
        var lastStoppedReason: DropReason? = null
        var lastErrorMessage: String? = null
        var lastConnectedResumed: Boolean? = null
        var pauseCalls = 0
        var delayCoreMs = 0L
        var startCoreCalls = 0
        var probeAlive = true

        override suspend fun onConnecting() {}

        override suspend fun startCoreAndProbe(
            useFreshScan: Boolean,
            isUserStopping: () -> Boolean
        ): TunnelLifecycleCoordinator.CoreStepResult {
            startCoreCalls++
            if (delayCoreMs > 0) delay(delayCoreMs)
            return coreResult
        }

        override suspend fun probeCoreAlive(socksPort: Int, auth: SessionProxyAuth?): Boolean = probeAlive

        override suspend fun hasTunOpen(): Boolean = tunOpen

        override suspend fun openAndStartTun(
            socksPort: Int,
            auth: SessionProxyAuth?,
            preferenceOverride: TunEnginePreference?
        ): TunnelLifecycleCoordinator.TunStepResult {
            if (tunResult is TunnelLifecycleCoordinator.TunStepResult.Ready) {
                tunOpen = true
            }
            return tunResult
        }

        override suspend fun stopTunOnly(closeTunFd: Boolean) {
            stopTunCalls.add(closeTunFd)
            if (closeTunFd) tunOpen = false
        }

        override suspend fun stopAllCoreAndTun() {
            stopAllCalls++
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
        ) {
            lastConnectedResumed = resumed
        }

        override suspend fun onPaused() {
            pauseCalls++
        }

        override suspend fun onStopped(
            reason: DropReason,
            errorMessage: String?,
            suggestedFix: SuggestedFixAction,
            stopService: Boolean
        ) {
            lastStoppedReason = reason
            lastErrorMessage = errorMessage
        }
    }

    @Test
    fun `failed start ends in ERROR and subsequent stop completes without deadlock`() = runBlocking {
        val ops = FakeOps().apply {
            coreResult = TunnelLifecycleCoordinator.CoreStepResult.Failed(
                reason = DropReason.MISSING_BINARY,
                errorMessage = "libaether.so missing",
                suggestedFix = SuggestedFixAction.RUN_DIAGNOSTICS
            )
        }
        val coordinator = TunnelLifecycleCoordinator(ops)

        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            assertEquals(VpnState.ERROR, coordinator.state)
            assertEquals(DropReason.MISSING_BINARY, ops.lastStoppedReason)
            assertEquals(1, ops.stopAllCalls)

            coordinator.stop(DropReason.USER_DISCONNECTED, null)
            assertEquals(VpnState.DISCONNECTED, coordinator.state)
            assertEquals(DropReason.USER_DISCONNECTED, ops.lastStoppedReason)
        }
    }

    @Test
    fun `stop during connecting cleanly transitions to DISCONNECTED without hanging`() = runBlocking {
        val ops = FakeOps().apply { delayCoreMs = 150L }
        val coordinator = TunnelLifecycleCoordinator(ops)

        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            assertEquals(VpnState.CONNECTED, coordinator.state)
            coordinator.stop(DropReason.USER_DISCONNECTED, null)
            assertEquals(VpnState.DISCONNECTED, coordinator.state)
            assertFalse(ops.tunOpen)
        }
    }

    @Test
    fun `pause closes TUN and resume restores CONNECTED or stops cleanly on TUN failure`() = runBlocking {
        val ops = FakeOps()
        val coordinator = TunnelLifecycleCoordinator(ops)

        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            assertTrue(ops.tunOpen)
            assertEquals(1, ops.startCoreCalls)

            coordinator.pause()
            assertEquals(VpnState.PAUSED, coordinator.state)
            assertFalse(ops.tunOpen)
            assertEquals(1, ops.pauseCalls)
            assertTrue(ops.stopTunCalls.last())

            coordinator.resume()
            assertEquals(VpnState.CONNECTED, coordinator.state)
            assertTrue(ops.tunOpen)
            assertEquals(true, ops.lastConnectedResumed)
            assertEquals(1, ops.startCoreCalls)

            // Now pause again and fail TUN on resume
            coordinator.pause()
            ops.tunResult = TunnelLifecycleCoordinator.TunStepResult.Failed(
                reason = DropReason.TUN_START_FAILED,
                errorMessage = "TUN failed",
                suggestedFix = SuggestedFixAction.SWITCH_TO_HEV_TUN
            )
            coordinator.resume()
            assertEquals(VpnState.ERROR, coordinator.state)
            assertEquals(DropReason.TUN_START_FAILED, ops.lastStoppedReason)
        }
    }

    @Test
    fun `resume falls back to full start when live core probe fails`() = runBlocking {
        val ops = FakeOps()
        val coordinator = TunnelLifecycleCoordinator(ops)

        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            assertEquals(1, ops.startCoreCalls)

            coordinator.pause()
            ops.probeAlive = false

            coordinator.resume()
            assertEquals(VpnState.CONNECTED, coordinator.state)
            assertEquals(2, ops.startCoreCalls)
            assertEquals(false, ops.lastConnectedResumed)
        }
    }

    @Test
    fun `reconnect with keepTunOpen retains existing TUN fd while restarting core`() = runBlocking {
        val ops = FakeOps()
        val coordinator = TunnelLifecycleCoordinator(ops)

        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            ops.stopTunCalls.clear()

            coordinator.reconnect(useFreshScan = true, keepTunOpen = true)
            assertEquals(listOf(false), ops.stopTunCalls)
            assertEquals(VpnState.CONNECTED, coordinator.state)
        }
    }

    @Test
    fun `start gates CONNECTED on VALIDATING and handles DEGRADED and Failed validation honestly`() = runBlocking {
        var validatingCalled = 0
        var degradedCalled = 0
        var validationResult: TunnelLifecycleCoordinator.TunnelValidationResult =
            TunnelLifecycleCoordinator.TunnelValidationResult.Degraded("DNS slow", pingMs = 240)

        val ops = object : TunnelLifecycleCoordinator.Ops {
            var tunOpen = false
            var stopAllCalls = 0
            override suspend fun onConnecting() {}
            override suspend fun onValidating(route: RouteChain, tunEngine: TunEngineType) {
                validatingCalled++
            }
            override suspend fun onDegraded(
                route: RouteChain,
                tunEngine: TunEngineType,
                reason: String,
                pingMs: Int?
            ) {
                degradedCalled++
            }
            override suspend fun startCoreAndProbe(
                useFreshScan: Boolean,
                isUserStopping: () -> Boolean
            ) = TunnelLifecycleCoordinator.CoreStepResult.Ready(RouteChain.AETHER, 24808, null, null, 45)
            override suspend fun hasTunOpen(): Boolean = tunOpen
            override suspend fun openAndStartTun(
                socksPort: Int,
                auth: SessionProxyAuth?,
                preferenceOverride: TunEnginePreference?
            ): TunnelLifecycleCoordinator.TunStepResult {
                tunOpen = true
                return TunnelLifecycleCoordinator.TunStepResult.Ready(TunEngineType.SING_BOX_LIBBOX)
            }
            override suspend fun validateConnectedTunnel(
                route: RouteChain,
                tunEngine: TunEngineType,
                socksPort: Int,
                auth: SessionProxyAuth?,
                isUserStopping: () -> Boolean
            ) = validationResult
            override suspend fun stopTunOnly(closeTunFd: Boolean) {
                if (closeTunFd) tunOpen = false
            }
            override suspend fun stopAllCoreAndTun() {
                stopAllCalls++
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
            ) {}
            override suspend fun onPaused() {}
            override suspend fun onStopped(
                reason: DropReason,
                errorMessage: String?,
                suggestedFix: SuggestedFixAction,
                stopService: Boolean
            ) {}
        }

        val coordinator = TunnelLifecycleCoordinator(ops)
        withTimeout(2_000L) {
            coordinator.start(useFreshScan = false)
            assertEquals(1, validatingCalled)
            assertEquals(1, degradedCalled)
            assertEquals(VpnState.DEGRADED, coordinator.state)

            validationResult = TunnelLifecycleCoordinator.TunnelValidationResult.Failed(
                DropReason.CORE_EXITED,
                "All validation probes failed"
            )
            coordinator.reconnect(useFreshScan = false, keepTunOpen = false)
            assertEquals(VpnState.ERROR, coordinator.state)
            assertTrue(ops.stopAllCalls >= 1)
        }
    }
}
