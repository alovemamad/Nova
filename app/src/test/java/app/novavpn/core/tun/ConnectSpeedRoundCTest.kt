package app.novavpn.core.tun

import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.net.H3EndpointOutcome
import app.novavpn.core.net.H3MultiSampleReport
import app.novavpn.core.net.H3ProbeState
import app.novavpn.core.net.TunnelTrafficEndpointProber
import app.novavpn.core.net.TunnelTrafficProbeResponse
import app.novavpn.core.net.diag.DiagnosticReportBuilder
import app.novavpn.core.net.diag.DiagnosticsPlaybook
import app.novavpn.core.net.diag.NetworkKnowledgeStore
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.RouteChain
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Unit tests covering:
 * - C6: soft budget extension (30s -> 50s once on handoff progress)
 * - C6: TRANSIENT_EXIT_READ detection (no mark, preserves last_good)
 * - C6: parallel dual TrafficCheck with 1 failure + 1 success -> returns success
 * - D4: centralized RouteTimeoutBudgets table
 * - D1/D3: compact redacted report (no IPs) & median ETA from last 5 successes
 */
class ConnectSpeedRoundCTest {

    @Before
    fun setUp() {
        DiagnosticReportBuilder.clearForTests()
        NetworkKnowledgeStore.clearRegistryForTests()
    }

    @Test
    fun c1_handoffProgressExtendsBudgetOnceFrom30sTo50s() {
        assertEquals(
            RouteTimeoutBudgets.STAGE_PSIPHON_UP,
            RouteTimeoutBudgets.detectHandoffProgressStage("psiphon in DE is up on 127.0.0.1:41234")
        )
        assertEquals(
            RouteTimeoutBudgets.STAGE_QUIC_HANDSHAKE_HELPER,
            RouteTimeoutBudgets.detectHandoffProgressStage("QUIC handshake done through the helper in 3.2s")
        )
        assertEquals(
            RouteTimeoutBudgets.STAGE_CONNECT_IP_200,
            RouteTimeoutBudgets.detectHandoffProgressStage("connect-ip status: 200 OK")
        )
        assertNull(RouteTimeoutBudgets.detectHandoffProgressStage("dialing gateway..."))

        val (firstBudget, firstExt) = RouteTimeoutBudgets.extendBudgetIfEligible(
            currentBudgetMs = RouteTimeoutBudgets.H3_VIA_INITIAL_MS,
            alreadyExtended = false,
            progressStage = RouteTimeoutBudgets.STAGE_PSIPHON_UP
        )
        assertEquals(RouteTimeoutBudgets.H3_VIA_EXTENDED_MS, firstBudget)
        assertTrue(firstExt)

        // Second progress line must NOT extend again
        val (secondBudget, secondExt) = RouteTimeoutBudgets.extendBudgetIfEligible(
            currentBudgetMs = firstBudget,
            alreadyExtended = firstExt,
            progressStage = RouteTimeoutBudgets.STAGE_CONNECT_IP_200
        )
        assertEquals(RouteTimeoutBudgets.H3_VIA_EXTENDED_MS, secondBudget)
        assertTrue(secondExt)
    }

    @Test
    fun c2_exitLocationCouldNotBeRead_classifiedAsTransientWithNoMark() {
        assertTrue(RouteTimeoutBudgets.isTransientExitReadError("ERROR: the exit location could not be read"))
        assertTrue(RouteTimeoutBudgets.isTransientExitReadError("Exit location could not be read after handoff"))
        assertFalse(RouteTimeoutBudgets.isTransientExitReadError("connection refused"))
        assertFalse(RouteTimeoutBudgets.isTransientExitReadError(null))
        // Ensure zero marks created
        assertTrue(NetworkKnowledgeStore.snapshotActiveMarks().isEmpty())
    }

    @Test
    fun c4_parallelTrafficCheck_oneFailureOneSuccess_returnsSuccess() = runBlocking {
        val prober = TunnelTrafficEndpointProber { _, _, endpoint, _ ->
            if (endpoint.label.contains("gstatic")) {
                delay(40)
                Result.failure(IOException("timeout"))
            } else {
                delay(15)
                Result.success(TunnelTrafficProbeResponse(statusCode = 200, latencyMs = 110))
            }
        }
        val engine = DiagnosticsEngine()
        val result = engine.verifyTunnelTraffic(
            socksPort = 10808,
            auth = null,
            route = "AETHER",
            endpointProber = prober,
            maxAttemptsPerEndpoint = 1,
            fastFailOnFirstTimeout = true,
            parallelFirstSuccess = true
        )
        assertTrue("Expected success when 1.1.1.1/cdn-cgi/trace wins", result.isSuccess)
        assertEquals(110, result.getOrNull())
    }

