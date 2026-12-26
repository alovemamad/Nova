package app.novavpn.core.net

import app.novavpn.core.net.diag.DiagnosticsPlaybook
import app.novavpn.core.net.diag.PlaybookCause
import app.novavpn.core.net.diag.PlaybookInput
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueAttemptSpec
import app.novavpn.core.tun.MasqueFallbackLadder
import app.novavpn.core.tun.SmartAutoScorer
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 12 R6/R8/R9 unit tests covering H3 mark bug fixes, manual connect override,
 * multi-sample H3 probe states, and evidence-first hypothesis resolution.
 */
class H3MarkBugRound12Test {

    @Before
    fun setUp() {
        H3MultiSampleProbe.clearAllPreviousRounds()
        LearnedComboPolicy.clearInMemoryBlocks()
    }

    @Test
    fun scenario1_directQuicProbeFailurePlusH3ViaSuccess_createsNoPersistentMarkAndTriesH3ViaFirst() {
        val now = 1_750_000_000_000L
        val opKey = "mobile|mci"
        val profile = VpnProfile(
            id = "mci-h3",
            name = "MCI H3",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chatgpt.com"
        )
        val diagNetProfile = NetworkProfile(
            operatorKey = opKey,
            atMs = now,
            udpOpen = false,
            udpScore = 0,
            quicReachable = false,
            h2Port = 443,
            h2LatencyMs = 120L,
            dnsPoisoned = false,
            tcp443 = true,
            notes = emptyList()
        )
        // Diagnostics planner must NEVER request a persistent 6h mark from direct probe failure
        val findings = DiagnosisPlanner.plan(
            profile = diagNetProfile,
            currentProfile = profile,
            probedMtu = null,
            recentConnects = emptyList()
        )
        val h3Finding = findings.first { it.id == "h3_blocked" }
        assertFalse(h3Finding.fix?.markH3Blocked6h == true)

        // Now H3+via succeeds on real tunnel -> must leave ZERO active block marks
        val afterViaSuccess = LearnedComboPolicy.recordSuccess(
            existing = LearnedComboPolicy.markPlainH3Blocked(emptyMap(), opKey, now),
            networkOperatorKey = opKey,
            spec = MasqueAttemptSpec(sni = "chatgpt.com", masqueOverH2 = false, handshakeVia = "DE", usesPsiphon = true),
            nowMs = now + 5_000L
        )
        assertFalse(LearnedComboPolicy.isPlainH3Blocked(afterViaSuccess[opKey], now + 6_000L))
        assertEquals(0L, afterViaSuccess[opKey]?.h3BlockedUntilMs)
        assertEquals(0L, afterViaSuccess[opKey]?.plainH3BlockedUntilMs)

        // After diagnostics, ladder must try H3+via first
        val seq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = afterViaSuccess[opKey],
            networkOperatorKey = opKey,
            nowMs = now + 10_000L,
            operatorId = OperatorId.MCI,
            h3ViaAvailable = true
        )
        assertFalse(seq.first().masqueOverH2)
        assertEquals("DE", seq.first().handshakeVia)
    }

    @Test
    fun scenario2_activeMarkPlusManualConnect_firstAttemptTriesH3() {
        val now = 1_750_000_000_000L
        val opKey = "mobile|mci"
        val blocked = LearnedComboPolicy.markPlainH3Blocked(emptyMap(), opKey, now)
        assertTrue(LearnedComboPolicy.isPlainH3Blocked(blocked[opKey], now + 1_000L))

        val h2Profile = VpnProfile(
            id = "mci-manual",
            name = "MCI Manual",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        val seq = MasqueFallbackLadder.buildSequence(
            profile = h2Profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = blocked[opKey],
            networkOperatorKey = opKey,
            nowMs = now + 1_000L,
            operatorId = OperatorId.MCI,
            ignoreH3MarkForFirstAttempt = true,
            h3ViaAvailable = true
        )
        assertFalse("Manual connect first attempt MUST try H3 even with active mark", seq.first().masqueOverH2)
    }

    @Test
    fun plainH3Mark_doesNotBlockH3ViaInSmartAutoPool_andClearH3BlockedZerosBothFields() {
        val now = 1_750_000_000_000L
        val opKey = "mobile|mci"
        val blocked = LearnedComboPolicy.markPlainH3Blocked(emptyMap(), opKey, now)
        val cleared = LearnedComboPolicy.clearH3Blocked(blocked, opKey)
        assertFalse(LearnedComboPolicy.isPlainH3Blocked(cleared[opKey], now + 1_000L))
        assertEquals(0L, cleared[opKey]?.h3BlockedUntilMs ?: 0L)
        assertEquals(0L, cleared[opKey]?.plainH3BlockedUntilMs ?: 0L)

        val smartProf = VpnProfile(id = "s", name = "S", routeChain = RouteChain.SMART_AUTO, exitCountry = "DE")
        val pool = SmartAutoScorer.buildCandidatePool(
            profile = smartProf,
            hasPsiphon = true,
            hasTor = false,
            isH3Blocked = true,
            skipWireGuard = true,
            operatorId = OperatorId.MCI,
            quicReachable = true,
            preferH3WithVia = true,
            handshakeViaCountry = "DE",
            isH3ViaBlocked = false
        )
        assertTrue(pool.any { !it.masqueOverH2 && it.handshakeVia == "DE" })
    }

    @Test
    fun threeConsecutiveFullLadderFailures_triggersAutoClear() {
        val opKey = "mobile|mci_reset_test"
        assertFalse(LearnedComboPolicy.recordFullLadderFailure(opKey))
        assertFalse(LearnedComboPolicy.recordFullLadderFailure(opKey))
        assertTrue(LearnedComboPolicy.recordFullLadderFailure(opKey))
        val cleared = LearnedComboPolicy.clearAllForKey(
            LearnedComboPolicy.markPlainH3Blocked(emptyMap(), opKey, 1_000L),
            opKey
        )
        assertTrue(cleared.isEmpty())
    }

    @Test
    fun multiSampleProbe_classifiesOpenPartialClosedAcrossTwoRounds_andLogsExactFormat() {
        fun sample(idx: Int, outcome: H3EndpointOutcome) =
            H3EndpointSample("host$idx:443", idx, outcome, 100L)

        // 5/8 = 62.5% -> OPEN
        val openSamples = (0 until 5).map { sample(it, H3EndpointOutcome.H3_OK) } +
            (5 until 8).map { sample(it, H3EndpointOutcome.H2_FALLBACK) }
        val openReport = H3MultiSampleProbe.classifyForKey("k_open", openSamples, 1_000L)
        assertEquals(H3ProbeState.OPEN, openReport.state)
        assertEquals("Probe h3 samples=5/8 state=OPEN persisted=none", openReport.formatLogLine())

        // 3/8 = 37.5% -> PARTIAL
        val partialSamples = (0 until 3).map { sample(it, H3EndpointOutcome.H3_OK) } +
            (3 until 8).map { sample(it, H3EndpointOutcome.TIMEOUT) }
        val partialReport = H3MultiSampleProbe.classifyForKey("k_partial", partialSamples, 1_000L)
        assertEquals(H3ProbeState.PARTIAL, partialReport.state)

        // 1/8 = 12.5% round 1 -> PARTIAL (never CLOSED from a single round!)
        val lowSamples = listOf(sample(0, H3EndpointOutcome.H3_OK)) +
            (1 until 8).map { sample(it, H3EndpointOutcome.TIMEOUT) }
        val round1 = H3MultiSampleProbe.classifyForKey("k_low", lowSamples, 1_000L)
        assertEquals(H3ProbeState.PARTIAL, round1.state)

        // 1/8 = 12.5% round 2 consecutive -> CLOSED
        val round2 = H3MultiSampleProbe.classifyForKey("k_low", lowSamples, 2_000L)
        assertEquals(H3ProbeState.CLOSED, round2.state)
        assertEquals("Probe h3 samples=1/8 state=CLOSED persisted=none", round2.formatLogLine())
    }

    @Test
    fun hypothesisConflict_probeNeverOverridesRealTunnel_andPartialEmitsUnknownFlaky() {
        val now = 1_750_000_000_000L
        val realTunnel = DiagnosticsPlaybook.KnowledgeHypothesis(
            key = "h3",
            value = "H3+via:DE",
            source = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
            timestampMs = now,
            sampleCount = 1,
            expiresAtMs = now + 60_000L
        )
        val probe = DiagnosticsPlaybook.KnowledgeHypothesis(
            key = "h3",
            value = "H3_CLOSED",
            source = DiagnosticsPlaybook.EvidenceSource.PROBE,
            timestampMs = now + 10_000L,
            sampleCount = 8,
            expiresAtMs = now + 60_000L
        )
        assertEquals(realTunnel, DiagnosticsPlaybook.resolveHypothesisConflict(realTunnel, probe, now + 15_000L))

        val incomingReal = realTunnel.copy(value = "H2+Psiphon", timestampMs = now + 20_000L)
        assertEquals(incomingReal, DiagnosticsPlaybook.resolveHypothesisConflict(probe, incomingReal, now + 20_000L))

        val partialNet = NetworkProfile(
            operatorKey = "mobile|mci",
            atMs = now,
            udpOpen = true,
            udpScore = 2,
            quicReachable = true,
            h2Port = 443,
            h2LatencyMs = 120L,
            dnsPoisoned = false,
            tcp443 = true,
            notes = emptyList(),
            h3ProbeState = H3ProbeState.PARTIAL,
            h3ProbeSummary = "h3_samples=3/8 state=PARTIAL"
        )
        val plan = DiagnosticsPlaybook.evaluate(PlaybookInput(OperatorId.MCI, "mobile|mci", partialNet, nowMs = now))
        assertTrue(plan.causes.contains(PlaybookCause.UNKNOWN_FLAKY))
        assertTrue(plan.remedies.any { !it.masqueOverH2 && it.handshakeVia.isBlank() })
        assertTrue(plan.remedies.any { !it.masqueOverH2 && it.handshakeVia.isNotBlank() })
    }
}
