package app.novavpn.core.reconnect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLinkTrackerTest {

    @Test
    fun `suspended link for 8 seconds emits LinkDown then LinkRecovered`() {
        var time = 1000L
        val tracker = NetworkLinkTracker(
            debounceDownMs = 1_500L,
            minDownForRecoveryMs = 2_500L,
            nowMs = { time }
        )

        // Initial healthy
        var ev = tracker.onCapabilities(100L, validated = true, notSuspended = true)
        assertEquals(NetworkLinkTracker.Event.None, ev)

        // Drop (suspended = false) at time 2000
        time = 2000L
        ev = tracker.onCapabilities(100L, validated = true, notSuspended = false)
        assertEquals(NetworkLinkTracker.Event.None, ev) // within debounce

        // Advance time past 1500ms debounce at time 4000
        time = 4000L
        ev = tracker.onCapabilities(100L, validated = true, notSuspended = false)
        assertTrue(ev is NetworkLinkTracker.Event.LinkDown)
        assertEquals("SUSPENDED", (ev as NetworkLinkTracker.Event.LinkDown).reason)

        // Recover at time 12000 (down for 10000ms >= 2500ms)
        time = 12000L
        ev = tracker.onCapabilities(100L, validated = true, notSuspended = true)
        assertTrue(ev is NetworkLinkTracker.Event.LinkRecovered)
        val rec = ev as NetworkLinkTracker.Event.LinkRecovered
        assertTrue(rec.downForMs >= 8000L)
    }

    @Test
    fun `flap under debounce limit emits no events`() {
        var time = 1000L
        val tracker = NetworkLinkTracker(
            debounceDownMs = 1_500L,
            minDownForRecoveryMs = 2_500L,
            nowMs = { time }
        )

        tracker.onCapabilities(100L, validated = true, notSuspended = true)
        time = 2000L
        tracker.onCapabilities(100L, validated = true, notSuspended = false)
        time = 2800L // 800ms down, less than 1500ms debounce
        val ev = tracker.onCapabilities(100L, validated = true, notSuspended = true)
        assertEquals(NetworkLinkTracker.Event.None, ev)
    }

    @Test
    fun `consecutive identical recoveries emit once`() {
        var time = 1000L
        val tracker = NetworkLinkTracker(debounceDownMs = 100L, minDownForRecoveryMs = 200L, nowMs = { time })
        tracker.onCapabilities(100L, validated = false, notSuspended = true, atMs = time)
        time = 1500L
        tracker.onCapabilities(100L, validated = true, notSuspended = false, atMs = time) // down triggered
        time = 5000L
        val ev1 = tracker.onCapabilities(100L, validated = true, notSuspended = true, atMs = time)
        assertTrue(ev1 is NetworkLinkTracker.Event.LinkRecovered)

        time = 5100L
        val ev2 = tracker.onCapabilities(100L, validated = true, notSuspended = true, atMs = time)
        assertEquals(NetworkLinkTracker.Event.None, ev2)
    }

    @Test
    fun `handle change during recovery emits LinkRecovered`() {
        var time = 1000L
        val tracker = NetworkLinkTracker(debounceDownMs = 100L, minDownForRecoveryMs = 200L, nowMs = { time })
        tracker.onCapabilities(100L, validated = true, notSuspended = false, atMs = time)
        time = 1500L
        tracker.onCapabilities(100L, validated = true, notSuspended = false, atMs = time)
        time = 3000L
        val ev = tracker.onCapabilities(200L, validated = true, notSuspended = true, atMs = time)
        assertTrue(ev is NetworkLinkTracker.Event.LinkRecovered)
        assertEquals("handle_changed_on_recovery", (ev as NetworkLinkTracker.Event.LinkRecovered).reason)
    }

    @Test
    fun `onLost marks isCurrentlyDown immediately and recovers after minDownForRecoveryMs`() {
        var time = 1_000L
        val tracker = NetworkLinkTracker(debounceDownMs = 1_500L, minDownForRecoveryMs = 2_500L, nowMs = { time })
        tracker.onCapabilities(100L, validated = true, notSuspended = true, atMs = time)
        org.junit.Assert.assertFalse(tracker.isCurrentlyDown)

        time = 2_000L
        val lost = tracker.onLost(100L, atMs = time)
        assertTrue(lost is NetworkLinkTracker.Event.LinkDown)
        assertEquals("LOST", (lost as NetworkLinkTracker.Event.LinkDown).reason)
        assertTrue(tracker.isCurrentlyDown)

        time = 5_000L
        val recovered = tracker.onCapabilities(100L, validated = true, notSuspended = true, atMs = time)
        assertTrue(recovered is NetworkLinkTracker.Event.LinkRecovered)
        org.junit.Assert.assertFalse(tracker.isCurrentlyDown)
    }
}
