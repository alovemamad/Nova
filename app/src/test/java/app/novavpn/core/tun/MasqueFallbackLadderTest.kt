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

    @Test
    fun `stepping from H3 to H2 omits --handshake-via on the H2 step while keeping it on H3`() {
        val tempRoot = java.nio.file.Files.createTempDirectory("ladder-h3-h2").toFile()
        try {
            val h3Profile = VpnProfile(
                id = "h3-exit",
                name = "H3 Exit",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                masqueSni = "chatgpt.com",
                exitCountryH3 = "DE"
            )
            val fallback = listOf("chatgpt.com")
            val seq = MasqueFallbackLadder.buildSequence(
                profile = h3Profile,
                fallbackList = fallback,
                hasGlobalIpv6 = false,
                learnedCombo = null
            )
            // H2 comes first, then H3
            val h2Spec = seq.first { it.masqueOverH2 }
            val h3Spec = seq.first { !it.masqueOverH2 }

            val h3Args = app.novavpn.core.process.AetherCoreAdapter.buildTunnelArgs(
                nativeDir = tempRoot,
                workDir = tempRoot,
                socksBindAddress = "127.0.0.1:24808",
                httpBindAddress = null,
                profile = h3Spec.applyToProfile(h3Profile),
                settings = app.novavpn.domain.model.AppSettings(),
                useFreshScan = h3Spec.useFreshScan,
                extraArgs = emptyList(),
                routeChain = RouteChain.AETHER
            )
            val h2Args = app.novavpn.core.process.AetherCoreAdapter.buildTunnelArgs(
                nativeDir = tempRoot,
                workDir = tempRoot,
                socksBindAddress = "127.0.0.1:24808",
                httpBindAddress = null,
                profile = h2Spec.applyToProfile(h3Profile),
                settings = app.novavpn.domain.model.AppSettings(),
                useFreshScan = h2Spec.useFreshScan,
                extraArgs = emptyList(),
                routeChain = RouteChain.AETHER
            )
            assertTrue(h3Args.containsAll(listOf("--handshake-via", "DE", "--native-lib-dir", tempRoot.absolutePath)))
            assertFalse(h2Args.contains("--handshake-via"))
            assertFalse(h2Args.contains("--native-lib-dir"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `unstable combo after 3 dead events in 10m demotes H3+exit and prioritizes H3 without handshake-via then expires after 30m`() {
        val netOpKey = "mobile|mci"
        var now = 1_000_000L
        var map = emptyMap<String, LearnedMasqueCombo>()

        repeat(2) {
            val (next, becameUnstable) = LearnedComboPolicy.recordDeadTunnelEvent(
                existing = map,
                networkOperatorKey = netOpKey,
                carrier = "h3",
                sni = "chatgpt.com",
                exitCountry = "DE",
                masqueOverH2 = false,
                nowMs = now
            )
            map = next
            assertFalse(becameUnstable)
            now += 60_000L
        }

        // 3rd dead event within 10 minutes marks combo unstable for 30 minutes
        val (unstableMap, becameUnstable3) = LearnedComboPolicy.recordDeadTunnelEvent(
            existing = map,
            networkOperatorKey = netOpKey,
            carrier = "h3",
            sni = "chatgpt.com",
            exitCountry = "DE",
            masqueOverH2 = false,
            nowMs = now
        )
        assertTrue(becameUnstable3)
        assertEquals("DE", LearnedComboPolicy.hasActiveUnstableExit(unstableMap, netOpKey, now + 1_000L))

        val h3ExitProfile = VpnProfile(
            id = "h3-de",
            name = "H3 DE",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chatgpt.com",
            exitCountryH3 = "DE"
        )
        val seqDuringCooldown = MasqueFallbackLadder.buildSequence(
            profile = h3ExitProfile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = unstableMap[netOpKey],
            networkOperatorKey = netOpKey,
            nowMs = now + 5_000L
        )
        // Step 1 tries H3 without --handshake-via before H2 / alt SNIs
        val first = seqDuringCooldown.first()
        assertFalse(first.masqueOverH2)
        assertTrue(first.suppressExitCountryH3)
        assertEquals("", first.applyToProfile(h3ExitProfile).exitCountryH3)

        // After 30m cooldown expires, unstable flag is gone
        assertNull(LearnedComboPolicy.hasActiveUnstableExit(unstableMap, netOpKey, now + LearnedComboPolicy.UNSTABLE_COOLDOWN_MS + 1L))

        // Manual clearUnstableForNetwork immediately clears unstable state
        val cleared = LearnedComboPolicy.clearUnstableForNetwork(unstableMap, netOpKey)
        assertNull(LearnedComboPolicy.hasActiveUnstableExit(cleared, netOpKey, now + 1_000L))
    }
}