    @Test
    fun d4_centralizedRouteTimeoutBudgetsTable() {
        assertEquals(10_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.AETHER, AetherProtocol.MASQUE, false, hasHandshakeVia = false, quicDead = true))
        assertEquals(30_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.AETHER, AetherProtocol.MASQUE, false, hasHandshakeVia = true, quicDead = false))
        assertEquals(20_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.AETHER, AetherProtocol.MASQUE, true, hasHandshakeVia = false))
        assertEquals(40_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.AETHER_PSIPHON, AetherProtocol.MASQUE, true, hasHandshakeVia = false))
        assertEquals(10_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.AETHER, AetherProtocol.WIREGUARD, false, hasHandshakeVia = false))
        assertEquals(10_000L, RouteTimeoutBudgets.budgetMsFor(RouteChain.FIREFOX, AetherProtocol.MASQUE, true, hasHandshakeVia = false))
        assertEquals(60_000L, RouteTimeoutBudgets.TOTAL_AUTO_CAP_MS)
        assertEquals(30_000L, LastGoodConnectionPolicy.H3_VIA_BUDGET_MS)
        assertEquals(20_000L, LastGoodConnectionPolicy.H2_BUDGET_MS)
    }

    @Test
    fun d1_d3_compactReportRedactsIpsAndComputesMedianEtaFromLastFiveSuccesses() {
        val now = 1_750_000_000_000L
        val key = "mobile|mci"
        listOf(12_000L, 14_000L, 18_000L, 20_000L, 16_000L).forEach { ms ->
            DiagnosticReportBuilder.recordAttempt(key, "AETHER", "h3+via", ms, ok = true, timestampMs = now)
        }
        // Median of [12k, 14k, 16k, 18k, 20k] = 16000ms
        assertEquals(16_000L, DiagnosticReportBuilder.medianEtaMs(key))

        val stageText = RouteTimeoutBudgets.formatStageMessageFa(RouteTimeoutBudgets.ConnectStage.HANDSHAKE, 16_000L)
        assertTrue(stageText.contains("دست‌دادن"))
        assertTrue(stageText.contains("16s"))
        val retryText = RouteTimeoutBudgets.formatRetryMessageFa(2)
        assertFalse(retryText.contains("H3", ignoreCase = true))
        assertFalse(retryText.contains("SNI", ignoreCase = true))
        assertFalse(retryText.contains("Psiphon", ignoreCase = true))

        DiagnosticReportBuilder.recordAttempt(
            networkKey = key,
            route = "AETHER",
            carrier = "h3",
            durationMs = 5_000L,
            ok = false,
            failReason = "dial 162.159.198.2:443 failed",
            timestampMs = now
        )
        DiagnosticReportBuilder.recordProbeReport(
            H3MultiSampleReport(
                okCount = 3,
                totalCount = 8,
                h2FallbackCount = 2,
                timeoutCount = 3,
                state = H3ProbeState.PARTIAL,
                perEndpoint = mapOf("www.google.com:443" to H3EndpointOutcome.H3_OK),
                ratio = 0.375,
                samples = emptyList()
            )
        )
        val report = DiagnosticReportBuilder.buildCompactReport(
            operatorKey = key,
            lastGood = LastGoodConnection(
                route = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                handshakeVia = "DE",
                gatewayEndpoint = "162.159.198.9:4443",
                savedAtMs = now - 120_000L,
                lastSuccessAtMs = now - 120_000L
            ),
            appVersion = "1.2.3",
            aetherVersion = "1.0.0",
            nowMs = now,
            marksOverride = listOf(
                NetworkKnowledgeStore.KnowledgeMarkRecord(
                    key = key,
                    kind = NetworkKnowledgeStore.KIND_PLAIN_H3,
                    source = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
                    timestampMs = now - 60_000L,
                    sampleCount = 1,
                    ttlMs = 30L * 60_000L,
                    expiresAtMs = now + 29L * 60_000L
                )
            )
        )
        assertTrue(report.lines().size in 6..30)
        assertFalse("Report must never leak IPv4", report.contains("162.159.198"))
        assertTrue(report.contains("net=mobile|mci"))
        assertTrue(report.contains("probe_h3=3/8 state=PARTIAL"))
        assertTrue(report.contains("mark=plainH3"))
        assertTrue(report.contains("last_good=AETHER/h3 via=DE"))
        assertNotNull(report)
    }
}
