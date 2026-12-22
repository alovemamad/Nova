package app.novavpn.core.profilebuilder

import app.novavpn.core.net.NetworkProfile
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBuilderTest {

    @Test
    fun matrix_capsAt24AndIncludesH3AutoSniWithHandshakeVia() {
        val netProf = NetworkProfile(
            operatorKey = "mobile|mci",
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
        val matrix = ProfileBuilder.buildCandidateMatrix(
            operatorId = OperatorId.MCI,
            networkProfile = netProf,
            lastHandshakeViaCountry = "NL",
            hasPsiphon = true
        )
        assertTrue(matrix.isNotEmpty())
        assertTrue(matrix.size <= ProfileBuilder.MAX_CANDIDATES)
        val first = matrix.first()
        assertEquals(RouteChain.AETHER, first.routeChain)
        assertEquals(AetherProtocol.MASQUE, first.protocol)
        assertFalse(first.masqueOverH2)
        assertEquals("", first.sni)
        assertEquals("NL", first.handshakeVia)
        assertEquals(1280, first.mtu)
        assertTrue(matrix.any { !it.masqueOverH2 && it.sni.isEmpty() && it.handshakeVia == "US" })
    }

    @Test
    fun chooseBestCandidate_prefersStable3Of3AndFastest() {
        val h2FastUnstable = ProfileBuilderOutcome(
            candidate = ProfileBuilderCandidate(id = "h2", labelFa = "H2", masqueOverH2 = true, mtu = 1500),
            ok = true,
            connectMs = 4_000L,
            httpsOkCount = 3,
            httpsTargetCount = 3,
            stable10s = false
        )
        val h3SlowStable = ProfileBuilderOutcome(
            candidate = ProfileBuilderCandidate(id = "h3_slow", labelFa = "H3 slow", masqueOverH2 = false, mtu = 1280),
            ok = true,
            connectMs = 14_000L,
            httpsOkCount = 3,
            httpsTargetCount = 3,
            stable10s = true
        )
        val h3FastStable = ProfileBuilderOutcome(
            candidate = ProfileBuilderCandidate(id = "h3_fast", labelFa = "H3 fast", masqueOverH2 = false, handshakeVia = "US", mtu = 1280),
            ok = true,
            connectMs = 11_200L,
            httpsOkCount = 3,
            httpsTargetCount = 3,
            stable10s = true
        )
        val winner = ProfileBuilder.chooseBestCandidate(listOf(h2FastUnstable, h3SlowStable, h3FastStable))
        assertNotNull(winner)
        assertEquals("h3_fast", winner!!.candidate.id)
    }

    @Test
    fun nextProfileName_appendsSuffixOnCollision() {
        assertEquals("مناسب همراه اول", ProfileBuilder.nextProfileName("همراه اول", emptyList()))
        assertEquals(
            "مناسب همراه اول 2",
            ProfileBuilder.nextProfileName("همراه اول", listOf("سریع", "مناسب همراه اول"))
        )
        assertEquals(
            "مناسب همراه اول 3",
            ProfileBuilder.nextProfileName("همراه اول", listOf("مناسب همراه اول", "مناسب همراه اول 2"))
        )
    }

    @Test
    fun toVpnProfile_sets1280ForH3And1500ForH2AndCopiesHandshakeVia() {
        val h3Prof = ProfileBuilder.toVpnProfile(
            name = "مناسب همراه اول",
            winner = ProfileBuilderCandidate(
                id = "h3",
                labelFa = "H3",
                masqueOverH2 = false,
                sni = "",
                handshakeVia = "US",
                mtu = 1500
            )
        )
        assertEquals(1280, h3Prof.mtu)
        assertEquals("US", h3Prof.exitCountryH3)
        assertFalse(h3Prof.masqueOverH2)

        val h2Prof = ProfileBuilder.toVpnProfile(
            name = "مناسب رایتل",
            winner = ProfileBuilderCandidate(
                id = "h2",
                labelFa = "H2",
                masqueOverH2 = true,
                sni = "chatgpt.com",
                handshakeVia = "",
                mtu = 1500
            )
        )
        assertEquals(1500, h2Prof.mtu)
        assertTrue(h2Prof.masqueOverH2)
    }
}
