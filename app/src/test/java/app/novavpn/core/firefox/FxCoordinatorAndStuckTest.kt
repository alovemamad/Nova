package app.novavpn.core.firefox

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class FxCoordinatorAndStuckTest {

    private class FakeHandle(
        var stopCount: Int = 0
    ) : ManagedFxApiHandle {
        override var alive: Boolean = true
        override val apiReady: Boolean = true
        override fun awaitApi(timeoutMs: Long): Boolean = true
        override fun stop(graceMs: Long) {
            stopCount++
            alive = false
        }
    }

    @Test
    fun `FxCoordinator transitions IDLE to MANAGEMENT to SESSION to IDLE and restarts on viaAether change`() = runBlocking {
        val coord = FxCoordinator<FakeHandle>()
        assertEquals(FxCoreState.IDLE, coord.state)

        val mgmt1 = FakeHandle()
        val res1 = coord.withApi(
            viaAether = true,
            startManagement = { mgmt1 },
            runBlock = { "ok1" }
        )
        assertEquals("ok1", res1)
        assertEquals(FxCoreState.MANAGEMENT, coord.state)
        assertEquals(0, mgmt1.stopCount)

        val mgmt2 = FakeHandle()
        val res2 = coord.withApi(
            viaAether = false,
            startManagement = { mgmt2 },
            runBlock = { "ok2" }
        )
        assertEquals("ok2", res2)
        assertEquals(1, mgmt1.stopCount)
        assertEquals(FxCoreState.MANAGEMENT, coord.state)

        coord.prepareForSession()
        assertEquals(1, mgmt2.stopCount)
        assertEquals(FxCoreState.SESSION, coord.state)

        val sess = FakeHandle()
        coord.attachSession(sess)
        val res3 = coord.withApi(
            viaAether = true,
            startManagement = { error("Should reuse active session") },
            runBlock = { h -> if (h === sess) "from_session" else "wrong" }
        )
        assertEquals("from_session", res3)

        coord.releaseSession()
        assertEquals(1, sess.stopCount)
        assertEquals(FxCoreState.IDLE, coord.state)
    }

    @Test
    fun `resolveDedicatedSessionPort avoids appSocksPort appHttpPort and excluded ports`() {
        val dedicated = Fx.resolveDedicatedSessionPort(
            appSocksPort = 20800,
            appHttpPort = 20801,
            excluded = setOf(20817)
        )
        assertTrue(dedicated != 20800)
        assertTrue(dedicated != 20801)
        assertTrue(dedicated != 20817)
        assertTrue(dedicated in 1024..65535)
    }

    @Test
    fun `FirefoxStuckDetector triggers incremental backoff recovery actions on blank exitCountry and multi-probe failures`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(
            cooldownMs = 10_000L,
            nowMs = { now }
        )
        detector.onSessionReady()

        val act1 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(act1 is FirefoxStuckAction.RESTART_CHAIN_ONCE)
        assertEquals(1, detector.autoRestartCount)

        now += 15_000L
        val act2 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(act2 is FirefoxStuckAction.RESTART_CHAIN_FRESH)
        assertEquals(2, detector.autoRestartCount)

        val actPerm = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false, coreErrorReason = "tls x509 certificate error")
        assertTrue(actPerm is FirefoxStuckAction.STOP_PERMANENT)
    }

    @Test
    fun `FirefoxStuckDetector resets autoRestartCount after 3 minutes of health or rx`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(
            healthyResetMs = 180_000L,
            nowMs = { now }
        )
        detector.onSessionReady()
        detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertEquals(1, detector.autoRestartCount)

        now += 181_000L
        detector.evaluatePoll("US", isNetworkValidated = true, rxGrew = true)
        assertEquals(0, detector.autoRestartCount)
    }

    @Test
    fun `FirefoxStuckDetector pauses failure timer when network is unvalidated NET 0`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(
            cooldownMs = 10_000L,
            longFailureDurationMs = 600_000L,
            nowMs = { now }
        )
        detector.onSessionReady()

        // Validated failure starts failure window at t=1_000
        val act1 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(act1 is FirefoxStuckAction.RESTART_CHAIN_ONCE)

        // Advance 20 minutes while offline (isNetworkValidated = false): must pause timer & emit OK
        now += 1_200_000L
        val offlineAct = detector.evaluatePoll("", isNetworkValidated = false, rxGrew = false)
        assertTrue(offlineAct is FirefoxStuckAction.OK)
        assertEquals(1, detector.autoRestartCount)

        // Come back online right away: accumulated validated failure is near 0, NOT >= 10m!
        val backOnline = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(backOnline is FirefoxStuckAction.RESTART_CHAIN_FRESH)
        assertEquals(2, detector.autoRestartCount)
    }

    @Test
    fun `FirefoxStuckDetector enforces 10s 30s 60s backoff and emits SOFT_ERROR_AFTER_LONG_FAILURE after 10 minutes`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(
            cooldownMs = 10_000L,
            longFailureDurationMs = 600_000L,
            nowMs = { now }
        )
        detector.onSessionReady()

        // #1 triggers immediately
        val a1 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(a1 is FirefoxStuckAction.RESTART_CHAIN_ONCE)

        // Within 10s -> BACKOFF_WAIT
        now += 5_000L
        assertTrue(detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false) is FirefoxStuckAction.BACKOFF_WAIT)

        // After 10s -> #2 RESTART_CHAIN_FRESH
        now += 6_000L
        val a2 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(a2 is FirefoxStuckAction.RESTART_CHAIN_FRESH)

        // Within 30s -> BACKOFF_WAIT
        now += 20_000L
        assertTrue(detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false) is FirefoxStuckAction.BACKOFF_WAIT)

        // After 30s -> #3 RESTART_CHAIN_ROTATE
        now += 11_000L
        val a3 = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(a3 is FirefoxStuckAction.RESTART_CHAIN_ROTATE)

        // Within 60s -> BACKOFF_WAIT
        now += 50_000L
        assertTrue(detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false) is FirefoxStuckAction.BACKOFF_WAIT)

        // Advance past 10 minutes continuous validated failure -> SOFT_ERROR_AFTER_LONG_FAILURE
        now += 520_000L
        val softErr = detector.evaluatePoll("", isNetworkValidated = true, rxGrew = false)
        assertTrue(softErr is FirefoxStuckAction.SOFT_ERROR_AFTER_LONG_FAILURE)
    }

    @Test
    fun `D0_1 AETHER_PSIPHON with stuck signal returns OK and never triggers restart`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(nowMs = { now })
        detector.onSessionReady()

        val poll = detector.evaluatePoll(
            exitCountry = "",
            isNetworkValidated = true,
            rxGrew = false,
            activeRoute = app.novavpn.domain.model.RouteChain.AETHER_PSIPHON,
            hasFxcoreUpstream = false
        )
        assertTrue(poll is FirefoxStuckAction.OK)
        assertEquals(0, detector.autoRestartCount)

        val multi = detector.onMultiProbeResult(
            allProbesFailed = true,
            rxGrew = false,
            isNetworkValidated = true,
            activeRoute = app.novavpn.domain.model.RouteChain.AETHER_PSIPHON,
            hasFxcoreUpstream = true
        )
        assertTrue(multi is FirefoxStuckAction.OK)
        assertEquals(0, detector.autoRestartCount)
        assertTrue(!FirefoxStuckDetector.shouldMonitor(app.novavpn.domain.model.RouteChain.AETHER_PSIPHON, true))
        assertTrue(!FirefoxStuckDetector.shouldMonitor(app.novavpn.domain.model.RouteChain.FIREFOX, false))
        assertTrue(FirefoxStuckDetector.shouldMonitor(app.novavpn.domain.model.RouteChain.FIREFOX, true))
        assertTrue(FirefoxStuckDetector.shouldMonitor(app.novavpn.domain.model.RouteChain.AETHER_FIREFOX, true))
    }
}
