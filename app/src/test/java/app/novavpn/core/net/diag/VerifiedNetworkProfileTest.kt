package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.AntiFilterScopeKey
import app.novavpn.core.antifilter.GatewayProbeEntry
import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedNetworkProfileTest {

    private fun sampleProfile(
        quic: Boolean = false,
        udpScore: Int = 2,
        h2Port: Int? = 443,
        tcp443: Boolean = true,
        dot: Boolean = true,
        mtu: Int? = 1380
    ) = NetworkProfile(
        operatorKey = "irancell",
        atMs = 1_000L,
        udpOpen = udpScore > 0,
        udpScore = udpScore,
        quicReachable = quic,
        h2Port = h2Port,
        h2LatencyMs = if (h2Port != null) 120L else null,
        dnsPoisoned = false,
        tcp443 = tcp443,
        dohReachable = false,
        dotReachable = dot,
        ipv6Working = false,
        probedMtu = mtu,
        notes = emptyList()
    )

    @Test
    fun buildCandidates_skipsH3WhenQuicBlockedAndIncludesWhenOpen() {
        val blocked = VerifiedNetworkProfileEngine.buildCandidates(
            operatorId = OperatorId.IRANCELL,
            networkProfile = sampleProfile(quic = false),
            scanResult = null
        )
        assertFalse(blocked.any { it.id == "aether_h3" })
        assertTrue(blocked.any { it.id == "aether_h2" })
        assertTrue(blocked.any { it.id == "aether_psiphon" })
        assertTrue(blocked.any { it.id == "firefox" })
        assertTrue(blocked.any { it.id == "aether_firefox" })

        val open = VerifiedNetworkProfileEngine.buildCandidates(
            operatorId = OperatorId.MCI,
            networkProfile = sampleProfile(quic = true),
            scanResult = null
        )
        assertTrue(open.any { it.id == "aether_h3" })
    }

    @Test
    fun saveLoadTtlAndNeedsReverify_workCorrectly() {
        val now = 10_000L
        val vp = VerifiedNetworkProfile(
            scopeKey = "op|irancell|cellular",
            operatorId = OperatorId.IRANCELL,
            operatorDisplayNameFa = "ایرانسل",
            chain = RouteChain.AETHER_PSIPHON,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            dnsMode = DnsMode.PLAIN,
            mtu = 1400,
            connectMs = 420L,
            score = 92,
            verifiedAtMs = now
        )
        val stored = VerifiedNetworkProfileStore.saveInMap(emptyMap(), vp)
        assertNotNull(VerifiedNetworkProfileStore.loadValidFromMap(stored, vp.scopeKey, now + 1_000L))
        assertNull(
            VerifiedNetworkProfileStore.loadValidFromMap(
                stored,
                vp.scopeKey,
                now + VerifiedNetworkProfile.DEFAULT_TTL_MS + 1L
            )
        )
        val flagged = VerifiedNetworkProfileStore.markNeedsReverifyInMap(stored, vp.scopeKey)
        assertTrue(flagged[vp.scopeKey]?.needsReverify == true)
    }

    @Test
    fun prioritizeWithVerifiedProfile_winsOverPresetUnlessManualOrFlagged() {
        val now = 50_000L
        val items = listOf("h2", "wg", "psiphon")
        val vp = VerifiedNetworkProfile(
            scopeKey = "op|irancell|cellular",
            chain = RouteChain.AETHER_PSIPHON,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            verifiedAtMs = now
        )
        val prioritized = VerifiedNetworkProfileEngine.prioritizeWithVerifiedProfile(
            items = items,
            verifiedProfile = vp,
            manualOverride = false,
            nowMs = now
        ) { item, profile -> item == "psiphon" && profile.chain == RouteChain.AETHER_PSIPHON }
        assertEquals(listOf("psiphon", "h2", "wg"), prioritized)

        val manual = VerifiedNetworkProfileEngine.prioritizeWithVerifiedProfile(
            items = items,
            verifiedProfile = vp,
            manualOverride = true,
            nowMs = now
        ) { item, profile -> item == "psiphon" && profile.chain == RouteChain.AETHER_PSIPHON }
        assertEquals(items, manual)

        val needsReverify = VerifiedNetworkProfileEngine.prioritizeWithVerifiedProfile(
            items = items,
            verifiedProfile = vp.copy(needsReverify = true),
            manualOverride = false,
            nowMs = now
        ) { item, profile -> item == "psiphon" && profile.chain == RouteChain.AETHER_PSIPHON }
        assertEquals(items, needsReverify)
    }

    @Test
    fun compactReportAndThrottleAndDotStability_populateWithoutUnknowns() {
        val prof = sampleProfile(quic = true, h2Port = null, tcp443 = false, dot = true, mtu = 1360)
        val scan = AntiFilterScanResult(
            scope = AntiFilterScopeKey.from("irancell", 1, "cellular"),
            scannedAtMs = 1_000L,
            durationMs = 2_000L,
            viaTunnel = false,
            gateways = listOf(GatewayProbeEntry(host = "162.159.198.1", port = 443, rttMs = 90L)),
            quicReachable = null,
            probedMtu = null
        )
        assertTrue(VerifiedNetworkProfileEngine.detectMomentaryThrottle(prof, scan))
        val dnsEval = VerifiedNetworkProfileEngine.evaluateDnsRemedies(prof, previousDotReachable = false)
        assertTrue(dnsEval.dotUnstable)

        val appendix = CompactReportFormatter.formatAppendix(
            lastSessionRoute = "AETHER",
            lastSessionCarrier = "MASQUE",
            speed = null,
            scanResult = scan,
            networkProfile = prof,
            dotUnstable = dnsEval.dotUnstable,
            bestDnsRemedy = dnsEval.bestRemedyFa,
            momentaryThrottle = true,
            summaryLinesFa = listOf("خط ۱", "خط ۲", "خط ۳")
        )
        assertTrue(appendix.contains("quic=true"))
        assertTrue(appendix.contains("mtu=1360"))
        assertTrue(appendix.contains("dot=ناپایدار"))
        assertTrue(appendix.contains("احتمال throttle لحظه‌ای"))
        assertFalse(appendix.contains("mtu=unknown"))
        assertFalse(appendix.contains("quic=null"))
    }
}
