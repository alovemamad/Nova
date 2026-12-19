package app.novavpn.core.process

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CoreAdapterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildArgsFor(
        profile: VpnProfile,
        settings: AppSettings = AppSettings(),
        routeChain: RouteChain = profile.routeChain,
        extraArgs: List<String> = emptyList()
    ): List<String> {
        val nativeDir = tempFolder.newFolder()
        val workDir = tempFolder.newFolder()
        return AetherCoreAdapter.buildTunnelArgs(
            nativeDir = nativeDir,
            workDir = workDir,
            socksBindAddress = "127.0.0.1:24808",
            httpBindAddress = null,
            profile = profile,
            settings = settings,
            useFreshScan = false,
            extraArgs = extraArgs,
            routeChain = routeChain
        )
    }

    @Test
    fun `Part1 SNI rules emit --masque-sni cleanly and never emit --masque-sni-list`() {
        // 1. sni empty & list empty -> no --masque-sni and no --masque-sni-list
        val emptyArgs = buildArgsFor(
            profile = VpnProfile(id = "1", name = "Empty", masqueSni = ""),
            settings = AppSettings(sniFallbackList = emptyList())
        )
        assertFalse(emptyArgs.contains("--masque-sni"))
        assertFalse(emptyArgs.contains("--masque-sni-list"))

        // 2. sni = "auto" + masqueSniList = "a.com,b.com" -> ["--masque-sni", "a.com,b.com"]
        val autoWithList = buildArgsFor(
            profile = VpnProfile(id = "2", name = "Auto", masqueSni = "auto", masqueSniList = "a.com,b.com")
        )
        assertEquals("a.com,b.com", autoWithList[autoWithList.indexOf("--masque-sni") + 1])
        assertFalse(autoWithList.contains("--masque-sni-list"))

        // 3. sni = "base" -> ["--masque-sni", "www.cloudflare.com"]
        val baseSni = buildArgsFor(
            profile = VpnProfile(id = "3", name = "Base", masqueSni = "base", masqueSniList = "a.com")
        )
        assertEquals("www.cloudflare.com", baseSni[baseSni.indexOf("--masque-sni") + 1])
        assertFalse(baseSni.contains("--masque-sni-list"))

        // 4. sni = "chatgpt.com" + masqueSniList = "a.com,b.com" -> ["--masque-sni", "chatgpt.com"] (list ignored)
        val explicitSingle = buildArgsFor(
            profile = VpnProfile(id = "4", name = "Chat", masqueSni = "chatgpt.com", masqueSniList = "a.com,b.com")
        )
        assertEquals("chatgpt.com", explicitSingle[explicitSingle.indexOf("--masque-sni") + 1])
        assertFalse(explicitSingle.contains("--masque-sni-list"))

        // 5. extraArgs contains ["--masque-sni-list", "x.com,y.com"] -> migrated to ["--masque-sni", "x.com,y.com"]
        var migratedNotice: String? = null
        val directMigrated = AetherCoreAdapter.buildMasqueSniArgs(
            profileSni = "chatgpt.com",
            profileList = "",
            extraArgs = listOf("--masque-sni-list", "x.com,y.com", "--verbose"),
            onMigratedLegacyFlag = { migratedNotice = it }
        )
        assertEquals(listOf("--masque-sni", "x.com,y.com"), directMigrated)
        assertTrue(migratedNotice != null)

        val migratedExtra = buildArgsFor(
            profile = VpnProfile(id = "5", name = "LegacyExtra", masqueSni = "chatgpt.com"),
            extraArgs = listOf("--masque-sni-list", "x.com,y.com", "--verbose")
        )
        assertTrue(migratedExtra.containsAll(listOf("--masque-sni", "x.com,y.com")))
        assertFalse(migratedExtra.contains("--masque-sni-list"))
        assertTrue(migratedExtra.contains("--verbose"))

        // 6. extraArgs contains ["--masque-sni", "z.com"] -> no duplicate SNI added
        val explicitExtra = buildArgsFor(
            profile = VpnProfile(id = "6", name = "ExplicitExtra", masqueSni = "chatgpt.com"),
            extraArgs = listOf("--masque-sni", "z.com")
        )
        assertEquals(1, explicitExtra.count { it == "--masque-sni" })
        assertEquals("z.com", explicitExtra[explicitExtra.indexOf("--masque-sni") + 1])
        assertFalse(explicitExtra.contains("chatgpt.com"))
        assertFalse(explicitExtra.contains("--masque-sni-list"))

        // 7. Comma list containing "auto" strips "auto"
        val csvWithAuto = buildArgsFor(
            profile = VpnProfile(id = "7", name = "CsvAuto", masqueSni = "a.com,auto,b.com")
        )
        assertEquals("a.com,b.com", csvWithAuto[csvWithAuto.indexOf("--masque-sni") + 1])
        assertFalse(csvWithAuto.contains("--masque-sni-list"))
    }

    @Test
    fun `clearAetherStateCacheFiles deletes stale connection and SNI files but preserves aether toml`() {
        val workDir = tempFolder.newFolder("cache-clear")
        val configFile = File(workDir, "aether.toml").apply { writeText("key = 'val'\n") }
        val lastConn = File(workDir, "lastconn").apply { writeText("162.159.192.1:443") }
        val lastConnExt = File(workDir, "aether.toml.lastconn").apply { writeText("old") }
        val lastSni = File(workDir, "last_sni").apply { writeText("old.example.com") }

        AetherCoreAdapter.clearAetherStateCacheFiles(workDir)
        assertTrue(configFile.exists())
        assertFalse(lastConn.exists())
        assertFalse(lastConnExt.exists())
        assertFalse(lastSni.exists())
    }

    @Test
    fun `Part2 exitCountryH3 emits handshake-via and native-lib-dir only on IPv4 or dual H3 MASQUE routes`() {
        val nativeDir = tempFolder.newFolder("jni-exit")
        val workDir = tempFolder.newFolder("work-exit")

        // MASQUE + H3 + exitCountryH3 = "de" -> emits --handshake-via DE --native-lib-dir <nativeDir>
        val h3Args = AetherCoreAdapter.buildTunnelArgs(
            nativeDir = nativeDir,
            workDir = workDir,
            socksBindAddress = "127.0.0.1:24808",
            httpBindAddress = null,
            profile = VpnProfile(
                id = "h3-de",
                name = "H3 DE",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                exitCountryH3 = "de"
            ),
            settings = AppSettings(),
            useFreshScan = false,
            extraArgs = emptyList(),
            routeChain = RouteChain.AETHER
        )
        assertTrue(h3Args.containsAll(listOf("--handshake-via", "DE")))
        assertTrue(h3Args.containsAll(listOf("--native-lib-dir", nativeDir.absolutePath)))

        // With H2 -> omitted
        val h2Args = buildArgsFor(
            VpnProfile(
                id = "h2-de",
                name = "H2 DE",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                exitCountryH3 = "de"
            )
        )
        assertFalse(h2Args.contains("--handshake-via"))
        assertFalse(h2Args.contains("--native-lib-dir"))

        // With IPv6-only -> omitted
        val v6Args = buildArgsFor(
            VpnProfile(
                id = "v6-de",
                name = "V6 DE",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                ipv4Enabled = false,
                ipv6Enabled = true,
                exitCountryH3 = "de"
            )
        )
        assertFalse(v6Args.contains("--handshake-via"))
        assertFalse(v6Args.contains("--native-lib-dir"))

        // With WireGuard / WARP_IN_WARP -> omitted
        listOf(AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP).forEach { proto ->
            val protoArgs = buildArgsFor(
                VpnProfile(
                    id = "p-$proto",
                    name = proto.name,
                    routeChain = RouteChain.AETHER,
                    aetherProtocol = proto,
                    masqueOverH2 = false,
                    exitCountryH3 = "de"
                )
            )
            assertFalse(protoArgs.contains("--handshake-via"))
        }

        // With PSIPHON_ONLY / TOR_ONLY / PSIPHON_REVERSE / TOR_REVERSE -> omitted
        listOf(
            RouteChain.PSIPHON_ONLY,
            RouteChain.TOR_ONLY,
            RouteChain.PSIPHON_REVERSE,
            RouteChain.TOR_REVERSE
        ).forEach { route ->
            val routeArgs = buildArgsFor(
                VpnProfile(
                    id = "r-$route",
                    name = route.name,
                    routeChain = route,
                    aetherProtocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    exitCountryH3 = "de"
                ),
                routeChain = route
            )
            assertFalse("$route must omit --handshake-via", routeArgs.contains("--handshake-via"))
        }

        // Proxy form socks5://127.0.0.1:1080 -> emits --handshake-via socks5://127.0.0.1:1080 WITHOUT --native-lib-dir
        val proxyArgs = buildArgsFor(
            VpnProfile(
                id = "proxy-exit",
                name = "Proxy Exit",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                exitCountryH3 = "socks5://127.0.0.1:1080"
            )
        )
        assertTrue(proxyArgs.containsAll(listOf("--handshake-via", "socks5://127.0.0.1:1080")))
        assertFalse(proxyArgs.contains("--native-lib-dir"))
    }

    @Test
    fun `Part2 goolNat64 and opener flags follow protocol and carrier rules without duplicating extraArgs`() {
        // WARP_IN_MASQUE + goolNat64="gb" -> ["--nat64", "GB"]
        val natArgs = buildArgsFor(
            VpnProfile(
                id = "nat-gb",
                name = "NAT GB",
                aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
                goolNat64 = "gb"
            )
        )
        assertTrue(natArgs.containsAll(listOf("--nat64", "GB")))

        // WARP_IN_WARP + goolNat64="gb" -> omitted
        val wiwArgs = buildArgsFor(
            VpnProfile(
                id = "wiw-gb",
                name = "WIW GB",
                aetherProtocol = AetherProtocol.WARP_IN_WARP,
                goolNat64 = "gb"
            )
        )
        assertFalse(wiwArgs.contains("--nat64"))

        // Empty goolNat64 -> omitted
        val emptyNatArgs = buildArgsFor(
            VpnProfile(
                id = "nat-empty",
                name = "NAT Empty",
                aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
                goolNat64 = ""
            )
        )
        assertFalse(emptyNatArgs.contains("--nat64"))

        // opener="stun" + H3 -> ["--opener", "stun"]
        val openerH3 = buildArgsFor(
            VpnProfile(
                id = "op-h3",
                name = "Opener H3",
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                opener = "stun"
            )
        )
        assertTrue(openerH3.containsAll(listOf("--opener", "stun")))

        // opener="stun" + H2 -> omitted
        val openerH2 = buildArgsFor(
            VpnProfile(
                id = "op-h2",
                name = "Opener H2",
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                opener = "stun"
            )
        )
        assertFalse(openerH2.contains("--opener"))

        // Invalid opener -> omitted
        val invalidOpener = buildArgsFor(
            VpnProfile(
                id = "op-bad",
                name = "Opener Bad",
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                opener = "invalid-mode"
            )
        )
        assertFalse(invalidOpener.contains("--opener"))

        // extraArgs already specifying --handshake-via / --nat64 / --opener prevent duplicates
        val noDupArgs = buildArgsFor(
            profile = VpnProfile(
                id = "nodup",
                name = "NoDup",
                aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
                masqueOverH2 = false,
                exitCountryH3 = "DE",
                goolNat64 = "NL",
                opener = "stun"
            ),
            extraArgs = listOf("--handshake-via", "FR", "--nat64", "GB", "--opener", "quic-v2")
        )
        assertEquals(1, noDupArgs.count { it == "--handshake-via" })
        assertEquals("FR", noDupArgs[noDupArgs.indexOf("--handshake-via") + 1])
        assertEquals(1, noDupArgs.count { it == "--nat64" })
        assertEquals("GB", noDupArgs[noDupArgs.indexOf("--nat64") + 1])
        assertEquals(1, noDupArgs.count { it == "--opener" })
        assertEquals("quic-v2", noDupArgs[noDupArgs.indexOf("--opener") + 1])
    }

    @Test
    fun `default display version is Aether 2_5_0 and H3 exit builder helper guards properly`() {
        AetherCoreAdapter.resetDetectedVersionForTest()
        assertEquals("Aether 2.5.0", AetherCoreAdapter.displayVersion())

        val h3WithDe = AetherCoreAdapter.buildExitArgs(
            profile = VpnProfile(id = "e1", name = "E1", exitCountryH3 = "nl"),
            routeChain = RouteChain.AETHER,
            effectiveProtocol = AetherProtocol.MASQUE,
            useH2 = false,
            ipMode = MasqueIpVersion.DUAL,
            nativeDir = tempFolder.root,
            extraArgs = emptyList()
        )
        assertEquals(
            listOf("--handshake-via", "NL", "--native-lib-dir", tempFolder.root.absolutePath),
            h3WithDe
        )
    }

    @Test
    fun `single-flow connection aborts do not masquerade as tunnel-wide fatal errors`() {
        val singleFlow = "connection upload closed: read tcp 10.0.0.2:54321->1.1.1.1:443: software caused connection abort"
        assertTrue(AetherCoreAdapter.isSingleFlowResetLine(singleFlow))
        assertFalse(AetherCoreAdapter.isFatalTunnelLine(singleFlow))
        assertFalse(AetherCoreAdapter.isFastWatchdogSignal(singleFlow))

        val tunnelDead = "tunnel considered dead: no valid data from peer, unexpected eof"
        assertFalse(AetherCoreAdapter.isSingleFlowResetLine(tunnelDead))
        assertTrue(AetherCoreAdapter.isFatalTunnelLine(tunnelDead))
        assertTrue(AetherCoreAdapter.isFastWatchdogSignal("keepalive timeout; no ping response"))
    }

    @Test
    fun `checkTunMtuCompatibility flags TUN MTU exceeding QUIC or override bounds`() {
        val warnOver1360 = AetherCommandBuilder.checkTunMtuCompatibility(tunMtu = 1500, aetherMtuOverride = null, usesMasque = true)
        assertTrue(warnOver1360 != null && warnOver1360.contains("1500"))

        val warnOverride = AetherCommandBuilder.checkTunMtuCompatibility(tunMtu = 1350, aetherMtuOverride = 1280, usesMasque = true)
        assertTrue(warnOverride != null && warnOverride.contains("1280"))

        assertEquals(null, AetherCommandBuilder.checkTunMtuCompatibility(tunMtu = 1280, aetherMtuOverride = 1280, usesMasque = true))
    }

    @Test
    fun `AetherCommandBuilder upgrades plain H2 MASQUE with exit country to AETHER_PSIPHON with psiphon region`() {
        val nativeDir = File(tempFolder.root, "native").apply { mkdirs() }
        val workDir = File(tempFolder.root, "work").apply { mkdirs() }
        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(
                id = "h2-de",
                name = "H2 DE",
                routeChain = RouteChain.AETHER,
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                exitCountryH3 = "DE"
            ),
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow()

        assertEquals(RouteChain.AETHER_PSIPHON, plan.effectiveRoute)
        val args = plan.aetherArgs.orEmpty()
        assertTrue("Expected --psiphon flag in $args", args.contains("--psiphon"))
        assertTrue("Expected --psiphon-region flag in $args", args.contains("--psiphon-region"))
        assertEquals("DE", args[args.indexOf("--psiphon-region") + 1])
        assertFalse("--handshake-via must not be passed on H2+Psiphon", args.contains("--handshake-via"))
    }

    @Test
    fun `D11 golden buildExitArgs emits single-core flags for each route from SharedConnectionSettings`() {
        val shared = app.novavpn.domain.model.SharedConnectionSettings(
            sniList = listOf("chatgpt.com", "www.chess.com"),
            selectedSni = "chatgpt.com",
            exitCountry = "DE",
            mtu = 1400
        )

        val h2Args = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.AETHER,
            shared = shared,
            overrides = app.novavpn.domain.model.RouteOverrides(
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = true
            ),
            nativeDir = tempFolder.root
        )
        assertEquals(listOf("--h2", "--masque-sni", "chatgpt.com"), h2Args)

        val h3Args = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.AETHER,
            shared = shared,
            overrides = app.novavpn.domain.model.RouteOverrides(
                aetherProtocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                opener = "stun"
            ),
            nativeDir = tempFolder.root
        )
        assertEquals(
            listOf("--h3", "--masque-sni", "chatgpt.com", "--handshake-via", "DE", "--native-lib-dir", tempFolder.root.absolutePath, "--opener", "stun"),
            h3Args
        )

        val psiphonArgs = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.AETHER_PSIPHON,
            shared = shared,
            nativeDir = tempFolder.root
        )
        assertEquals(listOf("--psiphon", "--psiphon-region", "DE"), psiphonArgs)

        val firefoxDirectArgs = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.FIREFOX,
            shared = shared,
            overrides = app.novavpn.domain.model.RouteOverrides(firefoxChained = false),
            nativeDir = tempFolder.root
        )
        assertEquals(listOf("--firefox-only", "--exit-country", "DE"), firefoxDirectArgs)

        val firefoxChainedArgs = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.AETHER_FIREFOX,
            shared = shared,
            overrides = app.novavpn.domain.model.RouteOverrides(firefoxChained = true),
            nativeDir = tempFolder.root
        )
        assertEquals(listOf("--h2", "--firefox-chain", "--exit-country", "DE"), firefoxChainedArgs)

        val torArgs = AetherCoreAdapter.buildExitArgs(
            route = RouteChain.TOR_ONLY,
            shared = shared,
            overrides = app.novavpn.domain.model.RouteOverrides(
                torUseBridges = true,
                torBridges = listOf("obfs4 1.2.3.4:443")
            ),
            nativeDir = tempFolder.root
        )
        assertEquals(listOf("--tor-only", "--tor-bridges"), torArgs)
    }

    @Test
    fun `D11 RouteConfig exposes only supported options per core and migration preserves legacy profiles`() {
        val psiphonRows = app.novavpn.domain.model.RouteConfig(RouteChain.AETHER_PSIPHON, advancedMode = false).map { it.key }
        assertEquals(listOf(app.novavpn.domain.model.RouteOptionKey.EXIT_COUNTRY), psiphonRows)

        val firefoxRows = app.novavpn.domain.model.RouteConfig(RouteChain.FIREFOX, advancedMode = false).map { it.key }
        assertEquals(
            listOf(
                app.novavpn.domain.model.RouteOptionKey.EXIT_COUNTRY,
                app.novavpn.domain.model.RouteOptionKey.FIREFOX_MODE,
                app.novavpn.domain.model.RouteOptionKey.FIREFOX_FAST_REJECT_PORTS
            ),
            firefoxRows
        )

        val torRows = app.novavpn.domain.model.RouteConfig(RouteChain.TOR_ONLY, advancedMode = false).map { it.key }
        assertTrue(torRows.contains(app.novavpn.domain.model.RouteOptionKey.TOR_BRIDGES))
        assertFalse(torRows.contains(app.novavpn.domain.model.RouteOptionKey.SNI))

        val legacyProfiles = listOf(
            VpnProfile(id = "p1", name = "Auto", routeChain = RouteChain.SMART_AUTO, masqueSni = "grok.com", exitCountryH3 = "NL"),
            VpnProfile(id = "p2", name = "Firefox", routeChain = RouteChain.FIREFOX, firefoxFastRejectPorts = false)
        )
        val (shared, overrides) = app.novavpn.domain.model.migrateProfilesToRouteOverrides(
            profiles = legacyProfiles,
            activeProfileId = "p1"
        )
        assertEquals("grok.com", shared.selectedSni)
        assertEquals("NL", shared.exitCountry)
        assertEquals(false, overrides[RouteChain.FIREFOX]?.firefoxFastRejectPorts)
        assertEquals(2, legacyProfiles.size)
    }
}
