package app.novavpn.core.process

import org.junit.Assert.assertEquals
import org.junit.Test

class PsiphonHandshakeWatchdogTest {

    @Test
    fun `cancels timer when psiphon helper comes up in time`() {
        val watchdog = PsiphonHandshakeWatchdog(initialTimeoutMs = 15_000L)
        assertEquals(
            HandshakeWatchdogAction.START_TIMER,
            watchdog.onLine("[handoff] starting psiphon in DE", nowMs = 1_000L)
        )
        assertEquals(
            HandshakeWatchdogAction.CANCEL_TIMER,
            watchdog.onLine("psiphon in DE is up on 127.0.0.1:41234", nowMs = 6_000L)
        )
        assertEquals(
            HandshakeWatchdogAction.NONE,
            watchdog.onLine("normal traffic flowing", nowMs = 30_000L)
        )
        assertEquals(HandshakeWatchdogAction.NONE, watchdog.onTimerExpired())
    }

    @Test
    fun `triggers retry without handshake-via immediately when remote server list fetch fails`() {
        val watchdog = PsiphonHandshakeWatchdog(initialTimeoutMs = 15_000L)
        assertEquals(
            HandshakeWatchdogAction.START_TIMER,
            watchdog.onLine("[handoff] starting psiphon in DE", nowMs = 1_000L)
        )
        assertEquals(
            HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA,
            watchdog.onLine("ERROR: failed to fetch common remote server list", nowMs = 3_500L)
        )
        // Does not re-trigger after firing
        assertEquals(HandshakeWatchdogAction.NONE, watchdog.onTimerExpired())
    }

    @Test
    fun `triggers retry without handshake-via after 15s timeout elapses`() {
        val watchdog = PsiphonHandshakeWatchdog(initialTimeoutMs = 15_000L)
        assertEquals(
            HandshakeWatchdogAction.START_TIMER,
            watchdog.onLine("[handoff] starting psiphon in DE", nowMs = 1_000L)
        )
        assertEquals(
            HandshakeWatchdogAction.NONE,
            watchdog.onLine("connecting...", nowMs = 15_999L)
        )
        assertEquals(
            HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA,
            watchdog.onLine("still waiting", nowMs = 16_000L)
        )
    }

    @Test
    fun `onTimerExpired triggers retry while still waiting`() {
        val watchdog = PsiphonHandshakeWatchdog(initialTimeoutMs = 15_000L)
        watchdog.onLine("[handoff] starting psiphon in DE", nowMs = 0L)
        assertEquals(
            HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA,
            watchdog.onTimerExpired()
        )
    }
}
