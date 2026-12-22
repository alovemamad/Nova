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
        assertTrue(LearnedComboPolicy.isPlainH3Blocked(saved[netKey], now + 3_000L))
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
}
