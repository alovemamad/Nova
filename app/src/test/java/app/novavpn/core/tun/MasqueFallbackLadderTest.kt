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
            learnedCombo = LearnedMasqueCombo("chatgpt.com", masqueOverH2 = true, ipVersion = MasqueIpVersion.V6),
            h2V6DataPlaneOk = true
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
            hasGlobalIpv6 = true,
            h2V6DataPlaneOk = true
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
            hasGlobalIpv6 = true,
            h2V6DataPlaneOk = true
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
                exitCountry = "DE"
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
            exitCountry = "DE"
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
        assertEquals("", first.applyToProfile(h3ExitProfile).exitCountry)

        // After 30m cooldown expires, unstable flag is gone
        assertNull(LearnedComboPolicy.hasActiveUnstableExit(unstableMap, netOpKey, now + LearnedComboPolicy.UNSTABLE_COOLDOWN_MS + 1L))

        // Manual clearUnstableForNetwork immediately clears unstable state
        val cleared = LearnedComboPolicy.clearUnstableForNetwork(unstableMap, netOpKey)
        assertNull(LearnedComboPolicy.hasActiveUnstableExit(cleared, netOpKey, now + 1_000L))
    }

    @Test
    fun `30m plainH3 block flag skips plain H3 per networkOperatorKey, expires after 30m, and leaves other operators untouched`() {
        val now = 1_750_000_000_000L
        val rightelKey = "mobile|rightel"
        val mciKey = "mobile|mci"

        assertEquals(30L * 60L * 1000L, LearnedComboPolicy.H3_BLOCKED_COOLDOWN_MS)
        val blockedMap = LearnedComboPolicy.markH3Blocked(
            existing = emptyMap(),
            networkOperatorKey = rightelKey,
            nowMs = now
        )
        assertTrue(LearnedComboPolicy.isH3Blocked(blockedMap, rightelKey, now + 1_000L))
        assertFalse(LearnedComboPolicy.isH3Blocked(blockedMap, mciKey, now + 1_000L))

        val profile = VpnProfile(
            id = "rightel-de",
            name = "Rightel DE",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chatgpt.com",
            exitCountry = "DE"
        )

        val rightelSeq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = blockedMap[rightelKey],
            networkOperatorKey = rightelKey,
            nowMs = now + 60_000L
        )
        assertTrue("Rightel with active H3 block must skip all plain H3 attempts", rightelSeq.none { !it.masqueOverH2 && it.handshakeVia.isBlank() })
        assertTrue("All H2 steps with exit country DE must route via Psiphon", rightelSeq.filter { it.masqueOverH2 }.all { it.usesPsiphon })

        val mciSeq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = blockedMap[mciKey],
            networkOperatorKey = mciKey,
            nowMs = now + 60_000L
        )
        assertFalse("MCI must keep H3 first", mciSeq.first().masqueOverH2)

        // After 30 minutes, H3 block expires automatically and H3 is retried
        val expiredAt = now + LearnedComboPolicy.H3_BLOCKED_COOLDOWN_MS + 1L
        assertFalse(LearnedComboPolicy.isH3Blocked(blockedMap, rightelKey, expiredAt))
        val afterExpirySeq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com"),
            hasGlobalIpv6 = false,
            learnedCombo = blockedMap[rightelKey],
            networkOperatorKey = rightelKey,
            nowMs = expiredAt
        )
        assertFalse(afterExpirySeq.first().masqueOverH2)
    }

    @Test
    fun `exit country rejects plain H2 learned combo and never emits H2 step without Psiphon`() {
        val now = 1_750_000_000_000L
        val netOpKey = "mobile|rightel"
        val plainH2Learned = app.novavpn.domain.model.LearnedMasqueCombo(
            sni = "www.cloudflare.com",
            masqueOverH2 = true,
            usesPsiphon = false,
            consecutiveFailures = 0,
            lastWorkedAtMs = now - 5_000L
        )
        val profile = VpnProfile(
            id = "de-h2",
            name = "DE H2",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com",
            exitCountry = "DE"
        )
        val seq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = true,
            learnedCombo = plainH2Learned,
            networkOperatorKey = netOpKey,
            nowMs = now
        )
        assertTrue(
            "Every H2 step with exit country DE must enable usesPsiphon",
            seq.filter { it.masqueOverH2 }.all { it.usesPsiphon }
        )
        assertEquals(RouteChain.AETHER_PSIPHON, seq.first { it.masqueOverH2 }.applyToProfile(profile).routeChain)
    }

    @Test
    fun `MCI preset orders H3 stun+quic-v2 first, H2 IPv6 www_chess_com only when v6 exists, H2 v4 next, WireGuard last`() {
        val profile = VpnProfile(
            id = "mci-auto",
            name = "MCI Default",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        val seqWithV6 = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = true,
            learnedCombo = null,
            operatorId = app.novavpn.domain.model.OperatorId.MCI,
            h2V6DataPlaneOk = true
        )
        assertEquals("grok.com", seqWithV6[0].sni)
        assertFalse(seqWithV6[0].masqueOverH2)
        assertEquals(MasqueIpVersion.V4, seqWithV6[0].ipVersion)
        assertEquals("stun", seqWithV6[0].opener)

        assertEquals("grok.com", seqWithV6[1].sni)
        assertFalse(seqWithV6[1].masqueOverH2)
        assertEquals("quic-v2", seqWithV6[1].opener)

        val h2V6ChessIdx = seqWithV6.indexOfFirst {
            it.sni == "www.chess.com" && it.masqueOverH2 && it.ipVersion == MasqueIpVersion.V6
        }
        val lastH2V4Idx = seqWithV6.indexOfLast {
            it.masqueOverH2 && it.ipVersion == MasqueIpVersion.V4
        }
        val wireGuardIdx = seqWithV6.indexOfFirst {
            it.protocolOverride == AetherProtocol.WIREGUARD
        }
        assertTrue("H2 IPv6 www.chess.com must exist when hasGlobalIpv6=true and h2V6DataPlaneOk=true", h2V6ChessIdx > 1)
        assertTrue("All H2 IPv4 steps must precede H2 IPv6 www.chess.com on MCI", lastH2V4Idx < h2V6ChessIdx)
        assertEquals("WireGuard must be the very last rung on MCI", seqWithV6.lastIndex, wireGuardIdx)

        val seqWithoutV6DataPlane = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = true,
            learnedCombo = null,
            operatorId = app.novavpn.domain.model.OperatorId.MCI,
            h2V6DataPlaneOk = false
        )
        assertFalse(
            "H2 IPv6 www.chess.com must be skipped when h2V6DataPlaneOk=false",
            seqWithoutV6DataPlane.any { it.ipVersion == MasqueIpVersion.V6 }
        )

        val seqWithoutV6 = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
            hasGlobalIpv6 = false,
            learnedCombo = null,
            operatorId = app.novavpn.domain.model.OperatorId.MCI
        )
        assertFalse(
            "H2 IPv6 www.chess.com must be skipped when hasGlobalIpv6=false",
            seqWithoutV6.any { it.ipVersion == MasqueIpVersion.V6 }
        )
        assertEquals(AetherProtocol.WIREGUARD, seqWithoutV6.last().protocolOverride)
    }

    @Test
    fun `MCI preset never overwrites user custom SNI and learned combo still wins`() {
        val customProfile = VpnProfile(
            id = "mci-custom",
            name = "Custom SNI",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "my-private-sni.example"
        )
        val seqCustom = MasqueFallbackLadder.buildSequence(
            profile = customProfile,
            fallbackList = listOf("grok.com", "www.chess.com"),
            hasGlobalIpv6 = false,
            learnedCombo = null,
            operatorId = app.novavpn.domain.model.OperatorId.MCI
        )
        assertEquals("my-private-sni.example", seqCustom.first().sni)

        val defaultProfile = customProfile.copy(masqueSni = "chatgpt.com")
        val learnedH2 = LearnedMasqueCombo(
            sni = "spotify.com",
            masqueOverH2 = true,
            ipVersion = MasqueIpVersion.V4,
            consecutiveFailures = 0,
            lastWorkedAtMs = 1_000L
        )
        val seqLearned = MasqueFallbackLadder.buildSequence(
            profile = defaultProfile,
            fallbackList = listOf("grok.com", "spotify.com"),
            hasGlobalIpv6 = false,
            learnedCombo = learnedH2,
            operatorId = app.novavpn.domain.model.OperatorId.MCI
        )
        assertEquals("spotify.com", seqLearned.first().sni)
        assertTrue(seqLearned.first().masqueOverH2)
    }

    @Test
    fun `Irancell preset places early WireGuard rung right after first H3 attempt`() {
        val profile = VpnProfile(
            id = "mtn-auto",
            name = "Irancell",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )
        val seq = MasqueFallbackLadder.buildSequence(
            profile = profile,
            fallbackList = listOf("chatgpt.com", "www.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = null,
            operatorId = app.novavpn.domain.model.OperatorId.IRANCELL
        )
        assertFalse("First attempt on Irancell must be H3", seq[0].masqueOverH2)
        assertEquals("chatgpt.com", seq[0].sni)
        assertEquals(
            "Second attempt on Irancell must be early WireGuard",
            AetherProtocol.WIREGUARD,
            seq[1].protocolOverride
        )
    }
}
