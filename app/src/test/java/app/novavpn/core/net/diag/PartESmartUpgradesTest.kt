package app.novavpn.core.net.diag

import app.novavpn.core.process.PsiphonHealthTracker
import app.novavpn.core.tun.AutoSelectPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests covering PART E (E1–E5):
 * - (a) E1: 3 SNIs with 100 / 60 / 20 KB/s upload -> ranked order, ordering-only, no marks
 * - (b) E2: loss = 15% -> NETWORK_UNSTABLE, timeout × 1.5, no marks
 * - (c) E3: scoring with median connect duration + 6h half-life + 1-in-10 exploration
 * - (d) E4: Psiphon median startup > 8s -> prefers H2+Psiphon over H3+via when faster
 * - E5: redacted selection evidence line in compact report
 */
class PartESmartUpgradesTest {

    @Before
    fun setUp() {
        SniUploadRanker.clearAllForTests()
        AutoSelectPolicy.clearScoringForTests()
        PsiphonHealthTracker.clearForTests()
        NetworkKnowledgeStore.clearRegistryForTests()
        DiagnosticReportBuilder.clearForTests()
    }

    @Test
    fun e1_threeSnisRankedByUploadKbps_orderOnlyAndNoMarks() = runBlocking {
        assertFalse(SniUploadRanker.shouldTrigger(false, listOf("a.com", "a.com")))
        assertTrue(SniUploadRanker.shouldTrigger(false, listOf("a.com", "b.com")))
        assertTrue(SniUploadRanker.shouldTrigger(true, emptyList()))

        val fakeClient = object : SniUploadProbeClient {
            override suspend fun testSni(
                gatewayHost: String,
                gatewayPort: Int,
                sni: String,
                uploadBytes: Int,
                minUploadKbps: Double,
                requireCloudflareTrace: Boolean,
                timeoutMs: Long
            ): SniRankResult = when (sni) {
                "slow.example" -> SniRankResult(sni, ok = false, isCloudflare = true, uploadKbps = 20.0, rttMs = 150)
                "fast.example" -> SniRankResult(sni, ok = true, isCloudflare = true, uploadKbps = 100.0, rttMs = 120)
                else -> SniRankResult(sni, ok = true, isCloudflare = true, uploadKbps = 60.0, rttMs = 110)
            }
        }

        val now = 1_750_000_000_000L
        val record = SniUploadRanker.measureAndStore(
            networkKey = "mci|cellular",
            gatewayHost = "162.159.193.1",
            gatewayPort = 443,
            candidates = listOf("slow.example", "mid.example", "fast.example"),
            nowMs = now,
            client = fakeClient
        )!!
        assertEquals(DiagnosticsPlaybook.EvidenceSource.PROBE, record.source)
        assertEquals(listOf("fast.example", "mid.example", "slow.example"), record.orderedSnis)

        // Ordering-only: never drops any SNI (even untested or slow ones)
        val reordered = SniUploadRanker.applyRankOrder(
            networkKey = "mci|cellular",
            candidates = listOf("slow.example", "untested.example", "mid.example", "fast.example"),
            nowMs = now + 60_000L
        )
        assertEquals(listOf("fast.example", "mid.example", "slow.example", "untested.example"), reordered)

        // Must expire after 24h and never create a persistent mark
        assertEquals(
            listOf("slow.example", "fast.example"),
            SniUploadRanker.applyRankOrder("mci|cellular", listOf("slow.example", "fast.example"), now + SniUploadRanker.RANK_TTL_MS)
        )
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks().isEmpty())
    }

    @Test
    fun e2_linkQuality15PercentLoss_scalesTimeoutBy1Point5AndNoMarks() {
        // 20 samples: 3 null (15% loss), 17 valid
        val samples = listOf<Long?>(
            40, null, 50, 45, null, null, 60, 55, 48, 52,
            44, 49, 51, 47, 46, 53, 50, 42, 41, 48
        )
        val res = LinkQualityProbe.summarize(samples)
        assertEquals(15.0, res.lossPercent, 0.01)
        assertEquals(2, res.maxConsecutiveLoss)
        assertTrue(res.isUnstable)
        assertEquals(1.5, res.timeoutMultiplier, 0.001)
        assertEquals(LinkQualityProbe.LABEL_UNSTABLE, res.tag)
        assertEquals(15_000L, LinkQualityProbe.scaleTimeoutMs(10_000L, res))
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks().isEmpty())
    }

    @Test
    fun e3_scoringHalfLifeMedianAndOneInTenExploration() {
        val t0 = 1_750_000_000_000L
        val fastGood = AutoSelectPolicy.CandidateKey("mci|cellular", "US", "h3+via", "fast.com", "US")
        val slowGood = AutoSelectPolicy.CandidateKey("mci|cellular", "US", "h3+via", "slow.com", "US")
        val untried = AutoSelectPolicy.CandidateKey("mci|cellular", "US", "h2+psiphon", "alt.com", "US")

        // Record 1 slow success first, then 9 fast successes on fastGood so the 10th (last) connect is fast
        AutoSelectPolicy.recordCandidateOutcome(slowGood, ok = true, durationMs = 28_000L, nowMs = t0)
        repeat(9) { i ->
            AutoSelectPolicy.recordCandidateOutcome(fastGood, ok = true, durationMs = 8_000L, nowMs = t0 + (i + 1) * 1_000L)
        }

        // Total successes = 10 -> exploration triggers on fast last connect, promoting untried to index 0
        val (exploreOrder, exploreEv) = AutoSelectPolicy.rankCandidates(
            networkKey = "mci|cellular",
            requestedCountry = "US",
            candidates = listOf(slowGood, fastGood, untried),
            nowMs = t0 + 11_000L
        )
        assertEquals(untried, exploreOrder.first())
        assertTrue(exploreEv?.explored == true)

        // Record 1 more success (total = 11, not divisible by 10) -> fastGood ranks #1 over slowGood
        AutoSelectPolicy.recordCandidateOutcome(fastGood, ok = true, durationMs = 9_000L, nowMs = t0 + 12_000L)
        val (normalOrder, _) = AutoSelectPolicy.rankCandidates(
            networkKey = "mci|cellular",
            requestedCountry = "US",
            candidates = listOf(slowGood, fastGood, untried),
            nowMs = t0 + 13_000L
        )
        assertEquals(fastGood, normalOrder.first())
        assertEquals(3, normalOrder.size)

        // After 30 half-lives (>> 6h), old advantage decays almost completely to neutral prior
        val scoreFresh = AutoSelectPolicy.scoreCandidate(fastGood, t0 + 13_000L)
        val scoreDecayed = AutoSelectPolicy.scoreCandidate(fastGood, t0 + 13_000L + AutoSelectPolicy.SCORE_HALF_LIFE_MS * 30L)
        assertTrue(scoreFresh.successRate > scoreDecayed.successRate)
    }

    @Test
    fun e4_psiphonSlowAbove8s_prefersH2PsiphonWhenFaster() {
        listOf(12_000L, 15_000L, 14_000L, 11_000L, 23_000L).forEach { ms ->
            PsiphonHealthTracker.recordStartupMs("AETHER_PSIPHON", ms)
        }
        assertEquals(14_000L, PsiphonHealthTracker.medianStartupMs("AETHER_PSIPHON"))
        assertTrue(PsiphonHealthTracker.isSlow("AETHER_PSIPHON"))
        assertTrue(
            PsiphonHealthTracker.shouldPreferH2PsiphonOverH3Via(
                networkKey = "AETHER_PSIPHON",
                h2PsiphonMedianMs = 18_000L,
                h3ViaMedianMs = 28_000L
            )
        )
        assertFalse(
            PsiphonHealthTracker.shouldPreferH2PsiphonOverH3Via(
                networkKey = "AETHER_PSIPHON",
                h2PsiphonMedianMs = 30_000L,
                h3ViaMedianMs = 16_000L
            )
        )
    }

    @Test
    fun e5_compactReportIncludesRedactedSelectionEvidence() {
        DiagnosticReportBuilder.recordSelectionEvidence("score=0.84 rate=90% med=11000ms gw=162.159.193.1:443")
        val report = DiagnosticReportBuilder.buildCompactReport(
            operatorKey = "mci|cellular",
            lastGood = null,
            appVersion = "1.0",
            aetherVersion = "1.0"
        )
        assertTrue(report.contains("evidence=score=0.84 rate=90% med=11000ms gw=<ip>"))
        assertFalse(report.contains("162.159.193.1"))
    }
}
