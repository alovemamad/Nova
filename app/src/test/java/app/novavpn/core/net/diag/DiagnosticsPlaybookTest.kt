package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.AntiFilterScopeKey
import app.novavpn.core.antifilter.DnsScanSummary
import app.novavpn.core.antifilter.GatewayProbeEntry
import app.novavpn.core.net.H3DataplaneState
import app.novavpn.core.net.MtuOverhead
import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W4: Pure Kotlin unit tests covering real MCI/Rightel log scenarios for Round 11 DiagnosticsPlaybook.
 */
class DiagnosticsPlaybookTest {

    private val scope = AntiFilterScopeKey(operatorKey = "mci", simId = "1", transport = "cellular")
    private val nowMs = 1_700_000_000_000L

    private fun baseProfile(
        opKey: String = "mci",
        quic: Boolean = true,
        dnsPoisoned: Boolean = false,
        doh: Boolean = true,
        dot: Boolean = true,
        tcp443: Boolean = true,
        rttMedianMs: Long? = 180L,
        h2V6Reachable: Boolean? = false,
        ipv6Working: Boolean = false,
        plainH3Failed: Boolean = false
    ) = NetworkProfile(
        operatorKey = opKey,
        atMs = nowMs,
        udpOpen = true,
        udpScore = 3,
        quicReachable = quic,
        h2Port = 443,
        h2LatencyMs = 210L,
        dnsPoisoned = dnsPoisoned,
        tcp443 = tcp443,
        dohReachable = doh,
        dotReachable = dot,
        ipv6Working = ipv6Working,
        notes = emptyList(),
        h2V6Reachable = h2V6Reachable,
        rttMedianMs = rttMedianMs,
        plainH3Failed = plainH3Failed
    )

    @Test
    fun scenarioA_mciQuicOpenPlainH3Fails_emitsH3DataplaneNeedsViaFirst() {
        val learned = LearnedMasqueCombo(
            sni = "chatgpt.com",
            masqueOverH2 = false,
            plainH3BlockedUntilMs = nowMs + 60_000L,
            lastH3PlainFailAtMs = nowMs - 10_000L,
            lastHandshakeVia = "DE"
        )
        val plan = DiagnosticsPlaybook.evaluate(
            PlaybookInput(
                operatorId = OperatorId.MCI,
                operatorKey = "mci",
                networkProfile = baseProfile(opKey = "mci", quic = true, plainH3Failed = true),
                learnedCombo = learned,
                nowMs = nowMs
            )
        )
        assertTrue(plan.causes.contains(PlaybookCause.H3_DATAPLANE_NEEDS_VIA))
        assertFalse(plan.causes.contains(PlaybookCause.QUIC_BLOCKED))
        val firstRemedy = plan.remedies.first()
        assertFalse(firstRemedy.masqueOverH2)
        assertEquals("DE", firstRemedy.handshakeVia)
        assertEquals(MtuOverhead.QUIC_H3_CAP_MTU, plan.effectiveMtuCap)
        assertEquals(RouteChain.FIREFOX, plan.remedies.last().routeChain)
        assertTrue(plan.remedies.last().isFirefoxFallback)
    }

    @Test
    fun scenarioB_rightelQuicDead_emitsH2AndH2PsiphonWithoutH3() {
        val plan = DiagnosticsPlaybook.evaluate(
            PlaybookInput(
                operatorId = OperatorId.RIGHTEL,
                operatorKey = "rightel",
                networkProfile = baseProfile(opKey = "rightel", quic = false),
                requestedExitCountry = "DE",
                nowMs = nowMs
            )
        )
        assertTrue(plan.causes.contains(PlaybookCause.QUIC_BLOCKED))
        val primaryRemedies = plan.remedies.filterNot { it.isFirefoxFallback }
        assertTrue(primaryRemedies.any { it.routeChain == RouteChain.AETHER && it.masqueOverH2 })
        assertTrue(primaryRemedies.any { it.routeChain == RouteChain.AETHER_PSIPHON && it.masqueOverH2 })
        assertTrue(primaryRemedies.none { it.protocol == AetherProtocol.MASQUE && !it.masqueOverH2 })
    }

    @Test
    fun scenarioC_rttMedian1107_enablesSlowNetworkModeAndSkipsMarks() {
        val plan = DiagnosticsPlaybook.evaluate(
            PlaybookInput(
                operatorId = OperatorId.MCI,
                operatorKey = "mci",
                networkProfile = baseProfile(opKey = "mci", rttMedianMs = 1107L),
                nowMs = nowMs
            )
        )
        assertTrue(plan.causes.contains(PlaybookCause.NETWORK_VERY_SLOW))
        assertTrue(plan.slowNetworkMode)
        assertEquals(2, plan.timeoutMultiplier)
        assertTrue(plan.skipSuspiciousAndBlockedMarks)
        assertNotNull(plan.userNoticeFa)
        assertTrue(plan.mainCauseTextFa().contains("1107ms"))
    }

