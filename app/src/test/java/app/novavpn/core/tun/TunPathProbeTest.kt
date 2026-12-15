package app.novavpn.core.tun

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TunPathProbeTest {

    @Test
    fun `evaluateVotes declares dead tunnel iff at least 2 signals fail AND socksHealthy is true`() {
        // 2-of-3 true + socksHealthy -> dead tunnel path
        val osAndFlow = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = true,
                libboxFlowsBroken = true,
                directProbeFailed = false,
                socksHealthy = true
            )
        )
        assertTrue(osAndFlow.isDeadTunnel)
        assertTrue(osAndFlow.reason.contains("dead tunnel path"))

        val osAndDirect = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = true,
                libboxFlowsBroken = false,
                directProbeFailed = true,
                socksHealthy = true
            )
        )
        assertTrue(osAndDirect.isDeadTunnel)

        val flowAndDirect = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = false,
                libboxFlowsBroken = true,
                directProbeFailed = true,
                socksHealthy = true
            )
        )
        assertTrue(flowAndDirect.isDeadTunnel)

        // Only 1 vote bad -> NOT dead
        val singleVote = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = true,
                libboxFlowsBroken = false,
                directProbeFailed = false,
                socksHealthy = true
            )
        )
        assertFalse(singleVote.isDeadTunnel)

        // socksHealthy = false -> NOT "dead tunnel path" (handled by normal core watchdog)
        val unhealthySocks = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = true,
                libboxFlowsBroken = true,
                directProbeFailed = true,
                socksHealthy = false
            )
        )
        assertFalse(unhealthySocks.isDeadTunnel)

        // Self-excluded app skips direct probe (directProbeFailed == null) -> 2-of-2 voting
        val selfExcludedTwoOfTwo = TunPathSignalTracker.evaluateVotes(
            TunPathVoteInput(
                osVpnUnvalidatedBroken = true,
                libboxFlowsBroken = true,
                directProbeFailed = null,
                socksHealthy = true
            )
        )
        assertEquals(2, selfExcludedTwoOfTwo.totalVotesEvaluated)
        assertTrue(selfExcludedTwoOfTwo.isDeadTunnel)
    }

    @Test
    fun `evaluateOsSignal requires more than 12s VPN unvalidated while physical is validated`() {
        val tracker = TunPathSignalTracker()
        assertFalse(tracker.evaluateOsSignal(nowElapsedMs = 1_000L, vpnNetworkPresent = true, vpnValidated = false, physicalValidated = true))
        assertFalse(tracker.evaluateOsSignal(nowElapsedMs = 12_500L, vpnNetworkPresent = true, vpnValidated = false, physicalValidated = true))
        assertTrue(tracker.evaluateOsSignal(nowElapsedMs = 13_000L, vpnNetworkPresent = true, vpnValidated = false, physicalValidated = true))

        // Physical network unvalidated resets timer
        assertFalse(tracker.evaluateOsSignal(nowElapsedMs = 14_000L, vpnNetworkPresent = true, vpnValidated = false, physicalValidated = false))
        assertFalse(tracker.evaluateOsSignal(nowElapsedMs = 15_000L, vpnNetworkPresent = true, vpnValidated = false, physicalValidated = true))
    }

    @Test
    fun `evaluateLibboxFlowSignal detects 3 stuck TCP proxy flows over 20s and 20s flat download with upload growth`() {
        val tracker = TunPathSignalTracker()
        val stuckSnap = ClashConnectionsSnapshot(
            downloadTotalBytes = 10_000L,
            uploadTotalBytes = 50_000L,
            flows = listOf(
                ClashFlowEntry("1", "tcp", uploadBytes = 500, downloadBytes = 0, startWallMs = 100_000L, isProxy = true),
                ClashFlowEntry("2", "tcp", uploadBytes = 600, downloadBytes = 0, startWallMs = 100_000L, isProxy = true),
                ClashFlowEntry("3", "tcp", uploadBytes = 700, downloadBytes = 0, startWallMs = 100_000L, isProxy = true),
                ClashFlowEntry("d1", "tcp", uploadBytes = 700, downloadBytes = 0, startWallMs = 100_000L, isProxy = false)
            )
        )
        assertFalse(tracker.evaluateLibboxFlowSignal(nowElapsedMs = 1_000L, nowWallMs = 115_000L, snapshot = stuckSnap))
        assertTrue(tracker.evaluateLibboxFlowSignal(nowElapsedMs = 2_000L, nowWallMs = 121_000L, snapshot = stuckSnap))

        // Flat total download for 20s with > 2 KB/s upload triggers even with 0 active flows
        val flatTracker = TunPathSignalTracker()
        val startSnap = ClashConnectionsSnapshot(downloadTotalBytes = 5_000L, uploadTotalBytes = 10_000L, flows = emptyList())
        assertFalse(flatTracker.evaluateLibboxFlowSignal(nowElapsedMs = 1_000L, nowWallMs = 100_000L, snapshot = startSnap))

        // 20s later: download still 5_000L, upload grew by 60_000B (3 KB/s > 2 KB/s)
        val stalledSnap = ClashConnectionsSnapshot(downloadTotalBytes = 5_000L, uploadTotalBytes = 70_000L, flows = emptyList())
        assertTrue(flatTracker.evaluateLibboxFlowSignal(nowElapsedMs = 21_500L, nowWallMs = 120_500L, snapshot = stalledSnap))

        // If download grew even slightly, resets flat-download anchor
        val healthySnap = ClashConnectionsSnapshot(downloadTotalBytes = 5_200L, uploadTotalBytes = 80_000L, flows = emptyList())
        assertFalse(flatTracker.evaluateLibboxFlowSignal(nowElapsedMs = 22_000L, nowWallMs = 121_000L, snapshot = healthySnap))
    }
}
