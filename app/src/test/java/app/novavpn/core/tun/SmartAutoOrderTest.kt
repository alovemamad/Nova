package app.novavpn.core.tun

import app.novavpn.core.net.diag.VerifiedNetworkProfileEngine
import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartAutoOrderTest {

    @Test
    fun mciWithQuicOpenAndPlainH3Blocked_putsH3WithHandshakeViaFirstAndWgLast() {
        val profile = VpnProfile(id = "test", name = "Test", routeChain = RouteChain.SMART_AUTO)
        val pool = SmartAutoScorer.buildCandidatePool(
            profile = profile,
            hasPsiphon = true,
            hasTor = true,
            isH3Blocked = true,
            skipWireGuard = false,
            operatorId = OperatorId.MCI,
            quicReachable = true,
            preferH3WithVia = true,
            handshakeViaCountry = "US",
            isH3ViaBlocked = false,
            wgDataPlaneVerified = false
        )
        val first = pool.first()
        assertEquals(RouteChain.AETHER, first.route)
        assertEquals(AetherProtocol.MASQUE, first.protocol)
        assertFalse(first.masqueOverH2)
        assertEquals("US", first.handshakeVia)

        val wgIndex = pool.indexOfFirst { it.protocol == AetherProtocol.WIREGUARD }
        val h2Index = pool.indexOfFirst { it.masqueOverH2 && it.route == RouteChain.AETHER }
        assertTrue(wgIndex > h2Index)
    }

    @Test
    fun plainH3BlockKey_doesNotBlockH3WithHandshakeViaAndPersistsLastVia() {
        val now = 100_000L
        val netKey = "mobile|mci"
        val blockedPlain = LearnedComboPolicy.markPlainH3Blocked(emptyMap(), netKey, now)
        val combo = blockedPlain[netKey]
        assertTrue(LearnedComboPolicy.isPlainH3Blocked(combo, now + 1_000L))
        assertFalse(LearnedComboPolicy.isHandshakeViaBlocked(combo, netKey, now + 1_000L))

        val saved = LearnedComboPolicy.recordSuccess(
            existing = blockedPlain,
            networkOperatorKey = netKey,
            spec = MasqueAttemptSpec(sni = "grok.com", masqueOverH2 = false, handshakeVia = "US"),
            nowMs = now + 2_000L
        )
        assertEquals("US", saved[netKey]?.lastHandshakeVia)
        assertFalse(LearnedComboPolicy.isPlainH3Blocked(saved[netKey], now + 3_000L))
        assertEquals(0L, saved[netKey]?.h3BlockedUntilMs)
        assertEquals(0L, saved[netKey]?.plainH3BlockedUntilMs)
        assertFalse(LearnedComboPolicy.isHandshakeViaBlocked(saved[netKey], netKey, now + 3_000L))
    }

    @Test
    fun wgSessionFailure_blocksWithin30MinutesAndExpiresAfter() {
        val now = 500_000L
        val netKey = "mobile|mci_test_wg"
        LearnedComboPolicy.clearWgFailuresInSession(netKey)
        assertFalse(LearnedComboPolicy.isWgBlockedInSession(netKey, now))
        LearnedComboPolicy.markWgFailedInSession(netKey, now)
        assertTrue(LearnedComboPolicy.isWgBlockedInSession(netKey, now + 60_000L))
        assertFalse(LearnedComboPolicy.isWgBlockedInSession(netKey, now + LearnedComboPolicy.WG_SESSION_BLOCK_TTL_MS + 1L))
        LearnedComboPolicy.clearWgFailuresInSession(netKey)
    }

    @Test
    fun verifiedProfileBuilder_includesHandshakeViaAndPlainH3WhenQuicOpen() {
        val netProf = NetworkProfile(
            operatorKey = "mci",
            atMs = 1L,
            udpOpen = true,
            udpScore = 4,
            quicReachable = true,
            h2Port = 443,
            h2LatencyMs = 80L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = emptyList()
        )
        val candidates = VerifiedNetworkProfileEngine.buildCandidates(
            operatorId = OperatorId.MCI,
            networkProfile = netProf,
            scanResult = null,
            lastHandshakeViaCountry = "NL"
        )
        assertTrue(candidates.any { it.handshakeVia == "NL" && !it.masqueOverH2 })
        assertTrue(candidates.any { it.handshakeVia == "US" && !it.masqueOverH2 })
        assertTrue(candidates.any { it.handshakeVia.isBlank() && !it.masqueOverH2 && it.id == "aether_h3" })
    }

    @Test
    fun h6_quicOpenNeverEmitsH3BlockedAndH2SuspiciousSuppressesSwitchH2() {
        val scope = app.novavpn.core.antifilter.AntiFilterScopeKey.from("mci", 1, "cellular")
        val quicOpenScan = app.novavpn.core.antifilter.AntiFilterScanResult(
            scope = scope,
            scannedAtMs = 1_000L,
            durationMs = 200L,
            viaTunnel = false,
            quicReachable = true,
            h3StunOpenerOk = false
        )
        val openRemedies = app.novavpn.core.antifilter.AntiFilterDiagnosis.diagnoseRemedies(
            scan = quicOpenScan,
            ctx = app.novavpn.core.antifilter.RemedyContext(lastHandshakeViaCountry = "NL")
        )
        assertFalse(openRemedies.any { it.cause == app.novavpn.core.antifilter.AntiFilterCause.H3_BLOCKED })
        assertFalse(openRemedies.any { it.kind == app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON })
        val first = openRemedies.first()
        assertEquals(app.novavpn.core.antifilter.AntiFilterCause.H3_DATAPLANE_BLOCKED, first.cause)
        assertEquals(app.novavpn.core.antifilter.RemedyKind.ENABLE_HANDSHAKE_VIA, first.kind)
        assertEquals("NL", first.params["country"])

        val quicClosedScan = quicOpenScan.copy(quicReachable = false, h3StunOpenerOk = false)
        val now = 200_000L
        val netKey = "mobile|mci_h2_susp"
        LearnedComboPolicy.clearH2Suspicious(netKey)
        LearnedComboPolicy.markH2Suspicious(netKey, now)
        assertTrue(LearnedComboPolicy.isH2Suspicious(netKey, now + 10_000L))
        assertFalse(LearnedComboPolicy.isH2Suspicious(netKey, now + LearnedComboPolicy.H2_SUSPICIOUS_TTL_MS + 1L))

        val suppressed = app.novavpn.core.antifilter.AntiFilterDiagnosis.diagnoseRemedies(
            scan = quicClosedScan,
            ctx = app.novavpn.core.antifilter.RemedyContext(
                h2Suspicious = LearnedComboPolicy.isH2Suspicious(netKey, now + 10_000L)
            )
        )
        assertFalse(suppressed.any { it.kind == app.novavpn.core.antifilter.RemedyKind.SWITCH_H2_PSIPHON })
        LearnedComboPolicy.clearH2Suspicious(netKey)
    }

    @Test
    fun a8_resolveFinalizedTunMtuUsesFinalizedCarrier() {
        assertEquals(1280, app.novavpn.service.NovaVpnService.resolveFinalizedTunMtu(RouteChain.AETHER, AetherProtocol.MASQUE, false))
        assertEquals(1500, app.novavpn.service.NovaVpnService.resolveFinalizedTunMtu(RouteChain.AETHER, AetherProtocol.MASQUE, true))
        assertEquals(1500, app.novavpn.service.NovaVpnService.resolveFinalizedTunMtu(RouteChain.PSIPHON_ONLY, AetherProtocol.MASQUE, false))
        assertEquals(1500, app.novavpn.service.NovaVpnService.resolveFinalizedTunMtu(RouteChain.AETHER_PSIPHON, AetherProtocol.MASQUE, true))
    }

    @Test
    fun h5_dnsPoisonedNeverOverridesMainProblemSummary() {
        val dnsOnly = listOf(
            app.novavpn.core.net.diag.UnifiedDiagFinding(
                id = "prof_dns_poisoned",
                stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.NETWORK_PROFILE,
                titleFa = "DNS جعلی",
                causeFa = "DNS سیستم پاسخ جعلی برمی‌گرداند",
                evidence = "10.10.34.35",
                measuredValue = "poisoned=true",
                severity = app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN,
                suggestedFixFa = "DNS درون تونل"
            )
        )
        val summaryOnlyDns = app.novavpn.core.net.diag.UnifiedDiagnosticsSummaryBuilder.build(emptyList(), dnsOnly)
        assertEquals(app.novavpn.core.net.diag.UnifiedDiagStepStatus.WARN, summaryOnlyDns.severity)
        assertEquals("DNS سیستم پاسخ جعلی برمی‌گرداند", summaryOnlyDns.mainProblemFa)

        val withRealFail = dnsOnly + app.novavpn.core.net.diag.UnifiedDiagFinding(
            id = "h3_dataplane_blocked",
            stepId = app.novavpn.core.net.diag.UnifiedDiagStepId.NETWORK_PROFILE,
            titleFa = "H3 با handshake از طریق Psiphon",
            causeFa = "داده مستقیم H3 عبور نمی‌کند",
            evidence = "quic=true",
            measuredValue = "via=US",
            severity = app.novavpn.core.net.diag.UnifiedDiagStepStatus.FAIL,
            suggestedFixFa = "اعمال"
        )
        val summaryWithReal = app.novavpn.core.net.diag.UnifiedDiagnosticsSummaryBuilder.build(emptyList(), withRealFail)
        assertEquals("داده مستقیم H3 عبور نمی‌کند", summaryWithReal.mainProblemFa)
    }
}
