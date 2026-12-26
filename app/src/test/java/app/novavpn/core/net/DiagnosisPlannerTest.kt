package app.novavpn.core.net

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosisPlannerTest {

    private fun baseNetProfile(
        quicReachable: Boolean = true,
        dnsPoisoned: Boolean = false,
        dohReachable: Boolean = true,
        tcpJitterStats: String? = null,
        ipv6Working: Boolean = true,
        tcp443: Boolean = true,
        probedMtu: Int? = null
    ) = NetworkProfile(
        operatorKey = "mobile|mci",
        atMs = 1_000L,
        udpOpen = quicReachable,
        udpScore = if (quicReachable) 4 else 0,
        quicReachable = quicReachable,
        h2Port = 443,
        h2LatencyMs = 95L,
        dnsPoisoned = dnsPoisoned,
        tcp443 = tcp443,
        dohReachable = dohReachable,
        dotReachable = false,
        tcpJitterStats = tcpJitterStats,
        ipv6Working = ipv6Working,
        probedMtu = probedMtu,
        notes = emptyList()
    )

    @Test
    fun `proposes temporary H2 override without 6h persistent mark when QUIC is unreachable`() {
        val current = VpnProfile(id = "1", name = "Test", masqueOverH2 = false)
        val findings = DiagnosisPlanner.plan(
            profile = baseNetProfile(quicReachable = false),
            currentProfile = current,
            probedMtu = null,
            recentConnects = emptyList()
        )
        val h3Finding = findings.first { it.id == "h3_blocked" }
        assertEquals(DiagnosticSeverity.WARNING, h3Finding.severity)
        val fix = h3Finding.fix
        assertNotNull(fix)
        assertFalse(fix!!.markH3Blocked6h)
        assertTrue(fix.modify(current).masqueOverH2)
    }

    @Test
    fun `gates DoH recommendation on actual DoH reachability`() {
        val currentPlain = VpnProfile(id = "1", name = "Test", dnsMode = DnsMode.PLAIN)
        val poisonedWithDoh = DiagnosisPlanner.plan(
            profile = baseNetProfile(dnsPoisoned = true, dohReachable = true),
            currentProfile = currentPlain,
            probedMtu = null,
            recentConnects = emptyList()
        ).first { it.id == "dns_poisoned" }
        assertEquals(DnsMode.DOH, poisonedWithDoh.fix!!.modify(currentPlain).dnsMode)

        val currentDoh = VpnProfile(
            id = "2",
            name = "Test",
            dnsMode = DnsMode.DOH,
            customDnsPrimary = "https://cloudflare-dns.com/dns-query"
        )
        val poisonedWithoutDoh = DiagnosisPlanner.plan(
            profile = baseNetProfile(dnsPoisoned = true, dohReachable = false),
            currentProfile = currentDoh,
            probedMtu = null,
            recentConnects = emptyList()
        ).first { it.id == "dns_poisoned" }
        assertEquals(DiagnosticSeverity.WARNING, poisonedWithoutDoh.severity)
        val fixedNoDoh = poisonedWithoutDoh.fix!!.modify(currentDoh)
        assertEquals(DnsMode.PLAIN, fixedNoDoh.dnsMode)
        assertEquals("1.1.1.1", fixedNoDoh.customDnsPrimary)
    }

    @Test
    fun `detects severe jitter or throttle and switches away from WireGuard with tighter H2 keepalive`() {
        val current = VpnProfile(
            id = "3",
            name = "WG",
            aetherProtocol = AetherProtocol.WIREGUARD,
            masqueOverH2 = false,
            pingIntervalSec = 10,
            pingFailureLimit = 3
        )
        val findings = DiagnosisPlanner.plan(
            profile = baseNetProfile(tcpJitterStats = "median=80ms max=900ms fail=1 THROTTLE"),
            currentProfile = current,
            probedMtu = null,
            recentConnects = emptyList()
        )
        val throttle = findings.first { it.id == "tcp_throttle" }
        val updated = throttle.fix!!.modify(current)
        assertEquals(AetherProtocol.MASQUE, updated.aetherProtocol)
        assertTrue(updated.masqueOverH2)
        assertEquals(5, updated.pingIntervalSec)
        assertEquals(2, updated.pingFailureLimit)
    }

    @Test
    fun `proposes measured MTU only when strictly below current profile MTU and disables broken IPv6`() {
        val current = VpnProfile(id = "4", name = "MTU", mtu = 1420, ipv6Enabled = true)
        val findings = DiagnosisPlanner.plan(
            profile = baseNetProfile(ipv6Working = false, tcp443 = true),
            currentProfile = current,
            probedMtu = 1360,
            recentConnects = listOf("fail: timeout", "fail: dropped", "fail: stalled")
        )
        val mtuFinding = findings.first { it.id == "mtu_tuning" }
        assertEquals(1360, mtuFinding.fix!!.modify(current).mtu)

        val v6Finding = findings.first { it.id == "ipv6_broken" }
        assertFalse(v6Finding.fix!!.modify(current).ipv6Enabled)

        val historyFinding = findings.first { it.id == "recent_connect_drops" }
        assertNull(historyFinding.fix)

        val appendix = DiagnosisPlanner.formatReportAppendix(
            findings = findings,
            recentConnects = listOf("fail: timeout"),
            engineDecisions = listOf("[fallback] h3 failed -> switched to H2")
        )
        assertTrue(appendix.contains("findings ("))
        assertTrue(appendix.contains("engine_decisions (1):"))
        assertTrue(appendix.contains("recent_connects (last 1):"))
    }

    @Test
    fun `mergeVerifiedFixedFindings marks fixed only when recheck passed and no actionable fix remains`() {
        val current = VpnProfile(id = "5", name = "FixTest", masqueOverH2 = false, ipv6Enabled = true)
        val initialFindings = DiagnosisPlanner.plan(
            profile = baseNetProfile(quicReachable = false, ipv6Working = false),
            currentProfile = current,
            probedMtu = null,
            recentConnects = emptyList(),
            h3AlreadyBlocked = false
        )
        val applied = initialFindings.filter { it.fix != null }
        val updated = current.copy(masqueOverH2 = true, ipv6Enabled = false)
        val replanned = DiagnosisPlanner.plan(
            profile = baseNetProfile(quicReachable = false, ipv6Working = false),
            currentProfile = updated,
            probedMtu = null,
            recentConnects = emptyList(),
            h3AlreadyBlocked = true
        )

        val verified = DiagnosisPlanner.mergeVerifiedFixedFindings(
            replanned = replanned,
            newlyApplied = applied,
            previouslyFixed = emptyList(),
            checkPassedById = mapOf("h3_blocked" to true, "ipv6_broken" to true)
        )
        assertTrue(verified.first { it.id == "h3_blocked" }.fixed)
        assertNull(verified.first { it.id == "h3_blocked" }.fix)
        assertTrue(verified.first { it.id == "ipv6_broken" }.fixed)

        val failedRecheck = DiagnosisPlanner.mergeVerifiedFixedFindings(
            replanned = replanned,
            newlyApplied = applied,
            previouslyFixed = emptyList(),
            checkPassedById = mapOf("h3_blocked" to false, "ipv6_broken" to true)
        )
        assertFalse(failedRecheck.first { it.id == "h3_blocked" }.fixed)
        assertTrue(failedRecheck.first { it.id == "ipv6_broken" }.fixed)
    }
}
