package app.novavpn.core.tun

import app.novavpn.core.net.ConnectivityHelper
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class MasqueFallbackLadderTest {

    @Test
    fun `buildSequence orders learned combo first, then fallback SNIs on H2, then H3, then dual and v6 when global IPv6 exists`() {
        val profile = VpnProfile(
            id = "m1",
            name = "Masque",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        val fallback = listOf("chatgpt.com", "www.cloudflare.com", "consumer-masque.cloudflareclient.com")

        val noV6Seq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = fallback,
            hasGlobalIpv6 = false,
            learnedCombo = null
        )
        assertEquals(
            listOf(
                MasqueAttemptSpec("chatgpt.com", masqueOverH2 = true, MasqueIpVersion.V4),
                MasqueAttemptSpec("www.cloudflare.com", masqueOverH2 = true, MasqueIpVersion.V4),
                MasqueAttemptSpec("consumer-masque.cloudflareclient.com", masqueOverH2 = true, MasqueIpVersion.V4),
                MasqueAttemptSpec("chatgpt.com", masqueOverH2 = false, MasqueIpVersion.V4),
                MasqueAttemptSpec("www.cloudflare.com", masqueOverH2 = false, MasqueIpVersion.V4),
                MasqueAttemptSpec("consumer-masque.cloudflareclient.com", masqueOverH2 = false, MasqueIpVersion.V4)
            ),
            noV6Seq
        )

        val withV6AndLearned = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = fallback,
            hasGlobalIpv6 = true,
            learnedCombo = LearnedMasqueCombo("chatgpt.com", masqueOverH2 = true, ipVersion = MasqueIpVersion.V6)
        )
        // Learned V6 comes first, followed by H2 v4 list, H3 v4 list, and remaining --dual (V6 is deduplicated)
        assertEquals(MasqueAttemptSpec("chatgpt.com", masqueOverH2 = true, MasqueIpVersion.V6), withV6AndLearned.first())
        assertTrue(withV6AndLearned.contains(MasqueAttemptSpec("chatgpt.com", masqueOverH2 = true, MasqueIpVersion.DUAL)))
        assertEquals(8, withV6AndLearned.size)
    }

    @Test
    fun `nextOnDropOrStall rotates to next step and marks fresh scan`() {
        val profile = VpnProfile(
            id = "m2",
            name = "Reverse",
            routeChain = RouteChain.PSIPHON_REVERSE,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        val fallback = listOf("chatgpt.com", "www.cloudflare.com")
        val first = MasqueAttemptSpec("chatgpt.com", masqueOverH2 = true, MasqueIpVersion.V4, useFreshScan = false)

        val second = MasqueFallbackLadder.nextOnDropOrStall(
            current = first,
            profile = profile,
            fallbackList = fallback,
            hasGlobalIpv6 = true
        )
        // Reverse routes keep h2 (no H3 carrier alternation) and move to next SNI
        assertEquals("www.cloudflare.com", second.sni)
        assertTrue(second.masqueOverH2)
        assertEquals(MasqueIpVersion.V4, second.ipVersion)
        assertTrue(second.useFreshScan)

        val third = MasqueFallbackLadder.nextOnDropOrStall(
            current = second,
            profile = profile,
            fallbackList = fallback,
            hasGlobalIpv6 = true
        )
        assertEquals(MasqueIpVersion.DUAL, third.ipVersion)
        assertTrue(third.useFreshScan)
    }

    @Test
    fun `LearnedComboPolicy clears entry after 2 consecutive failures`() {
        val spec = MasqueAttemptSpec("chatgpt.com", masqueOverH2 = true, MasqueIpVersion.V4)
        val key = "mobile|mci"
        var map = LearnedComboPolicy.recordSuccess(emptyMap(), key, spec, nowMs = 1_000L)
        assertEquals(0, map[key]?.consecutiveFailures)

        // Mismatched failure does not penalize the learned combo
        map = LearnedComboPolicy.recordFailure(map, key, MasqueAttemptSpec("other.com", false, MasqueIpVersion.V4))
        assertEquals(0, map[key]?.consecutiveFailures)

        // First matching failure increments counter
        map = LearnedComboPolicy.recordFailure(map, key, spec)
        assertEquals(1, map[key]?.consecutiveFailures)

        // Second matching failure clears the learned combo
        map = LearnedComboPolicy.recordFailure(map, key, spec)
        assertNull(map[key])
    }

    @Test
    fun `isGlobalIpv6Address accepts global unicast and rejects link-local, loopback, ULA, and IPv4`() {
        assertTrue(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("2001:4860:4860::8888")))
        assertTrue(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("2606:4700:4700::1111")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("fe80::1")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("::1")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("fc00::1")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("fd12:3456:789a::1")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("ff02::1")))
        assertFalse(ConnectivityHelper.isGlobalIpv6Address(InetAddress.getByName("1.1.1.1")))
    }
}
