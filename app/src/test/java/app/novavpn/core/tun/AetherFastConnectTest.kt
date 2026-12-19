package app.novavpn.core.tun

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.core.reconnect.DropCarrierPolicy
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoDatParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@kotlinx.coroutines.ExperimentalCoroutinesApi
class AetherFastConnectTest {

    private fun dummyPlan(route: RouteChain = RouteChain.AETHER_PSIPHON): BuiltLaunchPlan =
        BuiltLaunchPlan(
            effectiveRoute = route,
            stages = emptyList(),
            finalSocksPort = 24808,
            finalHttpPort = null,
            internalChainPort = null,
            sessionAuth = null,
            generatedConfigFiles = emptyList(),
            workDir = File("/tmp")
        )

    private fun readySuccess(
        route: RouteChain = RouteChain.AETHER_PSIPHON,
        useQuickCache: Boolean
    ): TunnelStartOrchestrator.SmartCandidateResult.Success {
        val candidate = SmartAutoCandidate(route, AetherProtocol.MASQUE, masqueOverH2 = true)
        return TunnelStartOrchestrator.SmartCandidateResult.Success(
            candidate = candidate,
            route = route,
            plan = dummyPlan(route),
            socksPort = 24808,
            httpPort = null,
            auth = null,
            detectedEndpoint = "162.159.192.1:443",
            connectElapsedMs = 850L,
            pingMs = null,
            usedSavedEndpoint = false,
            usedQuickCache = useQuickCache
        )
    }

    @Test
    fun `fail-fast detector matches connect-ip 400 and tunnel failed before validation`() {
        assertEquals("connect-ip_400", AetherCoreAdapter.failFastReason("[h2] connect-ip status: 400 Bad Request"))
        assertTrue(AetherCoreAdapter.isFailFastLine("ERR connect-ip status: 400"))
        assertEquals(
            "failed_before_validation",
            AetherCoreAdapter.failFastReason("WARN tunnel failed before validation; retrying")
        )
        assertFalse(AetherCoreAdapter.isFailFastLine("[h2] connect-ip status: 200 OK"))
    }

    @Test
    fun `single-route retry tries 3 attempts x 1s then drops orphans and runs 3 fresh-scan attempts`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val delays = mutableListOf<Long>()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = {
                delays += it
                delay(it)
            }
        )

        val scanModes = mutableListOf<Boolean>()
        var stopAllCalls = 0
        val backend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {
                if (killOrphans) stopAllCalls++
            }

            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult {
                scanModes += useFreshScan
                return if (scanModes.size < 4) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        SmartAutoCandidate(RouteChain.AETHER_PSIPHON, AetherProtocol.MASQUE),
                        "stalled"
                    )
                } else {
                    readySuccess(RouteChain.AETHER_PSIPHON, useQuickCache = !useFreshScan)
                }
            }
        }

        val outcome = orchestrator.executeSingleRouteRetry(
            backend = backend,
            profile = VpnProfile(id = "p", name = "P", routeChain = RouteChain.AETHER_PSIPHON, aetherProtocol = AetherProtocol.WIREGUARD),
            networkKey = "wifi:home",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 0L,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertTrue(outcome is CoreProbeOutcome.Ready)
        assertEquals(listOf(false, false, false, true), scanModes)
        assertEquals(1, stopAllCalls)
        assertEquals(listOf(1_000L, 1_000L), delays)
    }

    @Test
    fun `initial connect fails after 6 attempts while drop-recovery keeps trying every 20s and waits offline`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val delays = mutableListOf<Long>()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = {
                delays += it
                delay(it)
            }
        )

        var initialAttempts = 0
        val failingBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult {
                initialAttempts++
                return TunnelStartOrchestrator.SmartCandidateResult.Failed(
                    SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE),
                    "unreachable"
                )
            }
        }

        val failedOutcome = orchestrator.executeSingleRouteRetry(
            backend = failingBackend,
            profile = VpnProfile(id = "p1", name = "P1", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.WIREGUARD),
            networkKey = "cell:lte",
            useFreshScan = false,
            hadBeenConnectedOnce = false,
            compiledGeo = GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 0L,
            isCancelled = { false },
            onProbeProgress = {}
        )
        assertTrue(failedOutcome is CoreProbeOutcome.Failure)
        val fail = failedOutcome as CoreProbeOutcome.Failure
        assertEquals(app.novavpn.domain.model.SuggestedFixAction.TRY_SMART_AUTO, fail.suggestedFix)
        assertEquals(6, initialAttempts)

        // With hadBeenConnectedOnce = true: pauses 20s after 2nd cycle and waits offline before 7th attempt.
        delays.clear()
        var recoveryAttempts = 0
        var waitedForOnline = false
        var online = true
        val recoveringBackend = object : TunnelStartOrchestrator.SingleRouteBackend {
            override suspend fun stopAll(killOrphans: Boolean) {}
            override suspend fun runAttempt(useFreshScan: Boolean): TunnelStartOrchestrator.SmartCandidateResult {
                recoveryAttempts++
                if (recoveryAttempts == 6) {
                    online = false
                }
                return if (recoveryAttempts <= 6) {
                    TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        SmartAutoCandidate(RouteChain.AETHER, AetherProtocol.MASQUE),
                        "temporary loss"
                    )
                } else {
                    readySuccess(RouteChain.AETHER, useQuickCache = false)
                }
            }
        }

        val recoveredOutcome = orchestrator.executeSingleRouteRetry(
            backend = recoveringBackend,
            profile = VpnProfile(id = "p2", name = "P2", routeChain = RouteChain.AETHER, aetherProtocol = AetherProtocol.WIREGUARD),
            networkKey = "cell:lte",
            useFreshScan = false,
            hadBeenConnectedOnce = true,
            compiledGeo = GeoDatParser.CompiledProfileGeoRules(),
            startOverallMs = 0L,
            isNetworkOnline = { online },
            waitForOnline = {
                waitedForOnline = true
                online = true
            },
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertTrue(recoveredOutcome is CoreProbeOutcome.Ready)
        assertTrue(waitedForOnline)
        assertEquals(7, recoveryAttempts)
        assertTrue(delays.contains(TunnelStartOrchestrator.KEEP_TRYING_WAIT_MS))
    }

    @Test
    fun `DropCarrierPolicy alternates H2 and H3 only for non-reverse MASQUE transports`() {
        assertEquals(false, DropCarrierPolicy.nextMasqueOverH2OnDrop(true, AetherProtocol.MASQUE, RouteChain.AETHER))
        assertEquals(true, DropCarrierPolicy.nextMasqueOverH2OnDrop(false, AetherProtocol.MASQUE_IN_MASQUE, RouteChain.AETHER_PSIPHON))
        assertNull(DropCarrierPolicy.nextMasqueOverH2OnDrop(true, AetherProtocol.WIREGUARD, RouteChain.AETHER))
        assertNull(DropCarrierPolicy.nextMasqueOverH2OnDrop(true, AetherProtocol.MASQUE, RouteChain.PSIPHON_REVERSE))
        assertNull(DropCarrierPolicy.nextMasqueOverH2OnDrop(true, AetherProtocol.MASQUE, RouteChain.TOR_REVERSE))
    }
}
