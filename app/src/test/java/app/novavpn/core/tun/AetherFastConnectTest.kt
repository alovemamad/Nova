package app.novavpn.core.tun

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.novavpn.core.net.DiagnosticsEngine
import app.novavpn.core.process.AetherCoreAdapter
import app.novavpn.core.process.BuiltLaunchPlan
import app.novavpn.data.store.SettingsRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.NetworkCacheFailureState
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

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
            sessionAuth = null,
            generatedConfigFiles = emptyList(),
            workDir = File("/tmp")
        )

    private fun readyResult(
        kind: TunnelStartOrchestrator.HedgedAttemptKind,
        route: RouteChain = RouteChain.AETHER_PSIPHON,
        scanMs: Long,
        validationMs: Long,
        totalMs: Long
    ): TunnelStartOrchestrator.RaceAttemptResult.Ready {
        val candidate = SmartAutoCandidate(route, AetherProtocol.MASQUE, masqueOverH2 = true)
        return TunnelStartOrchestrator.RaceAttemptResult.Ready(
            kind = kind,
            success = TunnelStartOrchestrator.SmartCandidateResult.Success(
                candidate = candidate,
                route = route,
                plan = dummyPlan(route),
                socksPort = if (kind == TunnelStartOrchestrator.HedgedAttemptKind.HEDGE) 25101 else 24808,
                httpPort = null,
                auth = null,
                detectedEndpoint = "162.159.192.1:443",
                connectElapsedMs = totalMs,
                pingMs = 62,
                usedSavedEndpoint = kind == TunnelStartOrchestrator.HedgedAttemptKind.CACHED,
                usedQuickCache = false
            ),
            scanMs = scanMs,
            validationMs = validationMs,
            totalMs = totalMs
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
    fun `cached succeeds without hedge under 3500ms`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = { delay(it) }
        )

        var hedgeLaunched = false
        val driver = object : TunnelStartOrchestrator.AetherRaceDriver {
            override suspend fun launchAndAwait(
                kind: TunnelStartOrchestrator.HedgedAttemptKind,
                isTurboHedge: Boolean,
                validateSecs: Int,
                onValidationProgress: (Long) -> Unit,
                onTunnelValidated: (Long) -> Unit,
                onHandleCreated: (suspend () -> Unit) -> Unit
            ): TunnelStartOrchestrator.RaceAttemptResult {
                if (kind == TunnelStartOrchestrator.HedgedAttemptKind.HEDGE) {
                    hedgeLaunched = true
                }
                delay(200L)
                onValidationProgress(testScheduler.currentTime)
                delay(700L)
                onTunnelValidated(testScheduler.currentTime)
                return readyResult(kind, scanMs = 200L, validationMs = 700L, totalMs = 900L)
            }
        }

        val summary = orchestrator.executeHedgedAetherRace(
            driver = driver,
            canTryCached = true,
            skipReasonTag = "used",
            adaptiveValidateSecs = 8,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertFalse(hedgeLaunched)
        assertEquals("cached", summary.winnerSource)
        assertEquals("no", summary.hedgeStatus)
        assertEquals("900ms", summary.cachedStatus)
    }

    @Test
    fun `cached stall at 3500ms launches parallel turbo hedge and hedge wins and kills cached`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = { delay(it) }
        )

        var cachedStopped = false
        val driver = object : TunnelStartOrchestrator.AetherRaceDriver {
            override suspend fun launchAndAwait(
                kind: TunnelStartOrchestrator.HedgedAttemptKind,
                isTurboHedge: Boolean,
                validateSecs: Int,
                onValidationProgress: (Long) -> Unit,
                onTunnelValidated: (Long) -> Unit,
                onHandleCreated: (suspend () -> Unit) -> Unit
            ): TunnelStartOrchestrator.RaceAttemptResult {
                return if (kind == TunnelStartOrchestrator.HedgedAttemptKind.CACHED) {
                    onHandleCreated { cachedStopped = true }
                    delay(200L)
                    onValidationProgress(testScheduler.currentTime)
                    // Stalls past 3500ms validation stall threshold (8000ms+)
                    delay(9_000L)
                    readyResult(kind, scanMs = 200L, validationMs = 9_000L, totalMs = 9_200L)
                } else {
                    // Hedge started at t=3700ms finishes in 1400ms (t=5100ms)
                    onHandleCreated {}
                    delay(600L)
                    onValidationProgress(testScheduler.currentTime)
                    delay(800L)
                    onTunnelValidated(testScheduler.currentTime)
                    readyResult(kind, scanMs = 600L, validationMs = 800L, totalMs = 1_400L)
                }
            }
        }

        val summary = orchestrator.executeHedgedAetherRace(
            driver = driver,
            canTryCached = true,
            skipReasonTag = "used",
            adaptiveValidateSecs = 8,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertEquals("hedge", summary.winnerSource)
        assertEquals("started at 3700ms", summary.hedgeStatus)
        assertEquals(5_100L, testScheduler.currentTime)
        assertTrue(cachedStopped)
    }

    @Test
    fun `cached fail-fast connect-ip 400 triggers immediate hedge instead of waiting`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = { delay(it) }
        )

        val driver = object : TunnelStartOrchestrator.AetherRaceDriver {
            override suspend fun launchAndAwait(
                kind: TunnelStartOrchestrator.HedgedAttemptKind,
                isTurboHedge: Boolean,
                validateSecs: Int,
                onValidationProgress: (Long) -> Unit,
                onTunnelValidated: (Long) -> Unit,
                onHandleCreated: (suspend () -> Unit) -> Unit
            ): TunnelStartOrchestrator.RaceAttemptResult {
                return if (kind == TunnelStartOrchestrator.HedgedAttemptKind.CACHED) {
                    delay(300L)
                    TunnelStartOrchestrator.RaceAttemptResult.FailFast(
                        tag = "connect-ip_400",
                        reason = "[h2] connect-ip status: 400",
                        atMs = testScheduler.currentTime,
                        scanMs = 300L,
                        validationMs = 0L
                    )
                } else {
                    delay(500L)
                    delay(700L)
                    readyResult(kind, scanMs = 500L, validationMs = 700L, totalMs = 1_200L)
                }
            }
        }

        val summary = orchestrator.executeHedgedAetherRace(
            driver = driver,
            canTryCached = true,
            skipReasonTag = "used",
            adaptiveValidateSecs = 8,
            isCancelled = { false },
            onProbeProgress = {}
        )

        assertEquals("hedge", summary.winnerSource)
        assertEquals("failed-fast(connect-ip_400)", summary.cachedStatus)
        assertEquals("started at 300ms", summary.hedgeStatus)
        assertEquals(1_500L, testScheduler.currentTime)
    }

    @Test
    fun `cancelling hedged race stops both cached and hedge processes`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        var cancelled = false
        val orchestrator = TunnelStartOrchestrator(
            settingsRepo = SettingsRepository(ctx),
            diagnostics = DiagnosticsEngine(),
            nowMsProvider = { testScheduler.currentTime },
            elapsedMsProvider = { testScheduler.currentTime },
            delayFn = { delay(it) }
        )

        val stopCount = AtomicInteger(0)
        val driver = object : TunnelStartOrchestrator.AetherRaceDriver {
            override suspend fun launchAndAwait(
                kind: TunnelStartOrchestrator.HedgedAttemptKind,
                isTurboHedge: Boolean,
                validateSecs: Int,
                onValidationProgress: (Long) -> Unit,
                onTunnelValidated: (Long) -> Unit,
                onHandleCreated: (suspend () -> Unit) -> Unit
            ): TunnelStartOrchestrator.RaceAttemptResult {
                onHandleCreated { stopCount.incrementAndGet() }
                if (kind == TunnelStartOrchestrator.HedgedAttemptKind.CACHED) {
                    delay(100L)
                    onValidationProgress(testScheduler.currentTime)
                }
                delay(20_000L)
                return readyResult(kind, scanMs = 100L, validationMs = 1_000L, totalMs = 1_100L)
            }
        }

        val job = launch {
            orchestrator.executeHedgedAetherRace(
                driver = driver,
                canTryCached = true,
                skipReasonTag = "used",
                adaptiveValidateSecs = 8,
                isCancelled = { cancelled },
                onProbeProgress = {}
            )
        }
        advanceTimeBy(4_000L)
        runCurrent()
        cancelled = true
        job.cancel()
        job.join()

        assertEquals(2, stopCount.get())
    }

    @Test
    fun `two consecutive cached failures trigger 20m turbo-first cooldown and adaptive validateSecs`() {
        val t0 = 1_000_000L
        val afterFirstFail = TunnelStartOrchestrator.nextNetworkCacheFailureState(
            previous = NetworkCacheFailureState(),
            cachedSucceededWithoutHedge = false,
            cachedFailed = true,
            validationDurationMs = 7_500L,
            validationTimedOut = false,
            nowMs = t0
        )
        assertEquals(1, afterFirstFail.consecutiveFailures)
        assertEquals(0L, afterFirstFail.turboFirstUntilMs)
        assertEquals(12, afterFirstFail.adaptiveValidateSecs)

        val afterSecondFail = TunnelStartOrchestrator.nextNetworkCacheFailureState(
            previous = afterFirstFail,
            cachedSucceededWithoutHedge = false,
            cachedFailed = true,
            validationDurationMs = 11_000L,
            validationTimedOut = true,
            nowMs = t0 + 10_000L
        )
        assertEquals(2, afterSecondFail.consecutiveFailures)
        assertEquals(t0 + 10_000L + TunnelStartOrchestrator.TURBO_FIRST_COOLDOWN_MS, afterSecondFail.turboFirstUntilMs)
        assertEquals(15, afterSecondFail.adaptiveValidateSecs)
        assertEquals(
            15,
            TunnelStartOrchestrator.computeAdaptiveValidateSecs(afterSecondFail, VpnProfile.DEFAULT_VALIDATE_SECS)
        )

        val afterFastSuccess = TunnelStartOrchestrator.nextNetworkCacheFailureState(
            previous = afterSecondFail,
            cachedSucceededWithoutHedge = true,
            cachedFailed = false,
            validationDurationMs = 1_200L,
            validationTimedOut = false,
            nowMs = t0 + 50_000L
        )
        assertEquals(0, afterFastSuccess.consecutiveFailures)
        assertEquals(0L, afterFastSuccess.turboFirstUntilMs)
        assertEquals(12, afterFastSuccess.adaptiveValidateSecs)

        val breakdown = TunnelStartOrchestrator.formatConnectBreakdownLine(
            probeMeta = CoreProbeOutcome.Ready(
                route = RouteChain.AETHER_PSIPHON,
                plan = dummyPlan(),
                socksPort = 24808,
                httpPort = null,
                auth = null,
                initialPingMs = 55,
                cachedStatus = "failed-fast(connect-ip_400)",
                hedgeStatus = "started at 300ms",
                scanMs = 500L,
                validationMs = 700L,
                winnerLabel = "AETHER_PSIPHON/MASQUE/H2/hedge"
            ),
            route = RouteChain.AETHER_PSIPHON,
            carrier = "MASQUE/H2",
            totalMs = 1_500L,
            engineTag = "sing-box",
            engineStartMs = 120L
        )
        assertTrue(breakdown.startsWith("ConnectBreakdown:"))
        assertTrue(breakdown.contains("cached=failed-fast(connect-ip_400)"))
        assertTrue(breakdown.contains("hedge=started at 300ms"))
        assertTrue(breakdown.contains("scan=500ms"))
        assertTrue(breakdown.contains("validation=700ms"))
        assertTrue(breakdown.contains("winner=AETHER_PSIPHON/MASQUE/H2/hedge"))
        assertTrue(breakdown.contains("total=1500ms"))
        assertTrue(breakdown.contains("engine=sing-box"))
        assertTrue(breakdown.contains("engineStartMs=120ms"))
    }
}
