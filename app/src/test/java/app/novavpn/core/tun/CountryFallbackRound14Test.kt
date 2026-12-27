package app.novavpn.core.tun

import app.novavpn.core.net.diag.DiagnosticsPlaybook
import app.novavpn.core.net.diag.NetworkKnowledgeStore
import app.novavpn.core.process.HandshakeWatchdogAction
import app.novavpn.core.process.PsiphonHandshakeWatchdog
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Unit tests for ROUND 14 (Y1–Y3):
 * - (a) Helper timeout with US -> soft budget 15s->30s (cap 40s), fallback order via_retry -> h2_psiphon(US) -> iran
 * - (b) All fail -> temporary Iran fallback notice + chip=IR while preserving requestedCountry=US
 * - (c) Country-scoped learned/last_good: IR/NONE never used for or overwriting US
 */
class CountryFallbackRound14Test {

    @Before
    fun setUp() {
        NetworkKnowledgeStore.clearRegistryForTests()
    }

    @Test
    fun y1a_helperTimeoutWithUs_plansH2PsiphonUsNotRequestedNone() {
        val stages = CountryFallbackPolicy.planFallbackStages("US")
        assertEquals(
            listOf(
                CountryFallbackPolicy.Stage.VIA_RETRY,
                CountryFallbackPolicy.Stage.H2_PSIPHON,
                CountryFallbackPolicy.Stage.IRAN
            ),
            stages
        )
        assertEquals(
            "Country fallback requested=US stage=h2_psiphon reason=helper_timeout",
            CountryFallbackPolicy.formatLogLine("US", CountryFallbackPolicy.Stage.H2_PSIPHON)
        )

        val baseProfile = VpnProfile(
            name = "Smart",
            routeChain = RouteChain.AETHER,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            exitCountry = "US"
        )
        val baseStep = MasqueAttemptSpec(
            sni = "www.speedtest.net",
            masqueOverH2 = false,
            handshakeVia = "US"
        )
        val (h2Profile, h2Step) = CountryFallbackPolicy.buildH2PsiphonFallback(baseProfile, baseStep, "US")
        assertEquals(RouteChain.AETHER_PSIPHON, h2Profile.routeChain)
        assertTrue(h2Profile.masqueOverH2)
        assertEquals("US", h2Profile.psiphonRegion)
        assertEquals("US", h2Profile.exitCountry)
        assertTrue(h2Step.usesPsiphon)
        assertTrue(h2Step.masqueOverH2)
        assertFalse(h2Step.suppressExitCountryH3)
    }

    @Test
    fun y1b_allFail_iranFallbackNoticeAndIrChipPreserveRequestedCountry() {
        val notice = CountryFallbackPolicy.SessionFallbackNotice(
            requestedCountry = "US",
            actualCountry = "IR",
            stage = CountryFallbackPolicy.Stage.IRAN
        )
        assertEquals("US", notice.requestedCountry)
        assertEquals("IR", notice.chipCountryCode)
        assertEquals("آمریکا الان در دسترس نبود؛ با IP ایران وصل شدم", notice.message(isPersian = true))
        assertEquals("US wasn't reachable right now; connected with an Iran IP", notice.message(isPersian = false))
    }

    @Test
    fun y2_softHelperBudget_extendsTo30sOnCanLeaveFromAndCapsAt40s() {
        val wd = PsiphonHandshakeWatchdog(
            initialTimeoutMs = 15_000L,
            extendedTimeoutMs = 30_000L,
            maxTimeoutMs = 40_000L
        )
        assertEquals(HandshakeWatchdogAction.START_TIMER, wd.onLine("[handoff] starting psiphon in US", 0L))
        assertEquals(15_000L, wd.effectiveTimeoutMs)
        assertEquals(HandshakeWatchdogAction.EXTEND_TIMER, wd.onLine("psiphon in US can leave from DE,NL", 10_000L))
        assertEquals(30_000L, wd.effectiveTimeoutMs)
        // Not expired yet at 20s
        assertEquals(HandshakeWatchdogAction.NONE, wd.onTimerExpired(20_000L))
        // Further progress extends once to hard cap 40s (never beyond)
        assertEquals(HandshakeWatchdogAction.EXTEND_TIMER, wd.onLine("connected server US", 25_000L))
        assertEquals(40_000L, wd.effectiveTimeoutMs)
        // Extra progress cannot exceed 40s
        assertEquals(HandshakeWatchdogAction.NONE, wd.onLine("tunnels established", 30_000L))
        assertEquals(40_000L, wd.effectiveTimeoutMs)
        // Expires at 40s
        assertEquals(HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA, wd.onTimerExpired(40_000L))

        // psiphon_slow mark must enforce source=real_tunnel and TTL <= 30m
        val now = 1_750_000_000_000L
        NetworkKnowledgeStore.markPsiphonSlow(
            key = "AETHER_PSIPHON",
            nowMs = now,
            source = DiagnosticsPlaybook.EvidenceSource.REAL_TUNNEL,
            ttlMs = 60L * 60_000L, // capped to 30m
            evidence = "helper_timeout_40s"
        )
        assertTrue(NetworkKnowledgeStore.isPsiphonSlow("AETHER_PSIPHON", now + 29L * 60_000L))
        assertFalse(NetworkKnowledgeStore.isPsiphonSlow("AETHER_PSIPHON", now + 31L * 60_000L))
    }

    @Test
    fun y3c_countryScopedKeysAndSaveGating_isolateIrFromUs() {
        val usKey = LastGoodConnectionPolicy.networkKey("mci", "cellular", "US")
        val noneKey = LastGoodConnectionPolicy.networkKey("mci", "cellular", "")
        assertEquals("mci|cellular|us", usKey)
        assertEquals("mci|cellular|none", noneKey)
        assertFalse(usKey == noneKey)

        val irEntry = LastGoodConnection(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            sni = "grok.com",
            handshakeVia = "",
            exitCountry = ""
        )
        assertTrue(LastGoodConnectionPolicy.isCompatibleWithRequestedCountry(irEntry, ""))
        assertFalse(LastGoodConnectionPolicy.isCompatibleWithRequestedCountry(irEntry, "US"))

        assertFalse(CountryFallbackPolicy.shouldAllowSaveForRequestedCountry("US", "IR"))
        assertFalse(CountryFallbackPolicy.shouldAllowSaveForRequestedCountry("US", ""))
        assertTrue(CountryFallbackPolicy.shouldAllowSaveForRequestedCountry("US", "US"))
        assertTrue(CountryFallbackPolicy.shouldAllowSaveForRequestedCountry("", "IR"))
    }
}
