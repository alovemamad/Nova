package app.novavpn.core.net

import app.novavpn.core.tun.AutoSelectConfig
import app.novavpn.core.tun.AutoSelectPolicy
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Round6PoliciesTest {

    @Test
    fun mtuOverheadSubtractsPerTransportAndCapsH3() {
        val h3 = MtuOverhead.effectiveTunnelMtu(1500, AetherProtocol.MASQUE, masqueOverH2 = false)
        val h2 = MtuOverhead.effectiveTunnelMtu(1500, AetherProtocol.MASQUE, masqueOverH2 = true)
        val wg = MtuOverhead.effectiveTunnelMtu(1500, AetherProtocol.WIREGUARD, masqueOverH2 = false)
        assertTrue(h3 <= MtuOverhead.QUIC_H3_CAP_MTU)
        assertTrue(h2 > h3)
        assertEquals(1420, wg)
    }

    @Test
    fun findBestPathMtuUsesBinarySearch() = runBlocking {
        val found = MtuOverhead.findBestPathMtu(low = 1200, high = 1500) { mtu -> mtu <= 1360 }
        assertTrue(found in 1352..1360)
    }

    @Test
    fun autoSelectHysteresisRequiresThirtyPercentImprovementAndBlocksDuringDownload() {
        assertFalse(
            AutoSelectPolicy.shouldSwitchForSpeed(
                currentLatencyMs = 200L,
                candidateLatencyMs = 150L, // only 25% faster
                hasActiveDownload = false
            )
        )
        assertTrue(
            AutoSelectPolicy.shouldSwitchForSpeed(
                currentLatencyMs = 200L,
                candidateLatencyMs = 140L, // 30% faster
                hasActiveDownload = false
            )
        )
        assertFalse(
            AutoSelectPolicy.shouldSwitchForSpeed(
                currentLatencyMs = 200L,
                candidateLatencyMs = 50L,
                hasActiveDownload = true
            )
        )
    }

    @Test
    fun autoSelectPickFailoverRespectsExclusionsAndMaxAttempts() {
        val p1 = VpnProfile(id = "p1", name = "P1", exitCountryH3 = "US")
        val p2 = VpnProfile(id = "p2", name = "P2", exitCountryH3 = "IR")
        val p3 = VpnProfile(id = "p3", name = "P3", exitCountryH3 = "DE")
        val cfg = AutoSelectConfig(excludedCountries = setOf("IR"), maxFailoverAttempts = 2)
        val latencies = mapOf("p1" to 90L, "p2" to 40L, "p3" to 120L)

        val picked = AutoSelectPolicy.pickFailoverCandidate(
            profiles = listOf(p1, p2, p3),
            probeLatenciesMs = latencies,
            failedProfileId = "p1",
            alreadyTriedIds = emptySet(),
            config = cfg
        )
        assertEquals("p3", picked?.id)

        val exhausted = AutoSelectPolicy.pickFailoverCandidate(
            profiles = listOf(p1, p2, p3),
            probeLatenciesMs = latencies,
            failedProfileId = "p1",
            alreadyTriedIds = setOf("a", "b"),
            config = cfg
        )
        assertNull(exhausted)
    }

    @Test
    fun dnsCatalogFiltersSpecialIpsAndRanksByLatency() {
        assertTrue(DnsResolverCatalog.isSpecialIp("127.0.0.1"))
        assertTrue(DnsResolverCatalog.isSpecialIp("192.168.1.1"))
        assertTrue(DnsResolverCatalog.isSpecialIp("10.0.0.5"))
        assertFalse(DnsResolverCatalog.isSpecialIp("1.1.1.1"))

        val ranked = DnsResolverCatalog.rankResults(
            listOf(
                DnsResolverProbeResult("10.0.0.1", "Private", 5L, true),
                DnsResolverProbeResult("8.8.8.8", "Google", 80L, true),
                DnsResolverProbeResult("1.1.1.1", "Cloudflare", 35L, true),
                DnsResolverProbeResult("9.9.9.9", "Quad9", null, false)
            )
        )
        assertEquals(listOf("1.1.1.1", "8.8.8.8", "9.9.9.9"), ranked.map { it.ip })
        assertTrue(DnsResolverCatalog.buildDnsQuery("example.com").size > 12)
    }
}
