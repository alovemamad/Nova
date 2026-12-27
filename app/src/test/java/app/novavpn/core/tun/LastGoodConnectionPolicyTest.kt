package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LastGoodConnectionPolicyTest {

    private fun sampleEntry(
        masqueOverH2: Boolean = false,
        handshakeVia: String = "DE",
        gatewayEndpoint: String = "162.159.193.5:443",
        savedAtMs: Long = 1_000_000L,
        consecutiveFailures: Int = 0,
        cooldownUntilMs: Long = 0L
    ): LastGoodConnection = LastGoodConnection(
        route = RouteChain.AETHER_PSIPHON,
        protocol = AetherProtocol.MASQUE,
        masqueOverH2 = masqueOverH2,
        sni = "www.speedtest.net",
        handshakeVia = handshakeVia,
        exitCountry = "US",
        opener = "cloudflare",
        ipVersion = MasqueIpVersion.V4,
        gatewayEndpoint = gatewayEndpoint,
        mtu = 1280,
        savedAtMs = savedAtMs,
        lastSuccessAtMs = savedAtMs,
        successCount = 1,
        consecutiveFailures = consecutiveFailures,
        cooldownUntilMs = cooldownUntilMs
    )

    @Test
    fun `networkKey normalizes operator and transport`() {
        assertEquals("mci|cellular", LastGoodConnectionPolicy.networkKey(" MCI ", "CELLULAR"))
        assertEquals("unknown|wifi", LastGoodConnectionPolicy.networkKey("", "WiFi"))
        assertEquals("irancell|unknown", LastGoodConnectionPolicy.networkKey("Irancell", "  "))
    }

    @Test
    fun `budgetMsFor uses centralized RouteTimeoutBudgets (H3 30s, H2 20s, H2+Psiphon 40s, WG 10s)`() {
        val h3Via = sampleEntry(masqueOverH2 = false, handshakeVia = "DE").copy(route = RouteChain.AETHER)
        val h2 = sampleEntry(masqueOverH2 = true, handshakeVia = "").copy(route = RouteChain.AETHER)
        val h2Psiphon = sampleEntry(masqueOverH2 = true, handshakeVia = "")
        val wg = sampleEntry(masqueOverH2 = false).copy(protocol = AetherProtocol.WIREGUARD)

        assertEquals(30_000L, LastGoodConnectionPolicy.budgetMsFor(h3Via))
        assertEquals(20_000L, LastGoodConnectionPolicy.budgetMsFor(h2))
        assertEquals(40_000L, LastGoodConnectionPolicy.budgetMsFor(h2Psiphon))
        assertEquals(10_000L, LastGoodConnectionPolicy.budgetMsFor(wg))
    }

    @Test
    fun `isEligible enforces 6h TTL, cooldown, and 2-failure expiry`() {
        val baseTime = 1_000_000L
        val fresh = sampleEntry(savedAtMs = baseTime)

        assertTrue(LastGoodConnectionPolicy.isEligible(fresh, baseTime + LastGoodConnectionPolicy.TTL_MS - 1L))
        assertFalse(LastGoodConnectionPolicy.isEligible(fresh, baseTime + LastGoodConnectionPolicy.TTL_MS))
        assertFalse(LastGoodConnectionPolicy.isEligible(null, baseTime))

        val cooling = fresh.copy(consecutiveFailures = 1, cooldownUntilMs = baseTime + 60_000L)
        assertFalse(LastGoodConnectionPolicy.isEligible(cooling, baseTime + 30_000L))
        assertTrue(LastGoodConnectionPolicy.isEligible(cooling, baseTime + 60_000L))

        val expired = fresh.copy(consecutiveFailures = 2, cooldownUntilMs = 0L)
        assertFalse(LastGoodConnectionPolicy.isEligible(expired, baseTime + 1_000L))

        val smartAuto = fresh.copy(route = RouteChain.SMART_AUTO)
        assertFalse(LastGoodConnectionPolicy.isEligible(smartAuto, baseTime + 1_000L))

        val firefox = fresh.copy(route = RouteChain.FIREFOX)
        assertFalse(LastGoodConnectionPolicy.isEligible(firefox, baseTime + 1_000L))
    }

    @Test
    fun `recordFailure applies 10m cooldown and expires after 2 consecutive failures`() {
        val key = "mci|cellular"
        val t0 = 10_000_000L
        val initial = mapOf(key to sampleEntry(savedAtMs = t0))

        val after1 = LastGoodConnectionPolicy.recordFailure(initial, key, t0 + 1_000L)
        val e1 = after1[key]!!
        assertEquals(1, e1.consecutiveFailures)
        assertEquals(t0 + 1_000L + LastGoodConnectionPolicy.COOLDOWN_MS, e1.cooldownUntilMs)
        assertTrue(LastGoodConnectionPolicy.isOnCooldown(e1, t0 + 2_000L))
        assertFalse(LastGoodConnectionPolicy.isEligible(e1, t0 + 2_000L))
        assertTrue(LastGoodConnectionPolicy.isEligible(e1, e1.cooldownUntilMs))
        assertTrue(LastGoodConnectionPolicy.isSameGatewayOnCooldown(e1, "162.159.193.5:443", t0 + 2_000L))
        assertFalse(LastGoodConnectionPolicy.isSameGatewayOnCooldown(e1, "162.159.193.6:443", t0 + 2_000L))

        val after2 = LastGoodConnectionPolicy.recordFailure(after1, key, e1.cooldownUntilMs + 1_000L)
        val e2 = after2[key]!!
        assertEquals(2, e2.consecutiveFailures)
        assertFalse(LastGoodConnectionPolicy.isEligible(e2, e2.cooldownUntilMs + 1_000L))
    }

    @Test
    fun `recordSuccess resets failures and cooldown and increments successCount on same combo`() {
        val key = "mci|cellular"
        val t0 = 10_000_000L
        val entry = sampleEntry(savedAtMs = t0)

        val failedOnce = LastGoodConnectionPolicy.recordFailure(mapOf(key to entry), key, t0 + 5_000L)
        val recovered = LastGoodConnectionPolicy.recordSuccess(failedOnce, key, entry, t0 + 10_000L)
        val r = recovered[key]!!
        assertEquals(2, r.successCount)
        assertEquals(0, r.consecutiveFailures)
        assertEquals(0L, r.cooldownUntilMs)
        assertEquals(t0 + 10_000L, r.savedAtMs)
        assertTrue(LastGoodConnectionPolicy.isEligible(r, t0 + 11_000L))

        val differentCombo = entry.copy(gatewayEndpoint = "162.159.193.99:443")
        val replaced = LastGoodConnectionPolicy.recordSuccess(recovered, key, differentCombo, t0 + 20_000L)
        assertEquals(1, replaced[key]!!.successCount)
    }

    @Test
    fun `applyToProfile and endpointOverrideFor preserve saved connection fields`() {
        val base = VpnProfile(name = "Smart", routeChain = RouteChain.SMART_AUTO, mtu = 1400)
        val entry = sampleEntry(
            masqueOverH2 = false,
            handshakeVia = "NL",
            gatewayEndpoint = "162.159.192.1:2408"
        )
        val applied = LastGoodConnectionPolicy.applyToProfile(base, entry)
        assertEquals(RouteChain.AETHER_PSIPHON, applied.routeChain)
        assertEquals(AetherProtocol.MASQUE, applied.aetherProtocol)
        assertFalse(applied.masqueOverH2)
        assertEquals("www.speedtest.net", applied.masqueSni)
        assertEquals("NL", applied.exitCountry)
        assertEquals("US", applied.psiphonRegion)
        assertEquals("cloudflare", applied.opener)
        assertEquals(1280, applied.mtu)
        assertEquals("162.159.192.1:2408", LastGoodConnectionPolicy.endpointOverrideFor(entry))

        val invalidEp = entry.copy(gatewayEndpoint = "bad endpoint;rm -rf /")
        assertNull(LastGoodConnectionPolicy.endpointOverrideFor(invalidEp))
    }

    @Test
    fun `AppSettings serializes and deserializes lastGoodConnections map`() {
        val json = Json { ignoreUnknownKeys = true }
        val key = "mci|cellular"
        val settings = AppSettings(
            lastGoodConnections = mapOf(key to sampleEntry(savedAtMs = 5_000_000L))
        )
        val encoded = json.encodeToString(settings)
        val decoded = json.decodeFromString<AppSettings>(encoded)
        assertEquals(settings.lastGoodConnections[key], decoded.lastGoodConnections[key])
    }
}
