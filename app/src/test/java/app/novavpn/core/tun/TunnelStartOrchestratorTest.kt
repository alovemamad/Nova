package app.novavpn.core.tun

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.process.AetherCommandBuilder
import app.novavpn.data.store.GeoResourceRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.GeoResourceFormat
import app.novavpn.domain.model.GeoResourceItem
import app.novavpn.domain.model.GeoResourceStatus
import app.novavpn.domain.model.GeoSourceType
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParserTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TunnelStartOrchestratorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun resetInMemoryBlocks() {
        LearnedComboPolicy.clearInMemoryBlocks()
    }

    @Test
    fun `describeCarrier reflects H2+Frag, H3, WireGuard, Psiphon, and Tor`() {
        val h2Frag = VpnProfile(
            id = "p1",
            name = "P1",
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            tlsFragment = true
        )
        assertEquals("MASQUE/H2+Frag", TunnelStartOrchestrator.describeCarrier(RouteChain.AETHER, h2Frag))

        val h3 = VpnProfile(
            id = "p2",
            name = "P2",
            aetherProtocol = AetherProtocol.WARP_IN_MASQUE,
            masqueOverH2 = false,
            tlsFragment = false
        )
        assertEquals("WARP_IN_MASQUE/H3", TunnelStartOrchestrator.describeCarrier(RouteChain.SMART_AUTO, h3))

        val wg = VpnProfile(
            id = "p3",
            name = "P3",
            aetherProtocol = AetherProtocol.WIREGUARD
        )
        assertEquals("WIREGUARD", TunnelStartOrchestrator.describeCarrier(RouteChain.AETHER, wg))
        assertEquals("PSIPHON", TunnelStartOrchestrator.describeCarrier(RouteChain.PSIPHON_ONLY, h2Frag))
        assertEquals("TOR", TunnelStartOrchestrator.describeCarrier(RouteChain.TOR_ONLY, h2Frag))
    }

    @Test
    fun `formatConnectSummary emits single readable line with all connect fields`() {
        val line = TunnelStartOrchestrator.formatConnectSummary(
            route = RouteChain.AETHER,
            carrier = "MASQUE/H2+Frag",
            usedSavedEndpoint = false,
            usedQuickCache = true,
            winningCandidate = "AETHER (Fast Cache)",
            timeToConnectedMs = 4321L
        )
        assertEquals(
            "route=AETHER, carrier=MASQUE/H2+Frag, savedEndpoint=false, quickCache=true, winner=AETHER (Fast Cache), timeMs=4321",
            line
        )
    }

    @Test
    fun `findUnresolvedGeoTagsInItems detects missing category-ads-all, ignores private, and clears when dat present`() {
        val profile = VpnProfile(
            id = "geo-profile",
            name = "Geo",
            directRules = "geoip:private\n*.ir",
            blockRules = "geosite:category-ads-all"
        )

        val missing = GeoResourceRepository.findUnresolvedGeoTagsInItems(
            profiles = listOf(profile),
            readyItems = emptyList(),
            resolveFile = { tempFolder.root }
        )
        assertEquals(listOf("geosite:category-ads-all"), missing)

        val geositeFile = File(tempFolder.root, "geosite.dat").apply {
            writeBytes(GeoDatParserTest.buildGeoSiteList("CATEGORY-ADS-ALL" to listOf(2 to "doubleclick.net")))
        }
        val item = GeoResourceItem(
            id = "gs1",
            name = "geosite.dat",
            sourceType = GeoSourceType.LOCAL_FILE,
            localFileName = "geosite.dat",
            sizeBytes = geositeFile.length(),
            sha256 = "abc123",
            lastUpdatedMs = 1L,
            status = GeoResourceStatus.READY,
            format = GeoResourceFormat.V2RAY_GEOSITE,
            entryCount = 1
        )

        val resolved = GeoResourceRepository.findUnresolvedGeoTagsInItems(
            profiles = listOf(profile),
            readyItems = listOf(item),
            resolveFile = { geositeFile }
        )
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun `AetherCommandBuilder never emits --no-data-check and skips unresolved geo tags`() {
        val nativeDir = tempFolder.newFolder("jni-nodc")
        val workDir = tempFolder.newFolder("work-nodc")
        val profile = VpnProfile(
            id = "nodc",
            name = "NoDC",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            directRules = "geoip:private\n*.ir",
            blockRules = "geosite:category-ads-all"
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
        assertFalse(stage.args.contains("--no-data-check"))
        assertFalse(stage.args.joinToString(" ").contains("category-ads-all"))
    }

    @Test
    fun `executeSmartAuto accepts working cached fast-path even with slow first probe without tearing down`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 1_000L }
        )

        val cachedCand = SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE, masqueOverH2 = true, tlsFragment = false)
        val settings = AppSettings(
            lastSuccessfulNetworkKey = "wifi:home",
            smartAutoScores = mapOf(
                "wifi:home" to listOf(
                    app.novavpn.domain.model.SmartAutoRouteScore(
                        route = RouteChain.AETHER,
                        protocol = AetherProtocol.MASQUE,
                        masqueOverH2 = true,
                        tlsFragment = false,
                        lastSuccessMs = nowMs - 10_000L,
                        connectTimeMs = 1_200L,
                        probeLatencyMs = 95,
                        sampleCount = 4
                    )
                )
            )
        )
        val profile = VpnProfile(id = "sa-fast", name = "SA", routeChain = RouteChain.SMART_AUTO, aetherProtocol = AetherProtocol.MASQUE)

        var runCount = 0
        var stopAllCalled = false
        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = true
            override suspend fun stopAll(killOrphans: Boolean) { stopAllCalled = true }
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): TunnelStartOrchestrator.SmartCandidateResult {
                runCount++
                return TunnelStartOrchestrator.SmartCandidateResult.Success(
                    candidate = candidate,
                    route = candidate.route,
                    plan = app.novavpn.core.process.BuiltLaunchPlan(
                        effectiveRoute = candidate.route,
                        stages = emptyList(),
                        finalSocksPort = 24808,
                        finalHttpPort = null,
                        internalChainPort = null,
                        sessionAuth = null,
                        generatedConfigFiles = emptyList()
                    ),
                    socksPort = 24808,
                    httpPort = null,
                    auth = null,
                    detectedEndpoint = "162.159.193.1:443",
                    connectElapsedMs = 1_150L,
                    pingMs = 3_200,
                    usedSavedEndpoint = false,
                    usedQuickCache = useQuickCache
                )
            }
        }

        val outcome = orchestrator.executeSmartAuto(
            backend = backend,
            settings = settings,
            profile = profile,
            networkKey = "wifi:home",
            useFreshScan = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertEquals(1, runCount)
        assertFalse(stopAllCalled)
        assertEquals(RouteChain.AETHER, ready.route)
        assertTrue(ready.smartAutoDecisionReason?.startsWith("Smart Auto chose ${cachedCand.label}") == true)
    }

    @Test
    fun `executeSmartAuto runs sequential fallback without concurrency and keeps Tor strictly last`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 2_000L }
        )

        val settings = AppSettings(lastSuccessfulNetworkKey = "cell:lte")
        val profile = VpnProfile(
            id = "sa-seq",
            name = "SA",
            routeChain = RouteChain.SMART_AUTO,
            aetherProtocol = AetherProtocol.MASQUE,
            scanLevel = 1
        )

        val attempts = mutableListOf<RouteChain>()
        val timeouts = mutableListOf<Long?>()
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        var maxConcurrent = 0
        var stopAllCount = 0

        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = true
            override suspend fun stopAll(killOrphans: Boolean) { stopAllCount++ }
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): TunnelStartOrchestrator.SmartCandidateResult {
                val active = inFlight.incrementAndGet()
                if (active > maxConcurrent) maxConcurrent = active
                try {
                    attempts += candidate.route
                    timeouts += readinessTimeoutOverrideMs
                    if (candidate.route == RouteChain.TOR_ONLY || candidate.route == RouteChain.AETHER_TOR) {
                        return TunnelStartOrchestrator.SmartCandidateResult.Success(
                            candidate = candidate,
                            route = candidate.route,
                            plan = app.novavpn.core.process.BuiltLaunchPlan(
                                effectiveRoute = candidate.route,
                                stages = emptyList(),
                                finalSocksPort = 24808,
                                finalHttpPort = null,
                                internalChainPort = null,
                                sessionAuth = null,
                                generatedConfigFiles = emptyList()
                            ),
                            socksPort = 24808,
                            httpPort = null,
                            auth = null,
                            detectedEndpoint = null,
                            connectElapsedMs = 5_000L,
                            pingMs = 600,
                            usedSavedEndpoint = false,
                            usedQuickCache = false
                        )
                    }
                    return TunnelStartOrchestrator.SmartCandidateResult.Failed(candidate, "Blocked")
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }

        val outcome = orchestrator.executeSmartAuto(
            backend = backend,
            settings = settings,
            profile = profile,
            networkKey = "cell:lte",
            useFreshScan = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 2_000L,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertEquals(1, maxConcurrent)
        assertTrue(stopAllCount >= 4)
        assertTrue(timeouts.all { it == TunnelStartOrchestrator.SMART_AUTO_CANDIDATE_TIMEOUT_CAP_MS })
        assertTrue(ready.route == RouteChain.TOR_ONLY || ready.route == RouteChain.AETHER_TOR)
        assertTrue(attempts.dropLast(1).none { it == RouteChain.TOR_ONLY || it == RouteChain.AETHER_TOR })
    }

    @Test
    fun `executeSmartAuto caps each sequential candidate at 90s and remembers winner`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 3_000L }
        )

        val settings = AppSettings()
        val profile = VpnProfile(
            id = "sa-scan",
            name = "SA",
            routeChain = RouteChain.SMART_AUTO,
            aetherProtocol = AetherProtocol.MASQUE,
            scanLevel = 1
        )

        val tried = mutableListOf<String>()
        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = false
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): TunnelStartOrchestrator.SmartCandidateResult {
                assertEquals(90_000L, readinessTimeoutOverrideMs)
                tried += candidate.label
                return if (candidate.route == RouteChain.AETHER_PSIPHON) {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = candidate,
                        route = candidate.route,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(
                            effectiveRoute = candidate.route,
                            stages = emptyList(),
                            finalSocksPort = 24808,
                            finalHttpPort = null,
                            internalChainPort = null,
                            sessionAuth = null,
                            generatedConfigFiles = emptyList()
                        ),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.193.5:443",
                        connectElapsedMs = 4_000L,
                        pingMs = 140,
                        usedSavedEndpoint = false,
                        usedQuickCache = false
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(candidate, "Blocked")
                }
            }
        }

        val outcome = orchestrator.executeSmartAuto(
            backend = backend,
            settings = settings,
            profile = profile,
            networkKey = "wifi:scan",
            useFreshScan = true,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 3_000L,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        assertEquals(RouteChain.AETHER_PSIPHON, (outcome as CoreProbeOutcome.Ready).route)
        assertEquals(
            listOf("AETHER/MASQUE/H2", "AETHER/MASQUE/H3", "AETHER/WIREGUARD/WG", "AETHER_PSIPHON"),
            tried
        )
    }

    @Test
    fun `executeSingleRouteRetry walks MASQUE SNI H2 then H3 then dual and v6 when IPv6 available and learns winner`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        var nowMs = 1_760_000_000_000L
        val profiler = app.novavpn.core.net.NetworkProfiler(nowMs = { nowMs }).apply {
            putCached(
                app.novavpn.core.net.NetworkProfile(
                    operatorKey = "wifi:home|irancell",
                    atMs = nowMs,
                    udpOpen = true,
                    udpScore = 100,
                    quicReachable = true,
                    h2Port = 443,
                    h2LatencyMs = 40L,
                    dnsPoisoned = false,
                    tcp443 = true,
                    notes = emptyList(),
                    h2V6Reachable = true
                )
            )
        }
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            networkProfiler = profiler,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 1_000L },
            delayFn = {}
        )

        val settings = AppSettings(
            vpnMode = app.novavpn.domain.model.VpnMode.VPN,
            sniFallbackList = listOf("chatgpt.com", "www.cloudflare.com")
        )
        val profile = VpnProfile(
            id = "ladder-test",
            name = "Ladder",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "chatgpt.com"
        )

        val attemptedCombos = mutableListOf<String>()
        val backend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult =
                error("Expected runAttemptWithSpec")

            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                val carrier = if (attemptProfile.masqueOverH2) "h2" else "h3"
                val ip = when {
                    attemptProfile.ipv4Enabled && attemptProfile.ipv6Enabled -> "dual"
                    !attemptProfile.ipv4Enabled && attemptProfile.ipv6Enabled -> "6"
                    else -> "4"
                }
                attemptedCombos += "${attemptProfile.masqueSni}|$carrier|$ip"
                val cand = SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE, attemptProfile.masqueOverH2, false)
                return if (ip == "6" && attemptProfile.masqueSni == "chatgpt.com") {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = cand,
                        route = RouteChain.AETHER,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(
                            effectiveRoute = RouteChain.AETHER,
                            stages = emptyList(),
                            finalSocksPort = 24808,
                            finalHttpPort = null,
                            internalChainPort = null,
                            sessionAuth = null,
                            generatedConfigFiles = emptyList()
                        ),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.192.1:443",
                        connectElapsedMs = 900L,
                        pingMs = null,
                        usedSavedEndpoint = false,
                        usedQuickCache = false,
                        effectiveProfile = attemptProfile
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(cand, "Blocked SNI")
                }
            }
        }

        val outcome = orchestrator.executeSingleRouteRetry(
            backend = backend,
            profile = profile,
            networkKey = "wifi:home",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {},
            settings = settings,
            networkOperatorKey = "wifi:home|irancell",
            hasGlobalIpv6 = true
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        assertEquals(
            listOf(
                "chatgpt.com|h2|4",
                "www.cloudflare.com|h2|4",
                "chatgpt.com|h2|dual",
                "chatgpt.com|h2|6"
            ),
            attemptedCombos
        )

        val savedSettings = repo.getSettings()
        val learned = savedSettings.learnedMasqueCombos["wifi:home|irancell"]
        assertEquals("chatgpt.com", learned?.sni)
        assertEquals(app.novavpn.domain.model.MasqueIpVersion.V6, learned?.ipVersion)
        assertEquals(0, learned?.consecutiveFailures)
    }

    @Test
    fun `PortConflict never triggers RESET_PORTS during automatic restart or VPN mode, only manual fixed PROXY_ONLY`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            delayFn = {}
        )
        val profile = VpnProfile(
            id = "wg-port-test",
            name = "WG",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.WIREGUARD
        )
        val portConflictBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            var attempts = 0
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult =
                runAttemptWithSpec(useFreshScan, profile)
            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                attempts++
                return TunnelStartOrchestrator.SmartCandidateResult.PortConflict(10808)
            }
        }

        // Automatic restart on fixed proxy ports never fails with PORT_CONFLICT or RESET_PORTS
        val autoOutcome = orchestrator.executeSingleRouteRetry(
            backend = portConflictBackend,
            profile = profile,
            networkKey = "wifi:test",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {},
            settings = AppSettings(
                vpnMode = app.novavpn.domain.model.VpnMode.PROXY_ONLY,
                customPortsFixed = true
            ),
            isAutomaticRestart = true
        )
        assertTrue(autoOutcome is CoreProbeOutcome.Failure)
        val autoFailure = autoOutcome as CoreProbeOutcome.Failure
        assertFalse(autoFailure.dropReason == app.novavpn.domain.model.DropReason.PORT_CONFLICT)
        assertFalse(autoFailure.suggestedFix == app.novavpn.domain.model.SuggestedFixAction.RESET_PORTS)

        // Manual start in PROXY_ONLY with customPortsFixed=true DOES report PORT_CONFLICT (without RESET_PORTS fix button)
        val manualOutcome = orchestrator.executeSingleRouteRetry(
            backend = portConflictBackend,
            profile = profile,
            networkKey = "wifi:test",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {},
            settings = AppSettings(
                vpnMode = app.novavpn.domain.model.VpnMode.PROXY_ONLY,
                customPortsFixed = true
            ),
            isAutomaticRestart = false
        )
        assertTrue(manualOutcome is CoreProbeOutcome.Failure)
        val manualFailure = manualOutcome as CoreProbeOutcome.Failure
        assertEquals(app.novavpn.domain.model.DropReason.PORT_CONFLICT, manualFailure.dropReason)
        assertEquals(app.novavpn.domain.model.SuggestedFixAction.NONE, manualFailure.suggestedFix)
    }

    @Test
    fun `executeSingleRouteRetry retries once without exitCountry and emits notice after 2 mismatch failures`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            delayFn = {}
        )
        val profile = VpnProfile(
            id = "exit-fallback",
            name = "Exit Fallback",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chatgpt.com",
            exitCountry = "DE"
        )
        val settings = AppSettings(sniFallbackList = listOf("chatgpt.com"))
        val recordedExits = mutableListOf<String>()
        val notices = mutableListOf<String>()

        val backend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult =
                error("Expected runAttemptWithSpec")

            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                recordedExits += attemptProfile.exitCountry
                val cand = SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE, attemptProfile.masqueOverH2, false)
                return if (attemptProfile.exitCountry.isNotBlank()) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        cand,
                        "[-] exit country mismatch: expected DE"
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = cand,
                        route = RouteChain.AETHER,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(
                            effectiveRoute = RouteChain.AETHER,
                            stages = emptyList(),
                            finalSocksPort = 24808,
                            finalHttpPort = null,
                            internalChainPort = null,
                            sessionAuth = null,
                            generatedConfigFiles = emptyList()
                        ),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.192.1:443",
                        connectElapsedMs = 800L,
                        pingMs = null,
                        usedSavedEndpoint = false,
                        usedQuickCache = false,
                        effectiveProfile = attemptProfile
                    )
                }
            }
        }

        val outcome = orchestrator.executeSingleRouteRetry(
            backend = backend,
            profile = profile,
            networkKey = "wifi:exit",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {},
            settings = settings,
            hasGlobalIpv6 = false,
            onExitCountryFallbackNotice = { notices += it }
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        assertEquals(listOf("DE", "DE", ""), recordedExits)
        assertEquals(1, notices.size)
        assertTrue(notices.single().contains("DE"))
    }

    @Test
    fun `effectiveReadinessTimeoutMs adds 20s extra wait only when H3 exit country helper applies`() {
        val h3WithDe = VpnProfile(
            id = "t1",
            name = "H3 DE",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            exitCountry = "DE"
        )
        assertEquals(
            AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS + AetherCommandBuilder.EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS,
            AetherCommandBuilder.effectiveReadinessTimeoutMs(RouteChain.AETHER, h3WithDe)
        )
        assertEquals(
            90_000L + AetherCommandBuilder.EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS,
            AetherCommandBuilder.effectiveReadinessTimeoutMs(RouteChain.AETHER, h3WithDe, readinessTimeoutOverrideMs = 90_000L)
        )
        // Disabled on H2, empty exit country, and reverse routes
        assertEquals(
            AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS,
            AetherCommandBuilder.effectiveReadinessTimeoutMs(RouteChain.AETHER, h3WithDe.copy(masqueOverH2 = true))
        )
        assertEquals(
            AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS,
            AetherCommandBuilder.effectiveReadinessTimeoutMs(RouteChain.AETHER, h3WithDe.copy(exitCountry = ""))
        )
        assertEquals(
            AetherCommandBuilder.PSIPHON_READINESS_TIMEOUT_MS,
            AetherCommandBuilder.effectiveReadinessTimeoutMs(RouteChain.PSIPHON_REVERSE, h3WithDe)
        )
    }

    @Test
    fun `executeSingleRouteRetry aborts H3 on H3NoGateway, marks 6h block, connects via H2+Psiphon, and flags notice`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            delayFn = {}
        )
        val profile = VpnProfile(
            id = "rightel-h3",
            name = "Rightel H3",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            masqueSni = "chatgpt.com",
            exitCountry = "DE"
        )
        val settings = AppSettings(sniFallbackList = listOf("chatgpt.com", "www.cloudflare.com"))
        val recordedAttempts = mutableListOf<Triple<RouteChain, Boolean, String>>()

        val backend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult =
                error("Expected runAttemptWithSpec")

            override suspend fun runAttemptWithSpec(
                useFreshScan: Boolean,
                attemptProfile: VpnProfile
            ): TunnelStartOrchestrator.SmartCandidateResult {
                recordedAttempts += Triple(
                    attemptProfile.routeChain,
                    attemptProfile.masqueOverH2,
                    attemptProfile.exitCountry
                )
                val cand = SmartAutoCandidate(
                    attemptProfile.routeChain,
                    AetherProtocol.MASQUE,
                    attemptProfile.masqueOverH2,
                    false
                )
                return if (!attemptProfile.masqueOverH2) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        candidate = cand,
                        reason = "no usable MASQUE gateway found: prober: no clean endpoint found",
                        isH3NoGateway = true
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = cand,
                        route = attemptProfile.routeChain,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(
                            effectiveRoute = attemptProfile.routeChain,
                            stages = emptyList(),
                            finalSocksPort = 24808,
                            finalHttpPort = null,
                            internalChainPort = null,
                            sessionAuth = null,
                            generatedConfigFiles = emptyList()
                        ),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.192.1:443",
                        connectElapsedMs = 900L,
                        pingMs = null,
                        usedSavedEndpoint = false,
                        usedQuickCache = false,
                        effectiveProfile = attemptProfile,
                        detectedExitCountry = "DE"
                    )
                }
            }
        }

        val outcome = orchestrator.executeSingleRouteRetry(
            backend = backend,
            profile = profile,
            networkKey = "mobile:rightel",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 1_000L,
            isCancelled = { false },
            onProbeProgress = {},
            settings = settings,
            networkOperatorKey = "mobile|rightel",
            hasGlobalIpv6 = false
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertEquals(RouteChain.AETHER_PSIPHON, ready.route)
        assertTrue(ready.h3BlockedAppliedViaPsiphon)
        assertEquals(
            listOf(
                Triple(RouteChain.AETHER, false, "DE"),
                Triple(RouteChain.AETHER_PSIPHON, true, "DE")
            ),
            recordedAttempts
        )
        val storedBlock = repo.getSettings().learnedMasqueCombos["mobile|rightel"]
        val storedCountry = app.novavpn.core.net.diag.NetworkKnowledgeStore.resolveLearnedComboForCountry(
            existing = repo.getSettings().learnedMasqueCombos,
            key = "mobile|rightel",
            requestedCountry = "DE"
        )
        assertTrue(storedBlock != null && storedBlock.h3BlockedUntilMs > nowMs)
        assertTrue(storedCountry != null && storedCountry.usesPsiphon)
    }

    @Test
    fun `executeSmartAuto skips plain H2 when exit country is set and emits notice on unsupported Psiphon country`() = kotlinx.coroutines.runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val repo = app.novavpn.data.store.SettingsRepository(ctx)
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 2_000L },
            delayFn = {},
            context = ctx
        )
        val profile = VpnProfile(
            id = "sa-unsupported-country",
            name = "SA ZZ",
            routeChain = RouteChain.SMART_AUTO,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueSni = "chatgpt.com",
            exitCountry = "ZZ"
        )
        val notices = mutableListOf<String>()
        val executed = mutableListOf<Pair<RouteChain, String>>()
        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = false
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                readinessTimeoutOverrideMs: Long?
            ): TunnelStartOrchestrator.SmartCandidateResult {
                executed += candidate.route to profile.exitCountry
                return if (!candidate.masqueOverH2) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        candidate = candidate,
                        reason = "no usable MASQUE gateway found",
                        isH3NoGateway = true
                    )
                } else {
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = candidate,
                        route = candidate.route,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(
                            effectiveRoute = candidate.route,
                            stages = emptyList(),
                            finalSocksPort = 24808,
                            finalHttpPort = null,
                            internalChainPort = null,
                            sessionAuth = null,
                            generatedConfigFiles = emptyList()
                        ),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.192.1:443",
                        connectElapsedMs = 800L,
                        pingMs = 100,
                        usedSavedEndpoint = false,
                        usedQuickCache = false,
                        effectiveProfile = profile
                    )
                }
            }
        }

        val outcome = orchestrator.executeSmartAuto(
            backend = backend,
            settings = AppSettings(sniFallbackList = listOf("chatgpt.com")),
            profile = profile,
            networkKey = "mobile:rightel",
            useFreshScan = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 2_000L,
            isCancelled = { false },
            onProbeProgress = {},
            networkOperatorKey = "mobile|rightel",
            onExitCountryFallbackNotice = { notices += it }
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        assertEquals(RouteChain.AETHER_PSIPHON, (outcome as CoreProbeOutcome.Ready).route)
        assertTrue(executed.any { it.first == RouteChain.AETHER_PSIPHON && it.second == "" })
        assertTrue(notices.any { it.contains("ZZ") })
    }
}
