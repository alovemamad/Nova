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

        // Success resets failure streak & clears demotion
        scores = SmartAutoScorer.recordSuccess(scores, cand, connectTimeMs = 950L, probeLatencyMs = 80, nowMs = nowMs + 5_000L)
        assertEquals(0, scores.single().consecutiveFailures)
        assertEquals(0L, scores.single().demotedUntilMs)
        assertFalse(SmartAutoScorer.isDemoted(scores.single(), nowMs + 5_000L))
    }

    @Test
    fun `selectRacePair takes at most 2 candidates and strictly excludes Tor`() {
        val nowMs = 1_750_000_000_000L
        val profile = VpnProfile(id = "p", name = "P", aetherProtocol = AetherProtocol.MASQUE)
        val pool = SmartAutoScorer.buildCandidatePool(profile, hasPsiphon = true, hasTor = true)
        val ranked = SmartAutoScorer.rankCandidates(pool, emptyList(), nowMs)

        val racePair = SmartAutoScorer.selectRacePair(
            rankedPool = ranked,
            scoresForNetwork = emptyList(),
            excludeCandidate = pool.first(),
            nowMs = nowMs
        )
        assertEquals(2, racePair.size)
        assertTrue(racePair.none { it.route == RouteChain.TOR_ONLY || it.route == RouteChain.AETHER_TOR })

        val torFallbacks = SmartAutoScorer.selectTorFallbacks(ranked)
        assertEquals(setOf(RouteChain.AETHER_TOR, RouteChain.TOR_ONLY), torFallbacks.map { it.route }.toSet())
    }

    @Test
    fun `isDegraded flags high absolute latency or sharp latency spike over baseline`() {
        val nowMs = 1_750_000_000_000L
        val baseline = SmartAutoRouteScore(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            lastSuccessMs = nowMs - 10_000L,
            connectTimeMs = 1_000L,
            probeLatencyMs = 100
        )
        assertFalse(SmartAutoScorer.isDegraded(140, baseline, nowMs))
        assertTrue(SmartAutoScorer.isDegraded(2_600, baseline, nowMs))
        assertTrue(SmartAutoScorer.isDegraded(1_200, baseline, nowMs))
    }
}
