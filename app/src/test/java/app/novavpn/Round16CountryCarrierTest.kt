package app.novavpn

import app.novavpn.core.antifilter.AntiFilterCause
import app.novavpn.core.antifilter.AntiFilterScopeKey
import app.novavpn.core.antifilter.AntiFilterStore
import app.novavpn.core.antifilter.AttemptState
import app.novavpn.core.antifilter.InMemoryAntiFilterStorage
import app.novavpn.core.antifilter.Remedy
import app.novavpn.core.antifilter.RemedyApplier
import app.novavpn.core.antifilter.RemedyExecutor
import app.novavpn.core.antifilter.RemedyKind
import app.novavpn.core.net.diag.DiagnosticsPlaybook
import app.novavpn.core.net.diag.NetworkKnowledgeStore
import app.novavpn.core.net.diag.SniRankResult
import app.novavpn.core.net.diag.SniUploadRanker
import app.novavpn.core.process.HandshakeWatchdogAction
import app.novavpn.core.process.PsiphonHandshakeWatchdog
import app.novavpn.core.process.PsiphonHealthTracker
import app.novavpn.core.tun.CountryFallbackPolicy
import app.novavpn.core.tun.LearnedComboPolicy
import app.novavpn.core.tun.MasqueFallbackLadder
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class Round16CountryCarrierTest {

    @Before
    fun setUp() {
        NetworkKnowledgeStore.clearRegistryForTests()
        LearnedComboPolicy.clearInMemoryBlocks()
        PsiphonHealthTracker.clearForTests()
        SniUploadRanker.clearAllForTests()
    }

    @After
    fun tearDown() {
        NetworkKnowledgeStore.clearRegistryForTests()
        LearnedComboPolicy.clearInMemoryBlocks()
        PsiphonHealthTracker.clearForTests()
        SniUploadRanker.clearAllForTests()
    }

    // (الف) US با شکست h2+psiphon ⇒ تلاش بعدی H3+psiphon
    @Test
    fun a_usH2PsiphonFailure_rotatesToH3PsiphonNext() {
        val next = CountryFallbackPolicy.nextUntriedCarrier(
            failedCarrierTag = "h2+psiphon",
            triedCarriers = setOf("h2+psiphon")
        )
        assertEquals(CountryFallbackPolicy.CountryCarrier.H3_PSIPHON, next)

        val logLine = CountryFallbackPolicy.formatCarrierRotateLog(
            country = "US",
            fromCarrier = "h2+psiphon",
            toCarrier = next!!.tag,
            reason = CountryFallbackPolicy.REASON_PSIPHON_NO_TRAFFIC
        )
        assertEquals(
            "Carrier rotate country=US from=h2+psiphon to=h3+psiphon reason=psiphon_no_traffic",
            logLine
        )

        assertEquals(
            CountryFallbackPolicy.CountryCarrier.H3_VIA,
            CountryFallbackPolicy.nextUntriedCarrier(
                failedCarrierTag = "h3+psiphon",
                triedCarriers = setOf("h2+psiphon", "h3+psiphon")
            )
        )
        assertNull(
            CountryFallbackPolicy.nextUntriedCarrier(
                failedCarrierTag = "h3+via",
                triedCarriers = setOf("h2+psiphon", "h3+psiphon", "h3+via")
            )
        )
    }

    // (ب) NetProfile quic=true + آخرین موفقیت BE با H3 ⇒ US اول H3+psiphon را امتحان می‌کند
    @Test
    fun b_quicOpenAndRecentBeH3Success_usTriesH3PsiphonBeforeLearnedH2() {
        val now = 1_750_000_000_000L
        val netKey = "mci:43211"

        // Recent real H3+psiphon success for BE on the same network key
        NetworkKnowledgeStore.recordH3NetworkSuccess(
            networkKey = netKey,
            country = "BE",
            carrier = "h3+psiphon",
            nowMs = now - 60_000L
        )
        assertTrue(NetworkKnowledgeStore.hasRecentH3Success(netKey, now))
        assertFalse(
            NetworkKnowledgeStore.hasRecentH3Success(
                netKey,
                now + NetworkKnowledgeStore.H3_NETWORK_SUCCESS_TTL_MS + 1_000L
            )
        )

        val preferH3 = CountryFallbackPolicy.shouldPreferH3OverLearnedH2(
            netProfileQuicReachable = true,
            hasRecentH3SuccessOnNetwork = NetworkKnowledgeStore.hasRecentH3Success(netKey, now),
            requestedCountry = "US"
        )
        assertTrue(preferH3)

        val learnedH2 = LearnedMasqueCombo(
            sni = "grok.com",
            masqueOverH2 = true,
            ipVersion = MasqueIpVersion.V4,
            usesPsiphon = true,
            consecutiveFailures = 0,
            lastWorkedAtMs = now - 10_000L
        )
        val usProfile = VpnProfile(
            id = "us_test",
            name = "US",
            routeChain = RouteChain.AETHER_PSIPHON,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            masqueSni = "grok.com",
            exitCountry = "US",
            psiphonRegion = "US"
        )

        val seq = MasqueFallbackLadder.buildSequence(
            profile = usProfile,
            fallbackList = listOf("grok.com", "speed.cloudflare.com"),
            hasGlobalIpv6 = false,
            learnedCombo = learnedH2,
            networkOperatorKey = netKey,
            nowMs = now,
            operatorId = OperatorId.MCI,
            allowCarrierAlternation = true,
            h3ViaAvailable = true,
            preferH3PsiphonFirst = preferH3
        )

        assertTrue(seq.isNotEmpty())
        val first = seq.first()
        assertFalse("Expected H3 first before learned H2", first.masqueOverH2)
        assertTrue("Expected usesPsiphon=true on first H3+psiphon step", first.usesPsiphon)
        assertEquals("", first.handshakeVia)
        assertEquals("h3+psiphon", first.carrierTag(usProfile.aetherProtocol, usProfile.routeChain))
    }

    // (ج) Remedy با evidence=knowledge_base_* و ms=0 ⇒ failure حساب نمی‌شود و کاندید بعدی واقعی تست می‌شود
    @Test
    fun c_instantKnowledgeBaseRemedyAt0ms_isNotCountedAsFailure() = runBlocking {
        var fakeNow = 10_000L
        val storage = InMemoryAntiFilterStorage()
        val store = AntiFilterStore(storage = storage, nowMs = { fakeNow })
        val scope = AntiFilterScopeKey(operatorKey = "mci:43211", simId = "1", transport = "cellular")
        val kbRemedy = Remedy(
            kind = RemedyKind.ENABLE_HANDSHAKE_VIA,
            cause = AntiFilterCause.QUIC_UDP443_BLOCKED,
            params = mapOf("country" to "US"),
            evidence = "knowledge_base_last_good",
            confidence = 0.9
        )
        val realRemedy = Remedy(
            kind = RemedyKind.FALLBACK_ROUTE,
            cause = AntiFilterCause.TCP443_CF_BLOCKED,
            params = mapOf("route" to RouteChain.FIREFOX.name, "country" to "US"),
            evidence = "last_resort_firefox",
            confidence = 0.5
        )
        val calls = mutableListOf<String>()
        val executor = object : RemedyExecutor {
            override suspend fun applyAndReconnect(candidateState: AttemptState): Boolean {
                calls += candidateState.routeName
                return if (candidateState.routeName == RouteChain.FIREFOX.name) {
                    fakeNow += 1_500L
                    true
                } else {
                    // Instant 0ms return (no real tunnel run)
                    false
                }
            }

            override suspend fun verifyTunnelTraffic(): Result<Int> = Result.success(120)

            override suspend fun rollback(previousState: AttemptState) {
                calls += "rollback"
            }
        }
        val applier = RemedyApplier(
            store = store,
            executor = executor,
            nowMs = { fakeNow }
        )
        val summary = applier.applyFirstWorking(
            scope = scope,
            initialState = AttemptState(routeName = RouteChain.AETHER_PSIPHON.name, exitCountry = "US"),
            remedies = listOf(kbRemedy, realRemedy)
        )

        assertTrue(summary.succeeded)
        assertEquals(realRemedy, summary.appliedRemedy)
        val firstAttempt = summary.attempts.first()
        assertEquals("skipped", firstAttempt.result)
        assertEquals(0L, firstAttempt.durationMs)
        assertFalse("Must not rollback when instant KB remedy was never run", calls.contains("rollback"))
        val storedJson = storage.readJson().orEmpty()
        assertFalse(
            "Instant KB remedy must not record negative outcome",
            storedJson.contains("ENABLE_HANDSHAKE_VIA")
        )
    }

    // (د) همه kbps=0 ⇒ ترتیب SNI تغییر نمی‌کند
    @Test
    fun d_allZeroKbps_sniOrderIsNotUpdated() {
        val original = listOf("grok.com", "www.chess.com", "speed.cloudflare.com")
        val allZero = original.map {
            SniRankResult(
                sni = it,
                ok = false,
                isCloudflare = false,
                uploadKbps = 0.0,
                rttMs = Long.MAX_VALUE,
                error = "timeout"
            )
        }
        assertFalse(SniUploadRanker.hasValidMeasurements(allZero))
        val reordered = SniUploadRanker.applyRankOrder("mci:43211", original)
        assertEquals(original, reordered)
    }

    @Test
    fun p3AndP5_watchdog18sBudgetAndScopedPsiphonNoTrafficMark() {
        val wd = PsiphonHandshakeWatchdog()
        assertEquals(HandshakeWatchdogAction.START_TIMER, wd.onLine("[handoff] starting psiphon in US", 0L))
        assertEquals(HandshakeWatchdogAction.EXTEND_TIMER, wd.onLine("psiphon in US can leave from DE", 5_000L))
        assertEquals(18_000L, wd.effectiveTimeoutMs)
        assertEquals(HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA, wd.onTimerExpired(18_000L))

        PsiphonHealthTracker.recordStartupMs("AETHER_PSIPHON", "US", 12_000L)
        PsiphonHealthTracker.recordStartupMs("AETHER_PSIPHON", "BE", 4_900L)
        assertTrue(PsiphonHealthTracker.isSlow("AETHER_PSIPHON", "US"))
        assertFalse(PsiphonHealthTracker.isSlow("AETHER_PSIPHON", "BE"))

        val now = 1_750_000_000_000L
        NetworkKnowledgeStore.markPsiphonNoTraffic(
            key = "mci:43211",
            country = "US",
            carrier = "h2+psiphon",
            nowMs = now,
            source = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
            evidence = "timeout"
        )
        assertTrue(NetworkKnowledgeStore.isPsiphonNoTraffic("mci:43211", "US", "h2+psiphon", now))
        assertFalse(NetworkKnowledgeStore.isPsiphonNoTraffic("mci:43211", "BE", "h2+psiphon", now))
        assertFalse("Must NOT mark generic H2 suspicious", LearnedComboPolicy.isH2Suspicious("mci:43211", now))
    }
}
