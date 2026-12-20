package app.novavpn.core.firefox

import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.core.tun.CoreProbeOutcome
import app.novavpn.core.tun.SmartAutoCandidate
import app.novavpn.core.tun.TunnelStartOrchestrator
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DropReason
import app.novavpn.domain.model.FirefoxSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SplitTunnelMode
import app.novavpn.domain.model.SuggestedFixAction
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class FirefoxVpnConfigTest {

    @Test
    fun `parseTunReadyLine parses valid path, spaces in path, and rejects invalid lines`() {
        val ok = FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /data/user/0/app.novavpn/files/firefox/tun2socks.yml 1420")
        assertNotNull(ok)
        assertEquals("/data/user/0/app.novavpn/files/firefox/tun2socks.yml", ok!!.configPath)
        assertEquals(1420, ok.mtu)

        val withSpaces = FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /data/my folder/tun2socks.yml 1500")
        assertNotNull(withSpaces)
        assertEquals("/data/my folder/tun2socks.yml", withSpaces!!.configPath)
        assertEquals(1500, withSpaces.mtu)

        val clampedLow = FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /tmp/tun.yml 100")
        assertEquals(FirefoxVpnConfig.MIN_VALID_MTU, clampedLow!!.mtu)

        assertNull(FirefoxVpnConfig.parseTunReadyLine("FXCORE_READY 127.0.0.1:4567"))
        assertNull(FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /tmp/tun.yml"))
        assertNull(FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /tmp/tun.yml abc"))
        assertNull(FirefoxVpnConfig.parseTunReadyLine("FXCORE_TUN /tmp/tun.yml 0"))
    }

    @Test
    fun `parseDirectAppsLine parses csv and empty lists`() {
        assertEquals(emptyList<String>(), FirefoxVpnConfig.parseDirectAppsLine("FXCORE_DIRECT_APPS "))
        assertEquals(emptyList<String>(), FirefoxVpnConfig.parseDirectAppsLine("FXCORE_DIRECT_APPS"))
        assertEquals(
            listOf("com.bank.ir", "com.snapp.passenger"),
            FirefoxVpnConfig.parseDirectAppsLine("FXCORE_DIRECT_APPS com.bank.ir, com.snapp.passenger, com.bank.ir")
        )
        assertNull(FirefoxVpnConfig.parseDirectAppsLine("INFO something else"))
    }

    @Test
    fun `buildBuilderParams uses Arman addresses, routes, dns, mtu, and excludes self plus directApps`() {
        val params = FirefoxVpnConfig.buildBuilderParams(
            selfPackage = "app.novavpn",
            tunMtu = 1400,
            directApps = listOf("com.installed.bank", "com.uninstalled.app"),
            splitTunnelMode = SplitTunnelMode.EXCLUDE,
            selectedPackages = setOf("com.user.excluded", "app.novavpn", "com.missing.app"),
            installedPackages = setOf("app.novavpn", "com.installed.bank", "com.user.excluded")
        )

        assertEquals(1400, params.mtu)
        assertEquals("172.19.0.1", params.ipv4Address)
        assertEquals(30, params.ipv4Prefix)
        assertEquals("0.0.0.0", params.ipv4Route)
        assertEquals(0, params.ipv4RoutePrefix)
        assertEquals("fdfe:dcba:9876::1", params.ipv6Address)
        assertEquals(126, params.ipv6Prefix)
        assertEquals("::", params.ipv6Route)
        assertEquals(0, params.ipv6RoutePrefix)
        assertEquals("172.19.0.2", params.dnsServer)
        assertFalse(params.metered)
        assertTrue(params.allowedApps.isEmpty())
        assertEquals(
            listOf("app.novavpn", "com.installed.bank", "com.user.excluded"),
            params.disallowedApps
        )
    }

    @Test
    fun `buildBuilderParams never produces empty allow list when selected apps are uninstalled`() {
        val params = FirefoxVpnConfig.buildBuilderParams(
            selfPackage = "app.novavpn",
            tunMtu = 0,
            directApps = listOf("com.bank.ir"),
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            selectedPackages = setOf("com.removed.app", "app.novavpn"),
            installedPackages = setOf("app.novavpn", "com.bank.ir")
        )

        assertEquals(FirefoxVpnConfig.DEFAULT_MTU, params.mtu)
        assertTrue("allowedApps must never be empty fallback", params.allowedApps.isEmpty())
        assertTrue("self must be excluded to prevent loop", "app.novavpn" in params.disallowedApps)
        assertTrue("com.bank.ir" in params.disallowedApps)
    }

    @Test
    fun `buildBuilderParams honors installed allow list`() {
        val params = FirefoxVpnConfig.buildBuilderParams(
            selfPackage = "app.novavpn",
            tunMtu = 1380,
            directApps = listOf("com.bank.ir"),
            splitTunnelMode = SplitTunnelMode.INCLUDE,
            selectedPackages = setOf("org.telegram.messenger", "app.novavpn", "com.missing"),
            installedPackages = setOf("app.novavpn", "org.telegram.messenger", "com.bank.ir")
        )

        assertEquals(listOf("org.telegram.messenger"), params.allowedApps)
        assertTrue(params.disallowedApps.isEmpty())
    }

    @Test
    fun `FirefoxCore buildArgs appends -tun and -tun-mtu only when useTun and not off`() {
        val dataDir = File("/tmp/fxtest")
        val tunArgs = FirefoxCore.buildArgs(
            nativeLibDir = "/lib",
            dataDir = dataDir,
            listenAddress = "127.0.0.1:1819",
            settings = FirefoxSettings(),
            off = false,
            useTun = true,
            tunMtu = 1380
        )
        assertTrue("-tun" in tunArgs)
        val mtuIdx = tunArgs.indexOf("-tun-mtu")
        assertTrue(mtuIdx >= 0)
        assertEquals("1380", tunArgs[mtuIdx + 1])

        val mgmtArgs = FirefoxCore.buildArgs(
            nativeLibDir = "/lib",
            dataDir = dataDir,
            listenAddress = "127.0.0.1:0",
            settings = FirefoxSettings(),
            off = true,
            useTun = true,
            tunMtu = 1380
        )
        assertFalse("-tun" in mgmtArgs)
        assertFalse("-tun-mtu" in mgmtArgs)
    }

    @Test
    fun `FirefoxFailureLogLimiter logs once per destination per window`() {
        var now = 1_000L
        val limiter = FirefoxFailureLogLimiter(windowMs = 60_000L, nowMs = { now })
        val fail = FirefoxVpnConfig.extractDestinationFailure("socks5: request rejected code=2 for api.example.com:853")
        assertNotNull(fail)
        assertEquals("api.example.com", fail!!.destination)
        assertEquals(853, fail.port)
        assertEquals("port_rejected", fail.reason)

        assertTrue(limiter.shouldLog(fail.key))
        now += 30_000L
        assertFalse(limiter.shouldLog(fail.key))
        assertTrue(limiter.shouldLog("other.example.com:5222"))
        now += 31_000L
        assertTrue(limiter.shouldLog(fail.key))
    }

    @Test
    fun `orchestrator handles direct ok, direct timeout fallback to chained, and fatal code`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dummyPlan = BuiltLaunchPlan(
            effectiveRoute = RouteChain.FIREFOX,
            stages = emptyList(),
            finalSocksPort = 18080,
            finalHttpPort = null,
            internalChainPort = null,
            sessionAuth = null,
            generatedConfigFiles = emptyList(),
            workDir = File("/tmp"),
            externalHevConfigPath = "/data/fx/tun2socks.yml",
            externalHevMtu = 1420,
            firefoxDirectApps = listOf("com.bank.ir")
        )
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            delayFn = {},
            elapsedMsProvider = { 100L }
        )

        // 1) Direct succeeds -> keeps FIREFOX and propagates externalHevConfigPath/Mtu/directApps
        val okBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) = Unit
            override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult =
                TunnelStartOrchestrator.SmartCandidateResult.Success(
                    candidate = SmartAutoCandidate(RouteChain.FIREFOX, AetherProtocol.MASQUE),
                    route = RouteChain.FIREFOX,
                    plan = dummyPlan,
                    socksPort = 18080,
                    httpPort = null,
                    auth = null,
                    detectedEndpoint = null,
                    connectElapsedMs = 500L,
                    pingMs = null,
                    usedSavedEndpoint = false,
                    usedQuickCache = false,
                    effectiveProfile = attemptProfile
                )
        }
        val okOut = orchestrator.runFirefoxWithFallback(
            backend = okBackend,
            profile = VpnProfile(id = "fx", name = "FX", routeChain = RouteChain.FIREFOX),
            fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
            networkKey = "net1",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            isNetworkOnline = { true },
            waitForOnline = {},
            isCancelled = { false },
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = false
        )
        assertTrue(okOut is CoreProbeOutcome.Ready)
        val ready = okOut as CoreProbeOutcome.Ready
        assertEquals(RouteChain.FIREFOX, ready.route)
        assertEquals("/data/fx/tun2socks.yml", ready.externalHevConfigPath)
        assertEquals(1420, ready.externalHevMtu)
        assertEquals(listOf("com.bank.ir"), ready.firefoxDirectApps)

        // 2) Direct times out -> falls back to AETHER_FIREFOX
        val tried = mutableListOf<RouteChain>()
        val timeoutFallbackBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) = Unit
            override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                tried += attemptProfile.routeChain
                return if (attemptProfile.routeChain == RouteChain.FIREFOX) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        candidate = SmartAutoCandidate(RouteChain.FIREFOX, AetherProtocol.MASQUE),
                        reason = "direct 25s timeout",
                        dropReason = DropReason.CONNECT_TIMEOUT
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = SmartAutoCandidate(RouteChain.AETHER_FIREFOX, AetherProtocol.MASQUE, masqueOverH2 = true),
                        route = RouteChain.AETHER_FIREFOX,
                        plan = dummyPlan.copy(effectiveRoute = RouteChain.AETHER_FIREFOX),
                        socksPort = 18081,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = null,
                        connectElapsedMs = 800L,
                        pingMs = null,
                        usedSavedEndpoint = false,
                        usedQuickCache = false,
                        effectiveProfile = attemptProfile
                    )
                }
            }
        }
        val fbOut = orchestrator.runFirefoxWithFallback(
            backend = timeoutFallbackBackend,
            profile = VpnProfile(id = "fx", name = "FX", routeChain = RouteChain.FIREFOX),
            fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
            networkKey = "net1",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            isNetworkOnline = { true },
            waitForOnline = {},
            isCancelled = { false },
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = false
        )
        assertEquals(listOf(RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX), tried)
        assertEquals(RouteChain.AETHER_FIREFOX, (fbOut as CoreProbeOutcome.Ready).route)

        // 3) Fatal status code (INVALID_CONFIG) -> stops immediately, no chained fallback
        val fatalTried = mutableListOf<RouteChain>()
        val fatalBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) = Unit
            override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                fatalTried += attemptProfile.routeChain
                return TunnelStartOrchestrator.SmartCandidateResult.Failed(
                    candidate = SmartAutoCandidate(RouteChain.FIREFOX, AetherProtocol.MASQUE),
                    reason = "no_accounts",
                    dropReason = DropReason.INVALID_CONFIG,
                    suggestedFix = SuggestedFixAction.NONE
                )
            }
        }
        val fatalOut = orchestrator.runFirefoxWithFallback(
            backend = fatalBackend,
            profile = VpnProfile(id = "fx", name = "FX", routeChain = RouteChain.FIREFOX),
            fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
            networkKey = "net1",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            isNetworkOnline = { true },
            waitForOnline = {},
            isCancelled = { false },
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = false
        )
        assertEquals(listOf(RouteChain.FIREFOX), fatalTried)
        assertTrue(fatalOut is CoreProbeOutcome.Failure)
        assertEquals(DropReason.INVALID_CONFIG, (fatalOut as CoreProbeOutcome.Failure).dropReason)
    }
}