    @Test
    fun scenarioD_ipv6GatewayTrafficFail_forcesIpv4OnlyAndFiltersV6() {
        val scan = AntiFilterScanResult(
            scope = scope,
            scannedAtMs = nowMs,
            durationMs = 2_000L,
            viaTunnel = false,
            gateways = listOf(
                GatewayProbeEntry(host = "2606:4700:103::1", port = 8443, rttMs = 90L, isIpv6 = true),
                GatewayProbeEntry(host = "162.159.198.1", port = 443, rttMs = 150L, isIpv6 = false)
            ),
            quicReachable = true
        )
        val plan = DiagnosticsPlaybook.evaluate(
            PlaybookInput(
                operatorId = OperatorId.MCI,
                operatorKey = "mci",
                networkProfile = baseProfile(opKey = "mci", quic = true, h2V6Reachable = false, ipv6Working = true),
                scanResult = scan,
                v6GatewayTrafficFailed = true,
                nowMs = nowMs
            )
        )
        assertTrue(plan.causes.contains(PlaybookCause.IPV6_DATAPLANE_BAD))
        assertTrue(plan.ipv4Only)
        assertTrue(plan.filteredGateways.none { it.isIpv6 })
        assertEquals(1, plan.filteredGateways.size)
        assertEquals("162.159.198.1:443", plan.filteredGateways.first().endpoint)
    }

    @Test
    fun scenarioE_summaryNeverWritesRemedyAsMainProblem() {
        val scan = AntiFilterScanResult(
            scope = scope,
            scannedAtMs = nowMs,
            durationMs = 1_500L,
            viaTunnel = false,
            dns = DnsScanSummary(poisoned = true, dohReachable = false, dotReachable = false, directUdpDnsOk = true),
            quicReachable = true
        )
        val plan = DiagnosticsPlaybook.evaluate(
            PlaybookInput(
                operatorId = OperatorId.MCI,
                operatorKey = "mci",
                networkProfile = baseProfile(
                    opKey = "mci",
                    quic = true,
                    dnsPoisoned = true,
                    doh = false,
                    dot = false,
                    rttMedianMs = 1107L,
                    plainH3Failed = true
                ),
                scanResult = scan,
                nowMs = nowMs
            )
        )
        val lines = plan.buildSummaryLinesFa(
            appliedActionFa = "H3 با handshake از DE",
            actionDurationMs = 12_000L,
            outcomeFa = "وصل شد"
        )
        val causeLine = lines.first()
        assertTrue(causeLine.startsWith("علت:"))
        assertFalse(causeLine.contains("UDP مستقیم 1.1.1.1"))
        assertTrue(causeLine.contains("DNS مسموم"))
        assertTrue(causeLine.contains("DoH/DoT بسته"))
        assertTrue(causeLine.contains("1107ms"))
        assertTrue(lines[1].startsWith("اقدام: H3 با handshake از DE"))
        assertEquals("نتیجه: وصل شد", lines[2])
    }

    @Test
    fun w5_realH3DataplaneAndTempH3LockOverride() {
        // Direct QUIC probe with no MASQUE tunnel history MUST remain UNKNOWN (never OK)
        assertEquals(
            H3DataplaneState.UNKNOWN,
            DiagnosticsPlaybook.computeRealH3Dataplane(null, nowMs)
        )
        // Plain H3 fail + H3+via success MUST report FAIL for plain H3 data-plane
        val viaOnlyCombo = LearnedMasqueCombo(
            sni = "chatgpt.com",
            masqueOverH2 = false,
            lastH3PlainFailAtMs = nowMs - 5_000L,
            lastH3SuccessAtMs = nowMs - 1_000L,
            lastH3ViaSuccessAtMs = nowMs - 1_000L,
            lastHandshakeVia = "DE"
        )
        assertEquals(H3DataplaneState.FAIL, DiagnosticsPlaybook.computeRealH3Dataplane(viaOnlyCombo, nowMs))
        assertTrue(DiagnosticsPlaybook.hasFreshH3ViaSuccess(viaOnlyCombo, nowMs))

        // H3-locked profile (masqueOverH2 = false) on MCI with open QUIC & failed plain H3 -> temp override
        assertTrue(
            DiagnosticsPlaybook.shouldTemporarilyOverrideH3Lock(
                profileMasqueOverH2 = false,
                quicReachable = true,
                plainH3Failed = true,
                operatorId = OperatorId.MCI
            )
        )
        // Non-locked H2 profile should not trigger H3 lock override
        assertFalse(
            DiagnosticsPlaybook.shouldTemporarilyOverrideH3Lock(
                profileMasqueOverH2 = true,
                quicReachable = true,
                plainH3Failed = true,
                operatorId = OperatorId.MCI
            )
        )
    }
}
