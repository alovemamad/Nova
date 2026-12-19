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
        assertEquals(setOf(RouteChain.TOR_ONLY), torFallbacks.map { it.route }.toSet())
        val nonTorCount = ranked.count { it.route != RouteChain.TOR_ONLY && it.route != RouteChain.AETHER_TOR }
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

    @Test
    fun `scoring rewards stability confidence low DNS latency and low error ratio while enforcing switch hysteresis and cooldown`() {
        val nowMs = 1_750_000_000_000L
        assertEquals(SampleConfidence.LOW, SmartAutoScorer.sampleConfidence(1))
        assertEquals(SampleConfidence.MEDIUM, SmartAutoScorer.sampleConfidence(2))
        assertEquals(SampleConfidence.HIGH, SmartAutoScorer.sampleConfidence(5))

        val steadyHighConfidence = SmartAutoRouteScore(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            lastSuccessMs = nowMs - 5_000L,
            connectTimeMs = 1_000L,
            probeLatencyMs = 90,
            dnsLatencyMs = 30,
            totalSuccessCount = 10,
            errorCount = 0,
            stabilitySeconds = 1_200L,
            sampleCount = 6,
            lastSwitchedAtMs = nowMs - 20_000L
        )
        val noisyRoute = steadyHighConfidence.copy(
            masqueOverH2 = false,
            dnsLatencyMs = 1_500,
            totalSuccessCount = 2,
            errorCount = 6,
            stabilitySeconds = 30L,
            sampleCount = 1
        )
        assertTrue(SmartAutoScorer.computeScore(steadyHighConfidence, nowMs) > SmartAutoScorer.computeScore(noisyRoute, nowMs))

        // Within cooldown (< 120s) -> never switch away from healthy non-demoted route
        val muchFasterCandidate = steadyHighConfidence.copy(connectTimeMs = 100L, probeLatencyMs = 10, dnsLatencyMs = 5, sampleCount = 10)
        assertFalse(SmartAutoScorer.shouldSwitchRoute(steadyHighConfidence, muchFasterCandidate, nowMs))

        // After cooldown expired -> small delta blocked by hysteresis, large delta allowed
        val expiredCurrent = steadyHighConfidence.copy(
            probeLatencyMs = 2_000,
            dnsLatencyMs = 1_200,
            totalSuccessCount = 3,
            errorCount = 5,
            lastSwitchedAtMs = nowMs - SmartAutoScorer.SWITCH_COOLDOWN_MS - 5_000L
        )
        val marginalBetter = expiredCurrent.copy(probeLatencyMs = 1_950)
        assertFalse(SmartAutoScorer.shouldSwitchRoute(expiredCurrent, marginalBetter, nowMs))
        assertTrue(SmartAutoScorer.shouldSwitchRoute(expiredCurrent, steadyHighConfidence, nowMs))
    }

    @Test
    fun `operator preset sets WireGuard last for MCI and early after H3 for Irancell while learned scores still win`() {
        val profile = VpnProfile(id = "op-smart", name = "OpSmart", aetherProtocol = AetherProtocol.MASQUE)
        val mciPool = SmartAutoScorer.buildCandidatePool(
            profile = profile,
            hasPsiphon = true,
            hasTor = false,
            operatorId = app.novavpn.domain.model.OperatorId.MCI
        )
        val mciWgIdx = mciPool.indexOfFirst { it.protocol == AetherProtocol.WIREGUARD }
        val mciH3Idx = mciPool.indexOfFirst { it.protocol == AetherProtocol.MASQUE && !it.masqueOverH2 }
        val mciH2Idx = mciPool.indexOfFirst { it.protocol == AetherProtocol.MASQUE && it.masqueOverH2 }
        assertTrue(mciH3Idx in 0 until mciH2Idx)
        assertTrue("MCI places WireGuard after MASQUE H2", mciWgIdx > mciH2Idx)

        val irancellPool = SmartAutoScorer.buildCandidatePool(
            profile = profile,
            hasPsiphon = true,
            hasTor = false,
            operatorId = app.novavpn.domain.model.OperatorId.IRANCELL
        )
        val mtnH3Idx = irancellPool.indexOfFirst { it.protocol == AetherProtocol.MASQUE && !it.masqueOverH2 }
        val mtnWgIdx = irancellPool.indexOfFirst { it.protocol == AetherProtocol.WIREGUARD }
        val mtnH2Idx = irancellPool.indexOfFirst { it.protocol == AetherProtocol.MASQUE && it.masqueOverH2 }
        assertTrue(mtnH3Idx >= 0)
        assertTrue("Irancell places WireGuard after H3 and before H2", mtnWgIdx in (mtnH3Idx + 1) until mtnH2Idx)

        // Learned score for H2 beats un-scored preset start order
        val nowMs = 1_750_000_000_000L
        val h2Cand = mciPool[mciH2Idx]
        val learnedScores = SmartAutoScorer.recordSuccess(
            existing = emptyList(),
            candidate = h2Cand,
            connectTimeMs = 700L,
            probeLatencyMs = 60,
            nowMs = nowMs - 1_000L
        )
        val ranked = SmartAutoScorer.rankCandidates(mciPool, learnedScores, nowMs)
        assertEquals(h2Cand, ranked.first())
    }

    @Test
    fun `D0_7 Rightel keeps WireGuard late after H2 and Aether+Psiphon`() {
        val profile = VpnProfile(id = "rightel-smart", name = "Rightel", aetherProtocol = AetherProtocol.MASQUE)
        val pool = SmartAutoScorer.buildCandidatePool(
            profile = profile,
            hasPsiphon = true,
            hasTor = false,
            operatorId = app.novavpn.domain.model.OperatorId.RIGHTEL
        )
        val h2Idx = pool.indexOfFirst { it.route == RouteChain.AETHER && it.protocol == AetherProtocol.MASQUE && it.masqueOverH2 }
        val psiphonIdx = pool.indexOfFirst { it.route == RouteChain.AETHER_PSIPHON }
        val wgIdx = pool.indexOfFirst { it.protocol == AetherProtocol.WIREGUARD }

        assertEquals("H2 must be first for Rightel", 0, h2Idx)
        assertTrue("Aether+Psiphon must appear before WireGuard on Rightel", psiphonIdx in 1 until wgIdx)
        assertTrue("WireGuard must stay late on Rightel", wgIdx > psiphonIdx)
    }
}
