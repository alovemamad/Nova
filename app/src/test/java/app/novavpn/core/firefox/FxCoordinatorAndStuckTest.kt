package app.novavpn.core.firefox

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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

        // Switching viaAether stops old management handle and starts a new one
        val mgmt2 = FakeHandle()
        val res2 = coord.withApi(
            viaAether = false,
            startManagement = { mgmt2 },
            runBlock = { "ok2" }
        )
        assertEquals("ok2", res2)
        assertEquals(1, mgmt1.stopCount)
        assertEquals(FxCoreState.MANAGEMENT, coord.state)

        // Preparing for session stops active management handle cleanly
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
        assertNotEquals(20800, dedicated)
        assertNotEquals(20801, dedicated)
        assertNotEquals(20817, dedicated)
        assertTrue(dedicated in 1024..65535)
    }

    @Test
    fun `FirefoxStuckDetector triggers one auto-restart then stops on 60s blank exitCountry`() {
        var now = 1_000L
        val detector = FirefoxStuckDetector(
            blankExitCountryLimitMs = 60_000L,
            maxConsecutiveProbeFailures = 3,
            maxAutoRestarts = 1,
            nowMs = { now }
        )
        detector.onSessionReady()

        assertEquals(FirefoxStuckAction.OK, detector.onStatusPoll(""))
        now += 59_000L
        assertEquals(FirefoxStuckAction.OK, detector.onStatusPoll(""))
        now += 1_500L
        assertEquals(FirefoxStuckAction.RESTART_CHAIN_ONCE, detector.onStatusPoll(""))
        assertEquals(1, detector.autoRestartCount)

        // Second stuck episode after restart stops cleanly with error
        detector.onSessionReady()
        assertEquals(FirefoxStuckAction.OK, detector.onStatusPoll(""))
        now += 61_000L
        assertEquals(FirefoxStuckAction.STOP_WITH_ERROR, detector.onStatusPoll(""))
    }

    @Test
    fun `FirefoxStuckDetector triggers after 3 consecutive probe failures and resets on success`() {
        val detector = FirefoxStuckDetector(maxConsecutiveProbeFailures = 3, maxAutoRestarts = 1)
        detector.onSessionReady()

        assertEquals(FirefoxStuckAction.OK, detector.onProbeResult(false))
        assertEquals(FirefoxStuckAction.OK, detector.onProbeResult(false))
        assertEquals(FirefoxStuckAction.OK, detector.onProbeResult(true))
        assertEquals(FirefoxStuckAction.OK, detector.onProbeResult(false))
        assertEquals(FirefoxStuckAction.OK, detector.onProbeResult(false))
        assertEquals(FirefoxStuckAction.RESTART_CHAIN_ONCE, detector.onProbeResult(false))
    }
}
