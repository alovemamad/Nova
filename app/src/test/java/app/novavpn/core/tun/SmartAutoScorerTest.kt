package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartAutoScorerTest {

    @Test
    fun `24h decay lowers score of stale routes relative to fresh routes`() {
        val nowMs = 1_750_000_000_000L
        val fresh = SmartAutoRouteScore(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            tlsFragment = false,
            lastSuccessMs = nowMs - 60_000L,
            connectTimeMs = 1_500L,
            probeLatencyMs = 120
        )
        val stale24h = fresh.copy(lastSuccessMs = nowMs - SmartAutoScorer.HALF_LIFE_MS)
        val stale72h = fresh.copy(lastSuccessMs = nowMs - 3 * SmartAutoScorer.HALF_LIFE_MS)

        val freshScore = SmartAutoScorer.computeScore(fresh, nowMs)
        val score24h = SmartAutoScorer.computeScore(stale24h, nowMs)
        val score72h = SmartAutoScorer.computeScore(stale72h, nowMs)

        assertTrue(freshScore > score24h)
        assertTrue(score24h > score72h)
    }

    @Test
    fun `3 consecutive failures demote candidate for 30 minutes and clear on success`() {
        val nowMs = 1_750_000_000_000L
        val cand = SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE, masqueOverH2 = true, tlsFragment = false)
        var scores = emptyList<SmartAutoRouteScore>()

        scores = SmartAutoScorer.recordFailure(scores, cand, nowMs)
        assertFalse(SmartAutoScorer.isDemoted(scores.single(), nowMs))
        assertEquals(1, scores.single().consecutiveFailures)

        scores = SmartAutoScorer.recordFailure(scores, cand, nowMs + 1_000L)
        assertFalse(SmartAutoScorer.isDemoted(scores.single(), nowMs + 1_000L))

        scores = SmartAutoScorer.recordFailure(scores, cand, nowMs + 2_000L)
        assertTrue(SmartAutoScorer.isDemoted(scores.single(), nowMs + 2_000L))
        assertTrue(SmartAutoScorer.isDemoted(scores.single(), nowMs + 29L * 60_000L))
        assertFalse(SmartAutoScorer.isDemoted(scores.single(), nowMs + SmartAutoScorer.DEMOTION_DURATION_MS + 3_000L))
        assertTrue(SmartAutoScorer.computeScore(scores.single(), nowMs + 2_000L) < -1_000.0)

        // Success resets failure streak, clears demotion, and increments sampleCount
        scores = SmartAutoScorer.recordSuccess(scores, cand, connectTimeMs = 950L, probeLatencyMs = 80, nowMs = nowMs + 5_000L)
        assertEquals(0, scores.single().consecutiveFailures)
        assertEquals(0L, scores.single().demotedUntilMs)
        assertEquals(1, scores.single().sampleCount)
        assertFalse(SmartAutoScorer.isDemoted(scores.single(), nowMs + 5_000L))
    }

    @Test
    fun `selectTorFallbacks keeps Tor routes separated for last-resort sequential fallback`() {
        val nowMs = 1_750_000_000_000L
        val profile = VpnProfile(id = "p", name = "P", aetherProtocol = AetherProtocol.MASQUE)
        val pool = SmartAutoScorer.buildCandidatePool(profile, hasPsiphon = true, hasTor = true)
        val ranked = SmartAutoScorer.rankCandidates(pool, emptyList(), nowMs)

        val torFallbacks = SmartAutoScorer.selectTorFallbacks(ranked)
        assertEquals(setOf(RouteChain.AETHER_TOR, RouteChain.TOR_ONLY), torFallbacks.map { it.route }.toSet())
        val nonTorCount = ranked.count { it.route != RouteChain.AETHER_TOR && it.route != RouteChain.TOR_ONLY }
        assertTrue(nonTorCount > 0)
        // Non-Tor candidates always rank ahead of Tor when un-demoted
        assertTrue(ranked.take(nonTorCount).none { it.route == RouteChain.TOR_ONLY || it.route == RouteChain.AETHER_TOR })
    }

    @Test
    fun `isDegraded requires at least 8000ms absolute latency or 3 samples before spike detection`() {
        val nowMs = 1_750_000_000_000L
        val fewSamplesBaseline = SmartAutoRouteScore(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            lastSuccessMs = nowMs - 10_000L,
            connectTimeMs = 1_000L,
            probeLatencyMs = 100,
            sampleCount = 2
        )
        assertFalse(SmartAutoScorer.isDegraded(140, fewSamplesBaseline, nowMs))
        assertFalse(SmartAutoScorer.isDegraded(1_200, fewSamplesBaseline, nowMs))
        assertFalse(SmartAutoScorer.isDegraded(3_200, fewSamplesBaseline, nowMs))
        assertTrue(SmartAutoScorer.isDegraded(8_000, fewSamplesBaseline, nowMs))

        val establishedBaseline = fewSamplesBaseline.copy(sampleCount = 3)
        assertFalse(SmartAutoScorer.isDegraded(950, establishedBaseline, nowMs))
        assertTrue(SmartAutoScorer.isDegraded(1_200, establishedBaseline, nowMs))
        assertTrue(SmartAutoScorer.isDegraded(8_500, establishedBaseline, nowMs))
    }
}
