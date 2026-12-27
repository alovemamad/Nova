package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScopeKey
import app.novavpn.core.antifilter.AntiFilterStore
import app.novavpn.core.antifilter.AttemptState
import app.novavpn.core.antifilter.InMemoryAntiFilterStorage
import app.novavpn.core.antifilter.RemedyApplier
import app.novavpn.core.antifilter.RemedyExecutor
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueAttemptSpec
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.RouteChain
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * PART A / A10 unit tests covering:
 * - Single-writer [NetworkKnowledgeStore] provenance & <=30m TTL cap
 * - D6 guard: PROBE evidence MUST throw IllegalArgumentException if attempting persistent marks
 * - (c) Failed remedy -> full rollback to exact initial [AttemptState]
 * - (d) 3 consecutive full failures -> self-heal clears marks & learned combo
 * - resetAll preserves user preferences while wiping network knowledge
 */
class NetworkKnowledgeStoreTest {

    @Before
    fun setUp() {
        NetworkKnowledgeStore.clearRegistryForTests()
        LearnedComboPolicy.clearInMemoryBlocks()
    }

    @Test(expected = IllegalArgumentException::class)
    fun d6_probeEvidenceCannotCreatePlainH3PersistentMark() {
        NetworkKnowledgeStore.markPlainH3Blocked(
            existing = emptyMap(),
            key = "mobile|mci",
            nowMs = 1_000L,
            source = DiagnosticsPlaybook.EvidenceSource.PROBE
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun d6_probeEvidenceCannotCreateHandshakeViaPersistentMark() {
        NetworkKnowledgeStore.markHandshakeViaBlocked(
            existing = emptyMap(),
            key = "mobile|mci",
            nowMs = 1_000L,
            source = DiagnosticsPlaybook.EvidenceSource.PROBE
        )
    }

    @Test
    fun realTunnelMark_tracksMetadata_capsTtlAt30m_andClearsOnH3Success() {
        val now = 1_750_000_000_000L
        val key = "mobile|mci"
        val marked = NetworkKnowledgeStore.markPlainH3Blocked(
            existing = emptyMap(),
            key = key,
            nowMs = now,
            source = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
            sampleCount = 2,
            ttlMs = 6L * 60L * 60L * 1000L, // intentionally > 30m to verify cap
            evidence = "h3_no_gateway"
        )
        val active = NetworkKnowledgeStore.snapshotActiveMarks(key, now + 1_000L)
        assertEquals(1, active.size)
        val rec = active.first()
        assertEquals(NetworkKnowledgeStore.KIND_PLAIN_H3, rec.kind)
        assertEquals(DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL, rec.source)
        assertEquals(2, rec.sampleCount)
        assertEquals(NetworkKnowledgeStore.MAX_MARK_TTL_MS, rec.ttlMs)
        assertEquals(now + NetworkKnowledgeStore.MAX_MARK_TTL_MS, rec.expiresAtMs)

        // Any H3 success (even H3+via) clears the mark in both settings map and registry
        val afterSuccess = NetworkKnowledgeStore.recordSuccess(
            existing = marked,
            key = key,
            spec = MasqueAttemptSpec(sni = "chatgpt.com", masqueOverH2 = false, handshakeVia = "DE", usesPsiphon = true),
            nowMs = now + 5_000L
        )
        assertFalse(LearnedComboPolicy.isPlainH3Blocked(afterSuccess[key], now + 6_000L))
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks(key, now + 6_000L).isEmpty())
    }

    @Test
    fun scenarioC_failedRemedy_performsFullRollbackToInitialState() = runBlocking {
        val scope = AntiFilterScopeKey.from("mci", 1, "cellular")
        val store = AntiFilterStore(InMemoryAntiFilterStorage())
        val initial = AttemptState(
            masqueOverH2 = false,
            usePsiphon = false,
            sni = "orig.example.com",
            mtu = 1400,
            exitCountry = ""
        )
        var currentTempState = initial
        var rollbackCount = 0
        val executor = object : RemedyExecutor {
            override suspend fun applyAndReconnect(candidateState: AttemptState): Boolean {
                currentTempState = candidateState
                return true // connects, but traffic check fails below
            }

            override suspend fun verifyTunnelTraffic(): Result<Int> =
                Result.failure(IllegalStateException("no_traffic"))

            override suspend fun rollback(previousState: AttemptState) {
                rollbackCount++
                currentTempState = previousState
            }
        }
        val remedy = DiagnosticsPlaybook.buildH3DataplaneRemedy(
            viaCountry = "DE",
            sni = "alt.example.com",
            evidence = "quic=true plain_h3=FAIL"
        )
        val summary = RemedyApplier(store, executor).applyFirstWorking(
            scope = scope,
            initialState = initial,
            remedies = listOf(remedy)
        )
        assertFalse(summary.succeeded)
        assertTrue(summary.rolledBack)
        assertEquals(1, rollbackCount)
        assertEquals(initial, currentTempState)
    }

    @Test
    fun scenarioD_threeConsecutiveFullFailures_selfHealClearsMarksAndLearnedCombo() {
        val now = 1_750_000_000_000L
        val key = "mobile|mci_self_heal"
        var combos = NetworkKnowledgeStore.markPlainH3Blocked(emptyMap(), key, now)
        combos = NetworkKnowledgeStore.markHandshakeViaBlocked(combos, key, now)
        assertEquals(2, NetworkKnowledgeStore.snapshotActiveMarks(key, now + 1_000L).size)

        assertFalse(LearnedComboPolicy.recordFullLadderFailure(key))
        assertFalse(LearnedComboPolicy.recordFullLadderFailure(key))
        assertTrue(LearnedComboPolicy.recordFullLadderFailure(key))

        val cleared = NetworkKnowledgeStore.clearKey(
            existing = combos,
            key = key,
            reason = NetworkKnowledgeStore.REASON_SELF_HEAL
        )
        assertTrue(cleared.isEmpty())
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks(key, now + 1_000L).isEmpty())
        assertFalse(LearnedComboPolicy.isHandshakeViaBlocked(null, key, now + 1_000L))
    }

