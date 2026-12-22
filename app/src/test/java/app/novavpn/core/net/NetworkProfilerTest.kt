package app.novavpn.core.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkProfilerTest {

    @Test
    fun `classifyUdpOpen and isH3NotViable handle Rightel, degraded, and MCI cases`() {
        // Rightel: 0/4 UDP, no QUIC -> UDP closed, H3 not viable
        assertFalse(NetworkProfiler.classifyUdpOpen(udpScore = 0, quicReachable = false))
        assertTrue(NetworkProfiler.isH3NotViable(udpScore = 0, quicReachable = false))

        // Degraded 1/4 UDP with no QUIC reply -> udpOpen = true, still H3 not viable
        assertTrue(NetworkProfiler.classifyUdpOpen(udpScore = 1, quicReachable = false))
        assertTrue(NetworkProfiler.isH3NotViable(udpScore = 1, quicReachable = false))

        // 2/4 UDP without QUIC -> udpOpen = true, but H3 not viable because quicReachable is false
        assertTrue(NetworkProfiler.classifyUdpOpen(udpScore = 2, quicReachable = false))
        assertTrue(NetworkProfiler.isH3NotViable(udpScore = 2, quicReachable = false))

        // MCI: QUIC Version Negotiation answered even with partial UDP -> H3 viable
        assertTrue(NetworkProfiler.classifyUdpOpen(udpScore = 1, quicReachable = true))
        assertFalse(NetworkProfiler.isH3NotViable(udpScore = 1, quicReachable = true))
        assertTrue(NetworkProfiler.classifyUdpOpen(udpScore = 0, quicReachable = true))
        assertFalse(NetworkProfiler.isH3NotViable(udpScore = 0, quicReachable = true))
    }

    @Test
    fun `isPoisonedAnswer detects Iranian filter IPs and private ranges`() {
        assertTrue(NetworkProfiler.isPoisonedAnswer("10.10.34.34"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("10.10.34.35"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("10.10.34.36"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("10.0.0.1"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("127.0.0.1"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("192.168.1.5"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("172.16.0.1"))
        assertTrue(NetworkProfiler.isPoisonedAnswer("172.31.255.254"))

        assertFalse(NetworkProfiler.isPoisonedAnswer("8.8.8.8"))
        assertFalse(NetworkProfiler.isPoisonedAnswer("1.1.1.1"))
        assertFalse(NetworkProfiler.isPoisonedAnswer("172.15.255.254"))
        assertFalse(NetworkProfiler.isPoisonedAnswer("172.32.0.1"))
        assertFalse(NetworkProfiler.isPoisonedAnswer("192.169.1.1"))
    }

    @Test
    fun `recommend skips H3 for Rightel-like profile and honors country flag`() {
        val rightel = NetworkProfile(
            operatorKey = "mobile|rightel",
            atMs = 1_000L,
            udpOpen = false,
            udpScore = 0,
            quicReachable = false,
            h2Port = 4500,
            h2LatencyMs = 301L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = listOf("udp_blocked")
        )

        val planNoCountry = NetworkProfiler.recommendPlan(rightel, hasCountry = false)
        assertEquals(CarrierChoice.H2, planNoCountry.carrier)
        assertFalse(planNoCountry.usePsiphon)
        assertEquals(4500, planNoCountry.firstPort)
        assertTrue(planNoCountry.reasonFa.contains("H2"))

        val planWithCountry = NetworkProfiler.recommendPlan(rightel, hasCountry = true)
        assertEquals(CarrierChoice.H2, planWithCountry.carrier)
        assertTrue(planWithCountry.usePsiphon)
        assertEquals(4500, planWithCountry.firstPort)
        assertTrue(planWithCountry.reasonFa.contains("Psiphon"))
    }

    @Test
    fun `recommend keeps H3 for MCI-like profile even when system DNS is poisoned`() {
        val mciPoisonedDns = NetworkProfile(
            operatorKey = "mobile|mci",
            atMs = 2_000L,
            udpOpen = true,
            udpScore = 3,
            quicReachable = true,
            h2Port = 443,
            h2LatencyMs = 95L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = listOf("dns_poisoned")
        )

        val plan = NetworkProfiler.recommendPlan(mciPoisonedDns, hasCountry = true)
        assertEquals(CarrierChoice.H3, plan.carrier)
        assertFalse(plan.usePsiphon)
        assertNull(plan.firstPort)
    }

    @Test
    fun `cache respects 10 minute TTL and clears on link switch`() {
        var now = 1_000_000L
        val profiler = NetworkProfiler(context = null, nowMs = { now })
        val sample = NetworkProfile(
            operatorKey = "mobile|rightel",
            atMs = now,
            udpOpen = false,
            udpScore = 0,
            quicReachable = false,
            h2Port = 4500,
            h2LatencyMs = 280L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = emptyList()
        )
        profiler.putCached(sample)

        // Fresh at +5m
        now += 5 * 60 * 1000L
        assertNotNull(profiler.cached("mobile|rightel"))

        // Expired at +10m
        now += 5 * 60 * 1000L
        assertTrue(NetworkProfiler.isCacheExpired(sample.atMs, now))
        assertNull(profiler.cached("mobile|rightel"))

        // Re-populate and verify cache survives mere handle churn (A7) and clears on explicit network_switch
        val refreshed = sample.copy(atMs = now)
        profiler.putCached(refreshed)
        profiler.onNetworkChanged(networkHandle = 101L, invalidateNow = false)
        assertNotNull(profiler.cached("mobile|rightel"))
        profiler.onLinkRecovered(networkHandle = 202L, reason = "handle_changed_on_recovery")
        assertNotNull(profiler.cached("mobile|rightel"))
        profiler.onLinkRecovered(networkHandle = 303L, reason = "network_switch")
        assertNull(profiler.cached("mobile|rightel"))
    }

    @Test
    fun `cache invalidates when SIM subId operator or transport context changes`() {
        var now = 1_000_000L
        var contextKey = "mobile|mci|subId=1|cellular"
        val profiler = NetworkProfiler(
            context = null,
            nowMs = { now },
            cacheContextProvider = { contextKey }
        )
        val sample = NetworkProfile(
            operatorKey = "mobile|mci",
            atMs = now,
            udpOpen = true,
            udpScore = 2,
            quicReachable = true,
            h2Port = 443,
            h2LatencyMs = 80L,
            dnsPoisoned = false,
            tcp443 = true,
            notes = emptyList()
        )
        profiler.putCached(sample)
        assertNotNull(profiler.cached("mobile|mci"))

        contextKey = "mobile|mci|subId=2|cellular"
        assertNull(profiler.cached("mobile|mci"))
        profiler.putCached(sample.copy(atMs = now))

        contextKey = "wifi|mci|subId=2|wifi"
        assertNull(profiler.cached("mobile|mci"))
    }

    @Test
    fun `DNS query builder and txid reply matcher work cleanly`() {
        val query = NetworkProfiler.buildDnsAQuery("example.com", txId = 0x4A21)
        assertEquals(0x4A.toByte(), query[0])
        assertEquals(0x21.toByte(), query[1])
        // Standard query RD=1, QDCOUNT=1
        assertEquals(0x01.toByte(), query[2])
        assertEquals(0x01.toByte(), query[5])

        val validReply = ByteArray(32).apply {
            this[0] = 0x4A
            this[1] = 0x21
            this[2] = 0x81.toByte() // QR = 1
        }
        assertTrue(NetworkProfiler.isValidDnsReply(validReply, 32, expectedTxId = 0x4A21))
        assertFalse(NetworkProfiler.isValidDnsReply(validReply, 32, expectedTxId = 0x9999))
        assertFalse(NetworkProfiler.isValidDnsReply(validReply, 11, expectedTxId = 0x4A21))
    }

    @Test
    fun `NTP builder and matcher validate 48-byte packets`() {
        val ntpReq = NetworkProfiler.buildNtpRequest()
        assertEquals(48, ntpReq.size)
        assertEquals(0x1B.toByte(), ntpReq[0])
        assertTrue(NetworkProfiler.isValidNtpReply(48))
        assertFalse(NetworkProfiler.isValidNtpReply(47))
    }

    @Test
    fun `QUIC grease packet and Version Negotiation matcher satisfy RFC framing`() {
        val dcid = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val pkt = NetworkProfiler.buildQuicGreasePacket(dcid)
        assertTrue(pkt.size >= 1200)
        assertTrue((pkt[0].toInt() and 0x80) != 0)
        assertEquals(0x1A.toByte(), pkt[1])
        assertEquals(0x2A.toByte(), pkt[2])
        assertEquals(0x3A.toByte(), pkt[3])
        assertEquals(0x4A.toByte(), pkt[4])
        assertEquals(8.toByte(), pkt[5])

        val vnReply = ByteArray(16).apply {
            this[0] = 0x80.toByte()
            this[1] = 0
            this[2] = 0
            this[3] = 0
            this[4] = 0
        }
        assertTrue(NetworkProfiler.isQuicVersionNegotiation(vnReply, 16))

        val nonVnReply = vnReply.copyOf().apply { this[1] = 1 }
        assertFalse(NetworkProfiler.isQuicVersionNegotiation(nonVnReply, 16))
        assertFalse(NetworkProfiler.isQuicVersionNegotiation(vnReply, 6))
    }

    @Test
    fun `formatPlainTextReport outputs machine-readable English diagnostic keys`() {
        val prof = NetworkProfile(
            operatorKey = "mobile|rightel",
            atMs = 1_700_000_000_000L,
            udpOpen = false,
            udpScore = 0,
            quicReachable = false,
            h2Port = 4500,
            h2LatencyMs = 301L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = listOf("udp_blocked"),
            probeLines = listOf(
                "udp_dns_1.1.1.1=FAIL",
                "quic_162.159.192.1=FAIL",
                "h2_best=4500 301ms",
                "dns_poisoned=true"
            )
        )
        val report = NetworkProfiler.formatPlainTextReport(prof, hasCountry = true)
        assertTrue(report.contains("operatorKey=mobile|rightel"))
        assertTrue(report.contains("udp_dns_1.1.1.1=FAIL"))
        assertTrue(report.contains("h2_best=4500 301ms"))
        assertTrue(report.contains("dns_poisoned=true"))
        assertTrue(report.contains("recommended_carrier=H2"))
        assertTrue(report.contains("recommended_psiphon=true"))
    }

    @Test
    fun `resolveH3Policy honors precedence between history, profile hints, hard failures, and manual choice`() {
        val now = 10_000_000_000L
        val opKey = "cell:mci"
        val profileQuicFalse = NetworkProfile(
            operatorKey = opKey,
            atMs = now,
            udpOpen = false,
            udpScore = 0,
            quicReachable = false,
            h2Port = 443,
            h2LatencyMs = 95L,
            dnsPoisoned = false,
            tcp443 = true,
            notes = emptyList()
        )
        val freshH3Combo = app.novavpn.domain.model.LearnedMasqueCombo(
            sni = "grok.com",
            masqueOverH2 = false,
            lastWorkedAtMs = now - 2 * 60 * 60 * 1000L,
            lastH3SuccessAtMs = now - 2 * 60 * 60 * 1000L, // 2h ago (< 24h)
            lastH3SimSubId = 3,
            lastH3Transport = "cellular",
            lastH3NetworkOperatorKey = opKey
        )

        // Fresh (<24h) H3 history on same operatorKey+SIM+transport overrides quic=false hint
        val dHistoryWins = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = freshH3Combo,
            operatorKey = opKey,
            simSubId = 3,
            transport = "cellular",
            nowMs = now
        )
        assertFalse(dHistoryWins.blockH3)
        assertTrue(dHistoryWins.disagreedWithHistory)
        assertEquals("profile disagrees with history", dHistoryWins.reason)

        // Different SIM or different transport does NOT override quic=false
        val dDiffSim = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = freshH3Combo,
            operatorKey = opKey,
            simSubId = 4,
            transport = "cellular",
            nowMs = now
        )
        assertTrue(dDiffSim.blockH3)
        assertFalse(dDiffSim.disagreedWithHistory)

        val dDiffTransport = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = freshH3Combo,
            operatorKey = opKey,
            simSubId = 3,
            transport = "wifi",
            nowMs = now
        )
        assertTrue(dDiffTransport.blockH3)

        // Stale (>= 24h) history never forces H3
        val staleH3Combo = freshH3Combo.copy(
            lastH3SuccessAtMs = now - app.novavpn.core.tun.LearnedComboPolicy.H3_FRESH_HISTORY_MS - 1_000L
        )
        val dStale = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = staleH3Combo,
            operatorKey = opKey,
            simSubId = 3,
            transport = "cellular",
            nowMs = now
        )
        assertTrue(dStale.blockH3)
        assertFalse(dStale.disagreedWithHistory)

        // Current hard failure or verifyTunnelTraffic failure wins over fresh history
        val dVerifyFail = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = freshH3Combo,
            operatorKey = opKey,
            simSubId = 3,
            transport = "cellular",
            nowMs = now,
            verifyTrafficFailed = true
        )
        assertTrue(dVerifyFail.blockH3)

        // Manual choice wins even if hard failure flagged
        val dManual = NetworkProfiler.resolveH3Policy(
            profile = profileQuicFalse,
            learnedCombo = freshH3Combo,
            operatorKey = opKey,
            simSubId = 3,
            transport = "cellular",
            nowMs = now,
            isManualChoice = true,
            verifyTrafficFailed = true
        )
        assertFalse(dManual.blockH3)
    }

    @Test
    fun `cache context key includes SIM subId, mobile network, transport, and operatorKey`() {
        val k1 = NetworkProfiler.buildCacheContextKey("cell:mci", 10L, "cellular", 1, "43211#13")
        val k2 = NetworkProfiler.buildCacheContextKey("cell:mci", 10L, "cellular", 2, "43211#13")
        val k3 = NetworkProfiler.buildCacheContextKey("cell:mci", 10L, "cellular", 1, "43211#20")
        val k4 = NetworkProfiler.buildCacheContextKey("wifi:home", 10L, "wifi", 1, "43211#13")
        assertTrue(setOf(k1, k2, k3, k4).size == 4)
    }

    @Test
    fun `D5 probe constants, TCP DNS framing, RTT median, and SmartAuto H2+Psiphon ordering satisfy spec`() {
        assertEquals(listOf(443, 4500, 4443, 8443, 500, 1701, 8095), NetworkProfiler.QUIC_CANDIDATE_PORTS)
        assertTrue(NetworkProfiler.QUIC_PROBE_MAX_CONCURRENCY <= 24)
        assertEquals(1_500L, NetworkProfiler.QUIC_PROBE_CAP_MS)
        assertEquals(5_000L, NetworkProfiler.TOTAL_CAP_MS)
        assertEquals(2_000, NetworkProfiler.IPV6_PROBE_TIMEOUT_MS)
        assertEquals("2606:4700:103::1", NetworkProfiler.H2_V6_TARGET_IP)
        assertEquals("www.chess.com", NetworkProfiler.H2_V6_SNI)
        assertEquals(listOf(80, 8080, 8443), NetworkProfiler.EXTRA_TCP_PORTS)

        val tcpFrame = NetworkProfiler.buildTcpDnsQueryFrame("example.com", 0x1234)
        val payloadLen = ((tcpFrame[0].toInt() and 0xFF) shl 8) or (tcpFrame[1].toInt() and 0xFF)
        assertEquals(tcpFrame.size - 2, payloadLen)
        assertEquals(35L, NetworkProfiler.computeMedianMs(listOf(120L, 20L, 35L)))

        val profWithCountry = app.novavpn.domain.model.VpnProfile(
            id = "sa",
            name = "Smart",
            routeChain = app.novavpn.domain.model.RouteChain.SMART_AUTO,
            exitCountryH3 = "DE"
        )
        val pool = app.novavpn.core.tun.SmartAutoScorer.buildCandidatePool(
            profile = profWithCountry,
            hasPsiphon = true,
            hasTor = true,
            isH3Blocked = true,
            skipWireGuard = true,
            operatorId = app.novavpn.domain.model.OperatorId.IRANCELL
        )
        assertFalse(pool.any { !it.masqueOverH2 && it.protocol == app.novavpn.domain.model.AetherProtocol.MASQUE })
        assertFalse(pool.any { it.protocol == app.novavpn.domain.model.AetherProtocol.WIREGUARD })
        assertEquals(app.novavpn.domain.model.RouteChain.AETHER_PSIPHON, pool.first().route)
        assertTrue(pool.first().masqueOverH2)
    }
}
