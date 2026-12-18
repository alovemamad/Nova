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

        // Re-populate and verify invalidation on network handle change
        val refreshed = sample.copy(atMs = now)
        profiler.putCached(refreshed)
        profiler.onNetworkChanged(networkHandle = 101L, invalidateNow = false)
        assertNotNull(profiler.cached("mobile|rightel"))
        profiler.onLinkRecovered(networkHandle = 202L, reason = "handle_changed_on_recovery")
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
}