    @Test
    fun resetAll_wipesKnowledgeAndMarksWithoutTouchingUserPreferences() {
        val now = 1_750_000_000_000L
        val key = "mobile|irancell"
        val combos = NetworkKnowledgeStore.markPlainH3Blocked(emptyMap(), key, now)
        val settings = AppSettings(
            learnedMasqueCombos = combos,
            lastGoodConnections = mapOf(
                "$key|cellular" to LastGoodConnection(
                    route = RouteChain.AETHER,
                    protocol = app.novavpn.domain.model.AetherProtocol.MASQUE,
                    savedAtMs = now,
                    lastSuccessAtMs = now
                )
            ),
            lastKnownGoodEndpoint = "162.159.198.2:443",
            lastKnownGoodEndpointNetworkKey = key,
            lastKnownGoodEndpointSavedAtMs = now,
            lastSmartAutoDecisionReason = "old",
            localSocksPort = 10888,
            debugConnections = true
        )
        val reset = NetworkKnowledgeStore.resetAll(settings)
        assertTrue(reset.learnedMasqueCombos.isEmpty())
        assertTrue(reset.lastGoodConnections.isEmpty())
        assertTrue(reset.networkCacheFailureStates.isEmpty())
        assertEquals("", reset.lastKnownGoodEndpoint)
        assertEquals(0L, reset.lastKnownGoodEndpointSavedAtMs)
        assertEquals("", reset.lastSmartAutoDecisionReason)
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks(nowMs = now + 1_000L).isEmpty())
        // User settings preserved
        assertEquals(10888, reset.localSocksPort)
        assertTrue(reset.debugConnections)
    }
}
