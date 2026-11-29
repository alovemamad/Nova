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
    fun `executeSmartAuto wins fast on cached non-demoted candidate without launching race`() = kotlinx.coroutines.runBlocking {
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
                        probeLatencyMs = 95
                    )
                )
            )
        )
        val profile = VpnProfile(id = "sa-fast", name = "SA", routeChain = RouteChain.SMART_AUTO, aetherProtocol = AetherProtocol.MASQUE)

        val startedSlots = mutableListOf<Int?>()
        var raceCleanedUp = false
        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = true
            override suspend fun cleanupAllBeforeRace() { raceCleanedUp = true }
            override suspend fun stopMain() {}
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                endpointOverride: String?,
                readinessTimeoutOverrideMs: Long?,
                slotIndex: Int?,
                verifyHttpsAfterCoreStart: Boolean
            ): TunnelStartOrchestrator.SmartCandidateResult {
                startedSlots += slotIndex
                return TunnelStartOrchestrator.SmartCandidateResult.Success(
                    candidate = candidate,
                    route = candidate.route,
                    plan = app.novavpn.core.process.BuiltLaunchPlan(candidate.route, emptyList(), 24808, null, null, emptyList()),
                    socksPort = 24808,
                    httpPort = null,
                    auth = null,
                    detectedEndpoint = "162.159.193.1:443",
                    connectElapsedMs = 1_150L,
                    pingMs = 92,
                    usedSavedEndpoint = false,
                    usedQuickCache = useQuickCache
                )
            }
            override suspend fun adoptWinnerAndStopLosers(winnerSlotIndex: Int?, loserSlotIndices: List<Int>) {}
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
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = true
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertEquals(listOf<Int?>(null), startedSlots)
        assertFalse(raceCleanedUp)
        assertEquals(RouteChain.AETHER, ready.route)
        assertTrue(ready.smartAutoDecisionReason?.startsWith("Smart Auto chose ${cachedCand.label}") == true)
    }

    @Test
    fun `executeSmartAuto launches bounded 2-candidate non-Tor race on fast failure and stops only loser`() = kotlinx.coroutines.runBlocking {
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
        val profile = VpnProfile(id = "sa-race", name = "SA", routeChain = RouteChain.SMART_AUTO, aetherProtocol = AetherProtocol.MASQUE)

        val racedCandidates = mutableListOf<SmartAutoCandidate>()
        var adoptedWinner: Int? = -1
        var stoppedLosers: List<Int> = emptyList()

        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = true
            override fun hasTorBinary() = true
            override suspend fun cleanupAllBeforeRace() {}
            override suspend fun stopMain() {}
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                endpointOverride: String?,
                readinessTimeoutOverrideMs: Long?,
                slotIndex: Int?,
                verifyHttpsAfterCoreStart: Boolean
            ): TunnelStartOrchestrator.SmartCandidateResult {
                if (slotIndex == null) {
                    return TunnelStartOrchestrator.SmartCandidateResult.Failed(candidate, "Fast cache timed out")
                }
                racedCandidates += candidate
                return if (slotIndex == 1) {
                    kotlinx.coroutines.delay(40L)
                    TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = candidate,
                        route = candidate.route,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(candidate.route, emptyList(), 25001, null, null, emptyList()),
                        socksPort = 25001,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = "162.159.193.2:443",
                        connectElapsedMs = 900L,
                        pingMs = 110,
                        usedSavedEndpoint = false,
                        usedQuickCache = false
                    )
                } else {
                    kotlinx.coroutines.delay(5_000L)
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(candidate, "Too slow")
                }
            }
            override suspend fun adoptWinnerAndStopLosers(winnerSlotIndex: Int?, loserSlotIndices: List<Int>) {
                adoptedWinner = winnerSlotIndex
                stoppedLosers = loserSlotIndices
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
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = true
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertEquals(2, racedCandidates.size)
        assertTrue(racedCandidates.none { it.route == RouteChain.TOR_ONLY || it.route == RouteChain.AETHER_TOR })
        assertEquals(1, adoptedWinner)
        assertEquals(listOf(0), stoppedLosers)
        assertTrue(ready.smartAutoDecisionReason?.contains("alternatives tried:") == true)
    }

    @Test
    fun `executeSmartAuto triggers 2-way race when fast path latency is degraded and falls back to Tor only after race fails`() = kotlinx.coroutines.runBlocking {
        val repo = app.novavpn.data.store.SettingsRepository(ApplicationProvider.getApplicationContext<Context>())
        val diag = app.novavpn.core.net.DiagnosticsEngine()
        val nowMs = 1_750_000_000_000L
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = repo,
            diagnostics = diag,
            nowMsProvider = { nowMs },
            elapsedMsProvider = { 3_000L }
        )

        val settings = AppSettings(
            lastSuccessfulNetworkKey = "wifi:censored",
            smartAutoScores = mapOf(
                "wifi:censored" to listOf(
                    app.novavpn.domain.model.SmartAutoRouteScore(
                        route = RouteChain.AETHER,
                        protocol = AetherProtocol.MASQUE,
                        masqueOverH2 = true,
                        tlsFragment = false,
                        lastSuccessMs = nowMs - 60_000L,
                        connectTimeMs = 1_000L,
                        probeLatencyMs = 100
                    )
                )
            )
        )
        val profile = VpnProfile(id = "sa-deg", name = "SA", routeChain = RouteChain.SMART_AUTO, aetherProtocol = AetherProtocol.MASQUE)

        val callRoutes = mutableListOf<Pair<Int?, RouteChain>>()
        val backend = object : TunnelStartOrchestrator.SmartAutoBackend {
            override val nativeDir = tempFolder.root
            override val workDir = tempFolder.root
            override fun hasPsiphonBinary() = false
            override fun hasTorBinary() = true
            override suspend fun cleanupAllBeforeRace() {}
            override suspend fun stopMain() {}
            override suspend fun runCandidate(
                candidate: SmartAutoCandidate,
                profile: VpnProfile,
                useQuickCache: Boolean,
                endpointOverride: String?,
                readinessTimeoutOverrideMs: Long?,
                slotIndex: Int?,
                verifyHttpsAfterCoreStart: Boolean
            ): TunnelStartOrchestrator.SmartCandidateResult {
                callRoutes += slotIndex to candidate.route
                // Fast cached attempt looks badly degraded (3200ms) -> rejected in favor of race
                if (slotIndex == null && candidate.route == RouteChain.AETHER) {
                    return TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = candidate,
                        route = candidate.route,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(candidate.route, emptyList(), 24808, null, null, emptyList()),
                        socksPort = 24808,
                        httpPort = null,
                        auth = null,
                        detectedEndpoint = null,
                        connectElapsedMs = 800L,
                        pingMs = 3_200,
                        usedSavedEndpoint = false,
                        usedQuickCache = true
                    )
                }
                if (candidate.route == RouteChain.AETHER_TOR || candidate.route == RouteChain.TOR_ONLY) {
                    return TunnelStartOrchestrator.SmartCandidateResult.Success(
                        candidate = candidate,
                        route = candidate.route,
                        plan = app.novavpn.core.process.BuiltLaunchPlan(candidate.route, emptyList(), 24808, null, null, emptyList()),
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
            }
            override suspend fun adoptWinnerAndStopLosers(winnerSlotIndex: Int?, loserSlotIndices: List<Int>) {}
        }

        val outcome = orchestrator.executeSmartAuto(
            backend = backend,
            settings = settings,
            profile = profile,
            networkKey = "wifi:censored",
            useFreshScan = false,
            compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 3_000L,
            isCancelled = { false },
            onProbeProgress = {},
            verifyHttpsAfterCoreStart = true
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        val ready = outcome as CoreProbeOutcome.Ready
        assertTrue(ready.route == RouteChain.AETHER_TOR || ready.route == RouteChain.TOR_ONLY)
        // Race slots must never contain Tor
        assertTrue(callRoutes.filter { it.first != null }.none { it.second == RouteChain.TOR_ONLY || it.second == RouteChain.AETHER_TOR })
        assertTrue(ready.smartAutoDecisionReason?.contains("degraded") == true)
    }
}
