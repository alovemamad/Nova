package app.novavpn.core.process

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AetherCommandBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `builds Aether MASQUE command list with real v2_4_0 flags and MTU env var`() {
        val nativeDir = tempFolder.newFolder("jni")
        val workDir = tempFolder.newFolder("work")
        assertTrue(VpnProfile(id = "def", name = "Default").masqueOverH2)
        val profile = VpnProfile(
            id = "p1",
            name = "Test",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            obfuscation = ObfuscationProfile.QUIC_TLS_CAMO,
            customEndpoint = "162.159.192.1:2408",
            mtu = 1320,
            scanLevel = 1,
            dnsMode = DnsMode.PLAIN,
            customDnsPrimary = "1.1.1.1",
            directRules = "*.ir\n192.168.0.0/16",
            blockRules = "ads.example.com\nport:5353",
            extraCoreArgs = "--verbose"
        )
        val settings = AppSettings(
            vpnMode = VpnMode.PROXY_ONLY,
            localSocksPort = 10808,
            localHttpPort = 10809,
            shareProxyOnLan = false
        )

        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            sessionAuth = null
        ).getOrThrow()

        val stage = plan.stages.single()
        val args = plan.aetherArgs!!
        assertNull(plan.sessionAuth)
        assertEquals("1320", stage.envVars["AETHER_MASQUE_MTU"])
        assertTrue(args.first().endsWith("libaether.so"))
        assertTrue(args.containsAll(listOf("--config", "${workDir.absolutePath}/aether.toml")))
        assertTrue(args.containsAll(listOf("--bind", "127.0.0.1:10808")))
        assertTrue(args.containsAll(listOf("--http-proxy", "127.0.0.1:10809")))
        assertTrue(args.containsAll(listOf("--masque", "--h3")))
        assertTrue(args.containsAll(listOf("--noize", "light")))
        assertTrue(args.containsAll(listOf("--peer", "162.159.192.1:2408")))
        assertTrue(args.contains("--turbo"))
        assertTrue(args.contains("-4"))
        assertTrue(args.containsAll(listOf("--dns", "1.1.1.1")))
        assertTrue(args.containsAll(listOf("--route-direct", "*.ir,192.168.0.0/16")))
        assertTrue(args.containsAll(listOf("--route-block", "ads.example.com,port:5353")))
        assertTrue(args.contains("--verbose"))
        assertTrue(stage.readinessMatcher!!.invoke("[+] socks5 server listening on 127.0.0.1:10808"))
    }

    @Test
    fun `builds Aether plus Psiphon unified launch stage with psiphon-bin and readiness matcher`() {
        val nativeDir = tempFolder.newFolder("jni2")
        val workDir = tempFolder.newFolder("work2")
        val profile = VpnProfile(
            id = "p2",
            name = "Chain",
            routeChain = RouteChain.AETHER_PSIPHON,
            psiphonRegion = "DE"
        )
        val settings = AppSettings(vpnMode = VpnMode.PROXY_ONLY, localSocksPort = 10808, localHttpPort = 10809)

        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = settings,
            resolvedRoute = RouteChain.AETHER_PSIPHON,
            useFreshScan = true,
            sessionAuth = null,
            nonVpnDnsServers = listOf("192.168.1.1", "8.8.8.8")
        ).getOrThrow()

        val stage = plan.stages.single()
        val args = stage.args
        assertEquals(setOf("libaether.so", "libpsiphon.so"), stage.preflightBinaries.map { it.name }.toSet())
        assertTrue(args.containsAll(listOf("--bind", "127.0.0.1:10828")))
        assertTrue(args.contains("--psiphon"))
        assertTrue(args.containsAll(listOf("--psiphon-bin", "${nativeDir.absolutePath}/libpsiphon.so")))
        assertTrue(args.containsAll(listOf("--psiphon-bind", "127.0.0.1:10808")))
        assertTrue(args.containsAll(listOf("--psiphon-http", "127.0.0.1:10809")))
        assertTrue(args.containsAll(listOf("--psiphon-region", "DE")))
        assertTrue(args.containsAll(listOf("--psiphon-mode", "auto")))
        val psiConfigIdx = args.indexOf("--psiphon-config")
        assertTrue(psiConfigIdx >= 0)
        val psiConfigFile = java.io.File(args[psiConfigIdx + 1])
        assertTrue(psiConfigFile.exists())
        val psiJson = psiConfigFile.readText()
        assertTrue(psiJson.contains("192.168.1.1"))
        assertTrue(psiJson.contains("1.1.1.1"))
        assertTrue(args.contains("--no-quick-reconnect"))
        assertFalse(stage.readinessMatcher!!.invoke("[+] socks5 server listening on 127.0.0.1:10828"))
        assertTrue(stage.readinessMatcher.invoke("[+] psiphon is ready; socks=127.0.0.1:10808"))
    }

    @Test
    fun `TOR_ONLY and AETHER_TOR require libaether_so and liblyrebird_so and wire PT flags and tor-bridge-file`() {
        val nativeDir = tempFolder.newFolder("jni_tor")
        val workDir = tempFolder.newFolder("work_tor")
        val bridgeLine = "obfs4 192.0.2.1:443 AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA cert=abc iat-mode=0"
        val profile = VpnProfile(
            id = "p_tor",
            name = "Tor",
            routeChain = RouteChain.AETHER_TOR,
            torUseBridges = true,
            torBridges = listOf(bridgeLine)
        )
        val settings = AppSettings(vpnMode = VpnMode.VPN, localSocksPort = 24808)

        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = settings,
            resolvedRoute = RouteChain.AETHER_TOR,
            useFreshScan = false,
            sessionAuth = null
        ).getOrThrow()

        val stage = plan.stages.single()
        val binNames = stage.preflightBinaries.map { it.name }.toSet()
        assertEquals(setOf("libaether.so", "liblyrebird.so"), binNames)
        assertTrue(stage.args.contains("--tor"))
        assertTrue(stage.args.containsAll(listOf("--tor-bind", "127.0.0.1:24808")))
        assertTrue(stage.args.containsAll(listOf("--tor-pt", "obfs4=${nativeDir.absolutePath}/liblyrebird.so")))
        val bridgeFileIdx = stage.args.indexOf("--tor-bridge-file")
        assertTrue(bridgeFileIdx >= 0)
        assertTrue(java.io.File(stage.args[bridgeFileIdx + 1]).readText().contains(bridgeLine))
        assertFalse(stage.readinessMatcher!!.invoke("[+] socks5 server listening on 127.0.0.1:24828"))
        assertTrue(stage.readinessMatcher.invoke("[+] tor is ready; socks=127.0.0.1:24808"))

        val torOnlyPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile.copy(routeChain = RouteChain.TOR_ONLY),
            settings = settings,
            resolvedRoute = RouteChain.TOR_ONLY,
            useFreshScan = false,
            sessionAuth = null
        ).getOrThrow()
        val torOnlyStage = torOnlyPlan.stages.single()
        assertEquals(setOf("libaether.so", "liblyrebird.so"), torOnlyStage.preflightBinaries.map { it.name }.toSet())
        assertTrue(torOnlyStage.args.contains("--tor-only"))
        assertTrue(torOnlyStage.args.containsAll(listOf("--bind", "127.0.0.1:24808")))
    }

    @Test
    fun `emits h2, h2-peer, fragment, and extracts NAME=VALUE tokens into envVars`() {
        val nativeDir = tempFolder.newFolder("jni_h2")
        val workDir = tempFolder.newFolder("work_h2")
        val profile = VpnProfile(
            id = "h2",
            name = "MASQUE H2",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            tlsFragment = true,
            customEndpoint = "162.159.198.1:443",
            extraCoreArgs = "AETHER_CUSTOM_TEST=42 --no-quic-v2"
        )
        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow()

        val stage = plan.stages.single()
        assertTrue(stage.args.contains("--h2"))
        assertFalse(stage.args.contains("--h3"))
        assertTrue(stage.args.contains("--fragment"))
        assertTrue(stage.args.containsAll(listOf("--peer", "162.159.198.1:443")))
        assertTrue(stage.args.containsAll(listOf("--h2-peer", "162.159.198.1:443")))
        assertTrue(stage.args.contains("--no-quic-v2"))
        assertFalse(stage.args.contains("AETHER_CUSTOM_TEST=42"))
        assertEquals("42", stage.envVars["AETHER_CUSTOM_TEST"])
        assertEquals("info", stage.envVars["AETHER_LOG_LEVEL"])
        assertTrue(stage.envVars["AETHER_TOR_PT"]!!.contains("liblyrebird.so"))
    }

    @Test
    fun `rejects shell metacharacters in extra args and returns failure`() {
        val nativeDir = tempFolder.newFolder("jni3")
        val workDir = tempFolder.newFolder("work3")
        val profile = VpnProfile(
            id = "p3",
            name = "Inject",
            extraCoreArgs = "--workers 2; rm -rf /"
        )
        val result = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        )
        assertFalse(result.isSuccess)
    }

    @Test
    fun `binds 0_0_0_0 only when shareProxyOnLan is true`() {
        val nativeDir = tempFolder.newFolder("jni4")
        val workDir = tempFolder.newFolder("work4")
        val settings = AppSettings(shareProxyOnLan = true, localSocksPort = 10900)
        val plan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "p4", name = "LAN"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow()

        assertTrue(plan.aetherArgs!!.contains("0.0.0.0:10900"))
        assertEquals(10900, plan.finalSocksPort)
    }

    @Test
    fun `sets 8VPN readiness timeouts for Aether 300s, Psiphon 420s, and Tor 720s`() {
        val nativeDir = tempFolder.newFolder("jni5")
        val workDir = tempFolder.newFolder("work5")
        val settings = AppSettings()

        val masquePlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "m", name = "M", aetherProtocol = AetherProtocol.MASQUE),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = true
        ).getOrThrow()
        val masqueStage = masquePlan.stages.single()
        assertEquals(AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS, masqueStage.readinessTimeoutMs)
        assertNull(masqueStage.envVars["AETHER_MASQUE_MTU"])
        assertNull(masqueStage.envVars["AETHER_MASQUE_VALIDATE_SECS"])
        assertFalse(masqueStage.args.contains("--noize"))

        val psiRevPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(
                id = "pr",
                name = "PsiRev",
                routeChain = RouteChain.PSIPHON_REVERSE,
                aetherProtocol = AetherProtocol.WIREGUARD,
                masqueOverH2 = false,
                psiphonRegion = "NL"
            ),
            settings = settings,
            resolvedRoute = RouteChain.PSIPHON_REVERSE,
            useFreshScan = true
        ).getOrThrow()
        val psiRevStage = psiRevPlan.stages.single()
        assertEquals(AetherCommandBuilder.PSIPHON_READINESS_TIMEOUT_MS, psiRevStage.readinessTimeoutMs)
        assertTrue(psiRevStage.args.contains("--psiphon-reverse"))
        assertTrue(psiRevStage.args.contains("--masque"))
        assertTrue(psiRevStage.args.contains("--h2"))
        assertTrue(psiRevStage.args.containsAll(listOf("--psiphon-region", "NL")))
        assertEquals(psiRevPlan.finalSocksPort + 20, psiRevPlan.internalChainPort)

        val torRevPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "tr", name = "TorRev", routeChain = RouteChain.TOR_REVERSE),
            settings = settings,
            resolvedRoute = RouteChain.TOR_REVERSE,
            useFreshScan = true
        ).getOrThrow()
        val torRevStage = torRevPlan.stages.single()
        assertEquals(AetherCommandBuilder.TOR_READINESS_TIMEOUT_MS, torRevStage.readinessTimeoutMs)
        assertTrue(torRevStage.args.contains("--tor-reverse"))
        assertTrue(torRevStage.args.contains("--masque"))
        assertTrue(torRevStage.args.contains("--h2"))
        assertEquals(torRevPlan.finalSocksPort + 20, torRevPlan.internalChainPort)
    }

    @Test
    fun `exports validation timeout env vars, bounds forceQuickReconnect timeout, and merges compiled geo rules`() {
        val nativeDir = tempFolder.newFolder("jni_geo")
        val workDir = tempFolder.newFolder("work_geo")
        val profile = VpnProfile(
            id = "geo-test",
            name = "GeoTest",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            validateSecs = 3,
            directRules = "*.ir\ngeoip:ir",
            blockRules = "geosite:category-ads-all"
        )
        val quickPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            extraCompiledDirectRules = listOf("185.143.232.0/22"),
            extraCompiledBlockRules = listOf("*.doubleclick.net"),
            forceQuickReconnect = true
        ).getOrThrow()

        val stage = quickPlan.stages.single()
        assertEquals("3", stage.envVars["AETHER_MASQUE_VALIDATE_SECS"])
        assertEquals("3", stage.envVars["AETHER_WG_VALIDATE_SECS"])
        assertEquals(AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS, stage.readinessTimeoutMs)
        assertTrue(stage.args.contains("--quick-reconnect"))
        assertFalse(stage.args.contains("--no-quick-reconnect"))
        val directArgIdx = stage.args.indexOf("--route-direct")
        assertTrue(directArgIdx >= 0)
        val directArgVal = stage.args[directArgIdx + 1]
        assertTrue(directArgVal.contains("*.ir"))
        assertTrue(directArgVal.contains("185.143.232.0/22"))
        assertFalse(directArgVal.contains("geoip:ir"))

        val blockArgIdx = stage.args.indexOf("--route-block")
        assertTrue(blockArgIdx >= 0)
        val blockArgVal = stage.args[blockArgIdx + 1]
        assertTrue(blockArgVal.contains("*.doubleclick.net"))
        assertFalse(blockArgVal.contains("geosite:category-ads-all"))

        val pinnedPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            endpointOverride = "162.159.193.5:443"
        ).getOrThrow()
        assertTrue(pinnedPlan.stages.single().args.containsAll(listOf("--peer", "162.159.193.5:443")))
    }

    @Test
    fun `readinessTimeoutOverrideMs caps Smart Auto candidates while non-overridden uses route budget`() {
        val nativeDir = tempFolder.newFolder("jni-fast")
        val workDir = tempFolder.newFolder("work-fast")
        val profile = VpnProfile(
            id = "fast",
            name = "Fast",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE
        )

        val fast = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            forceQuickReconnect = true
        ).getOrThrow().stages.single()

        assertEquals(AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS, fast.readinessTimeoutMs)
        assertTrue(fast.args.contains("--quick-reconnect"))

        val override = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false,
            readinessTimeoutOverrideMs = 90_000L
        ).getOrThrow().stages.single()
        assertEquals(90_000L, override.readinessTimeoutMs)
    }

    @Test
    fun `validate-secs defaults to 8 (omitted from env) and non-defaults are clamped in env`() {
        val nativeDir = tempFolder.newFolder("jni-vs")
        val workDir = tempFolder.newFolder("work-vs")
        assertEquals(8, VpnProfile(id = "d", name = "d").validateSecs)

        fun envFor(secs: Int) = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "v", name = "v", routeChain = RouteChain.AETHER, validateSecs = secs),
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().stages.single().envVars

        assertNull(envFor(8)["AETHER_MASQUE_VALIDATE_SECS"])
        assertNull(envFor(8)["AETHER_WG_VALIDATE_SECS"])
        assertEquals("2", envFor(0)["AETHER_MASQUE_VALIDATE_SECS"])
        assertEquals("30", envFor(999)["AETHER_WG_VALIDATE_SECS"])
    }

    @Test
    fun `validation progress lines match real Aether output but stale-cache lines do not`() {
        val real = listOf(
            "[+] profile 'balanced' passed handshake + data-plane (rtt 8.563151455s)",
            "[*] validating WireGuard tunnel with 188.114.0.1:891 (handshake + data-plane) before serving socks5...",
            "[h2] validating data-plane (end-to-end probe) before exposing socks5",
            "[h2] connect-ip status: 200"
        )
        real.forEach { assertTrue(it, AetherCoreAdapter.isValidationProgressLine(it)) }

        val notProgress = listOf(
            "[*] verifying cached gateway 162.159.0.1:443 before reuse",
            "[-] cached gateway 162.159.0.1:443 no longer answers; trying the next one",
            "[-] no remembered gateway answers; scanning fresh",
            "[+] obfuscation profile: light"
        )
        notProgress.forEach { assertFalse(it, AetherCoreAdapter.isValidationProgressLine(it)) }
    }

    @Test
    fun `AETHER_PSIPHON includes compiled geo direct rules by default and skips them when applyGeoDirectOnChainedRoutes is false`() {
        val nativeDir = tempFolder.newFolder("jni_chain_geo")
        val workDir = tempFolder.newFolder("work_chain_geo")
        val profile = VpnProfile(
            id = "chain-geo",
            name = "ChainGeo",
            routeChain = RouteChain.AETHER_PSIPHON,
            directRules = "*.ir\n192.168.0.0/16\ncustom.example.com"
        )

        val defaultPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(),
            resolvedRoute = RouteChain.AETHER_PSIPHON,
            useFreshScan = false,
            extraCompiledDirectRules = listOf("*.digikala.com")
        ).getOrThrow()
        val defaultArgs = defaultPlan.aetherArgs!!
        val defaultCsv = defaultArgs[defaultArgs.indexOf("--route-direct") + 1]
        assertTrue(defaultCsv.contains("*.digikala.com"))
        assertTrue(defaultCsv.contains("custom.example.com"))

        val skippedPlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = profile,
            settings = AppSettings(applyGeoDirectOnChainedRoutes = false),
            resolvedRoute = RouteChain.AETHER_PSIPHON,
            useFreshScan = false,
            extraCompiledDirectRules = listOf("*.digikala.com", "*.aparat.com")
        ).getOrThrow()
        val skippedArgs = skippedPlan.aetherArgs!!
        val skippedCsv = skippedArgs[skippedArgs.indexOf("--route-direct") + 1]
        assertEquals("10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,*.ir", skippedCsv)
        assertFalse(skippedCsv.contains("digikala.com"))
        assertFalse(skippedCsv.contains("custom.example.com"))
    }

    @Test
    fun `ConnectionResetTracker emits throttled warning with redacted destination on repeated resets`() {
        var now = 10_000L
        val tracker = ConnectionResetTracker(windowMs = 60_000L, nowMs = { now })

        // First reset does not trigger repeated warning
        assertNull(tracker.inspectLine("read tcp dst=93.184.216.34:443 connection reset by peer", "AETHER_PSIPHON"))

        // Second reset on same host within window emits warning with redacted IP
        now += 1_000L
        val warn = tracker.inspectLine("read tcp dst=93.184.216.34:443 connection reset by peer", "AETHER_PSIPHON")
        assertTrue(warn != null && warn.contains("Repeated connection reset") && warn.contains("AETHER_PSIPHON"))
        assertFalse("Public IPv4 should be redacted", warn!!.contains("93.184.216.34"))
    }

    @Test
    fun `emits --masque-sni for MASQUE and reverse routes, omits for WG or Psiphon-Tor only or empty SNI, and avoids duplicates`() {
        val nativeDir = tempFolder.newFolder("jni_sni")
        val workDir = tempFolder.newFolder("work_sni")
        val settings = AppSettings()

        val masquePlan = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "s1", name = "S1", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.MASQUE, masqueSni = "chatgpt.com"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow()
        val s1Args = masquePlan.aetherArgs!!
        assertEquals(1, s1Args.count { it == "--masque-sni" })
        assertEquals("chatgpt.com", s1Args[s1Args.indexOf("--masque-sni") + 1])

        val warpInMasqueArgs = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "s2", name = "S2", routeChain = RouteChain.AETHER_PSIPHON, aetherProtocol = AetherProtocol.WARP_IN_MASQUE, masqueSni = "cdn.example.org"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER_PSIPHON,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertEquals("cdn.example.org", warpInMasqueArgs[warpInMasqueArgs.indexOf("--masque-sni") + 1])

        val mimArgs = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "s3", name = "S3", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.MASQUE_IN_MASQUE, masqueSni = "mim.example.com"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertEquals("mim.example.com", mimArgs[mimArgs.indexOf("--masque-sni") + 1])

        listOf(RouteChain.PSIPHON_REVERSE, RouteChain.TOR_REVERSE).forEach { reverseRoute ->
            val revArgs = AetherCommandBuilder.build(
                nativeDir = nativeDir,
                workDir = workDir,
                profile = VpnProfile(id = "rev-$reverseRoute", name = "Rev", routeChain = reverseRoute, aetherProtocol = AetherProtocol.WIREGUARD, masqueSni = "chatgpt.com"),
                settings = settings,
                resolvedRoute = reverseRoute,
                useFreshScan = false
            ).getOrThrow().aetherArgs!!
            assertTrue("$reverseRoute must emit --masque-sni", revArgs.containsAll(listOf("--masque-sni", "chatgpt.com")))
        }

        // Omitted for WireGuard, WARP_IN_WARP, PSIPHON_ONLY, TOR_ONLY, and blank ""
        val wgArgs = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "wg", name = "WG", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.WIREGUARD),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertFalse(wgArgs.contains("--masque-sni"))

        val wiwArgs = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "wiw", name = "WIW", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.WARP_IN_WARP),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertFalse(wiwArgs.contains("--masque-sni"))

        listOf(RouteChain.PSIPHON_ONLY, RouteChain.TOR_ONLY).forEach { directOnly ->
            val onlyArgs = AetherCommandBuilder.build(
                nativeDir = nativeDir,
                workDir = workDir,
                profile = VpnProfile(id = "only-$directOnly", name = "Only", routeChain = directOnly, aetherProtocol = AetherProtocol.MASQUE),
                settings = settings,
                resolvedRoute = directOnly,
                useFreshScan = false
            ).getOrThrow().aetherArgs!!
            assertFalse(onlyArgs.contains("--masque-sni"))
        }

        val blankSniArgs = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "blank", name = "Blank", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.MASQUE, masqueSni = ""),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertFalse(blankSniArgs.contains("--masque-sni"))

        // Extra args with --masque-sni or --masque-sni= prevents duplicate emission
        val overrideArgs1 = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "ov1", name = "Ov1", extraCoreArgs = "--masque-sni override.example.com"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertEquals(1, overrideArgs1.count { it == "--masque-sni" })
        assertFalse(overrideArgs1.contains("chatgpt.com"))
        assertTrue(overrideArgs1.contains("override.example.com"))

        val overrideArgs2 = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "ov2", name = "Ov2", extraCoreArgs = "--masque-sni=eq.example.com"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        ).getOrThrow().aetherArgs!!
        assertFalse(overrideArgs2.contains("--masque-sni"))
        assertTrue(overrideArgs2.contains("--masque-sni=eq.example.com"))

        // Rejects invalid IP as MASQUE SNI
        val invalid = AetherCommandBuilder.build(
            nativeDir = nativeDir,
            workDir = workDir,
            profile = VpnProfile(id = "bad", name = "Bad", masqueSni = "1.1.1.1"),
            settings = settings,
            resolvedRoute = RouteChain.AETHER,
            useFreshScan = false
        )
        assertTrue(invalid.isFailure)
    }
}
