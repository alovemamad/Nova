package app.novavpn.core.antifilter

import app.novavpn.domain.model.RouteChain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AntiFilterTest {

    private val defaultScope = AntiFilterScopeKey.from("mci", 1, "cellular")

    @Test
    fun `diagnoseRemedies covers all 8 X1_2 rules`() {
        val scan = AntiFilterScanResult(
            scope = defaultScope,
            scannedAtMs = 1_000L,
            durationMs = 500L,
            viaTunnel = false,
            gateways = listOf(GatewayProbeEntry("162.159.198.2", 4443, 85L)),
            sniResults = listOf(
                SniScanEntry("bad.example.com", "162.159.198.2:4443", ok = false, rejectReason = SniRejectReason.THROTTLED),
                SniScanEntry("good.cloudflare.com", "162.159.198.2:4443", ok = true, isCloudflare = true, uploadKbps = 180.0)
            ),
            quicReachable = false,
            dns = DnsScanSummary(poisoned = true, dohReachable = false),
            probedMtu = 1360,
            ipv4Works = true,
            ipv6Working = false,
            tcp443CfBlocked = true
        )
        val remedies = AntiFilterDiagnosis.diagnoseRemedies(
            scan = scan,
            ctx = RemedyContext(
                hasCountry = true,
                currentGateway = "162.159.198.1:443",
                currentSni = "bad.example.com",
                currentMtu = 1500,
                wireGuardDead = true
            )
        )
        val causes = remedies.map { it.cause }.toSet()
        assertTrue(AntiFilterCause.H3_BLOCKED in causes)
        assertTrue(AntiFilterCause.GATEWAY_FILTERED in causes)
        assertTrue(AntiFilterCause.SNI_THROTTLED in causes)
        assertTrue(AntiFilterCause.TCP443_CF_BLOCKED in causes)
        assertTrue(AntiFilterCause.DNS_POISONED in causes)
        assertTrue(AntiFilterCause.MTU_BLACK_HOLE in causes)
        assertTrue(AntiFilterCause.IPV6_BROKEN in causes)
        assertTrue(AntiFilterCause.WIREGUARD_DEAD in causes)

        val h3Remedy = remedies.first { it.cause == AntiFilterCause.H3_BLOCKED }
        assertEquals("true", h3Remedy.params["usePsiphon"])
        assertEquals(Remedy.H3_BLOCK_TTL_MS, h3Remedy.ttlMs)
    }

    @Test
    fun `diagnoseRemedies selects h2_v6 when only ipv6 path works`() {
        val scan = AntiFilterScanResult(
            scope = defaultScope,
            scannedAtMs = 1_000L,
            durationMs = 100L,
            viaTunnel = false,
            ipv4Works = false,
            ipv6Working = true,
            h2V6Works = true
        )
        val remedies = AntiFilterDiagnosis.diagnoseRemedies(scan)
        assertTrue(remedies.any { it.kind == RemedyKind.PREFER_H2_V6 && it.cause == AntiFilterCause.IPV6_ONLY_WORKS })
    }

    @Test
    fun `remedyApplier keeps winning remedy and rolls back failures within budget of 4`() = runBlocking {
        var now = 10_000L
        val store = AntiFilterStore(InMemoryAntiFilterStorage(), nowMs = { now })
        val rollbacks = mutableListOf<AttemptState>()
        var attempts = 0
        val executor = object : RemedyExecutor {
            override suspend fun applyAndReconnect(candidateState: AttemptState): Boolean {
                attempts++
                now += 100L
                return candidateState.sni == "ok.cloudflare.com"
            }

            override suspend fun verifyTunnelTraffic(): Result<Int> = Result.success(42)

            override suspend fun rollback(previousState: AttemptState) {
                rollbacks.add(previousState)
            }
        }
        val applier = RemedyApplier(store, executor, nowMs = { now })
        val initial = AttemptState(sni = "orig.com", mtu = 1500)
        val list = listOf(
            Remedy(RemedyKind.SET_MTU, AntiFilterCause.MTU_BLACK_HOLE, mapOf("mtu" to "1380"), "ev", 0.9),
            Remedy(RemedyKind.SWITCH_SNI, AntiFilterCause.SNI_THROTTLED, mapOf("sni" to "ok.cloudflare.com"), "ev", 0.8),
            Remedy(RemedyKind.DISABLE_IPV6, AntiFilterCause.IPV6_BROKEN, emptyMap(), "ev", 0.7)
        )
        val summary = applier.applyFirstWorking(defaultScope, initial, list)
        assertTrue(summary.succeeded)
        assertEquals(2, attempts)
        assertEquals(1, rollbacks.size)
        assertEquals(initial, rollbacks.first())
        assertEquals(RemedyKind.SWITCH_SNI, summary.appliedRemedy?.kind)
        assertEquals(42, summary.verifyLatencyMs)

        // Verify store learned positive remedy and only returns it for SMART_AUTO
        assertNotNull(store.bestRemedyFor(defaultScope, RouteChain.SMART_AUTO))
        assertNull(store.bestRemedyFor(defaultScope, RouteChain.AETHER))
    }

    @Test
    fun `remedyApplier enforces max 4 remedies budget`() = runBlocking {
        val store = AntiFilterStore(InMemoryAntiFilterStorage())
        var count = 0
        val executor = object : RemedyExecutor {
            override suspend fun applyAndReconnect(candidateState: AttemptState): Boolean {
                count++
                return false
            }
            override suspend fun verifyTunnelTraffic(): Result<Int> = Result.failure(IllegalStateException("fail"))
            override suspend fun rollback(previousState: AttemptState) {}
        }
        val applier = RemedyApplier(store, executor)
        val remedies = (1..6).map {
            Remedy(RemedyKind.SWITCH_SNI, AntiFilterCause.SNI_THROTTLED, mapOf("sni" to "s$it.com"), "e", 0.5)
        }
        val summary = applier.applyFirstWorking(defaultScope, AttemptState(), remedies)
        assertFalse(summary.succeeded)
        assertTrue(summary.rolledBack)
        assertEquals(4, count)
    }

    @Test
    fun `remedyApplier treats cancellation neutrally without negative learning`() = runBlocking {
        val store = AntiFilterStore(InMemoryAntiFilterStorage())
        val executor = object : RemedyExecutor {
            override suspend fun applyAndReconnect(candidateState: AttemptState): Boolean {
                throw CancellationException("user stop")
            }
            override suspend fun verifyTunnelTraffic(): Result<Int> = Result.success(10)
            override suspend fun rollback(previousState: AttemptState) {}
        }
        val applier = RemedyApplier(store, executor)
        val threw = try {
            applier.applyFirstWorking(
                defaultScope,
                AttemptState(),
                listOf(Remedy(RemedyKind.DISABLE_IPV6, AntiFilterCause.IPV6_BROKEN, emptyMap(), "e", 0.5))
            )
            false
        } catch (_: CancellationException) {
            true
        }
        assertTrue(threw)
        assertTrue(store.allEntries(defaultScope).isEmpty())
    }

    @Test
    fun `antiFilterStore respects TTL, SIM-change clearing, and cooldown`() = runBlocking {
        var now = 1_000_000L
        val store = AntiFilterStore(InMemoryAntiFilterStorage(), nowMs = { now })
        val h3Remedy = Remedy(RemedyKind.SWITCH_H2_PSIPHON, AntiFilterCause.H3_BLOCKED, emptyMap(), "ev", 0.9)
        store.recordOutcome(defaultScope, h3Remedy, worked = true)
        assertTrue(store.isH3Blocked(defaultScope))

        // After 6h+1ms H3 block expires
        now += Remedy.H3_BLOCK_TTL_MS + 1L
        assertFalse(store.isH3Blocked(defaultScope))

        // SIM change clears entries
        store.recordOutcome(defaultScope, Remedy(RemedyKind.SET_MTU, AntiFilterCause.MTU_BLACK_HOLE, mapOf("mtu" to "1380"), "e", 0.8), true)
        val otherSimScope = AntiFilterScopeKey.from("mci", 2, "cellular")
        assertTrue(store.allEntries(otherSimScope).isEmpty())

        // 10 min auto-trigger cooldown
        assertTrue(store.canAutoTrigger(otherSimScope))
        store.markAutoTriggered(otherSimScope)
        assertFalse(store.canAutoTrigger(otherSimScope))
        now += AntiFilterStore.AUTO_TRIGGER_COOLDOWN_MS + 1L
        assertTrue(store.canAutoTrigger(otherSimScope))
    }

    @Test
    fun `antiFilterScanner works end-to-end with fake backend`() = runBlocking {
        val fakeBackend = object : AntiFilterProbeBackend {
            override suspend fun probeGateway(host: String, port: Int, sni: String, timeoutMs: Int): GatewayProbeEntry? =
                if (host == "162.159.198.1" && port == 443) GatewayProbeEntry(host, port, 40L, probeSni = sni) else null

            override suspend fun probeSni(gatewayHost: String, gatewayPort: Int, sni: String, uploadBytes: Int, minUploadKbps: Double, timeoutMs: Int): SniScanEntry =
                if (sni == "www.cloudflare.com") {
                    SniScanEntry(sni, "$gatewayHost:$gatewayPort", ok = true, connected = true, isCloudflare = true, colo = "FRA", rttMs = 45L, uploadKbps = 240.0, uploadedBytes = uploadBytes)
                } else {
                    SniScanEntry(sni, "$gatewayHost:$gatewayPort", ok = false, connected = true, isCloudflare = true, rejectReason = SniRejectReason.THROTTLED)
                }

            override suspend fun probeReachability(target: MasquePresets.ReachabilityTarget, socksHost: String?, socksPort: Int?, timeoutMs: Int): ReachabilityEntry =
                ReachabilityEntry(target.id, target.host, reachable = target.id == "cloudflare", viaTunnel = socksPort != null, rttMs = 30L)

            override suspend fun probeInTunnelDns(socksHost: String, socksPort: Int, timeoutMs: Int): Boolean = true
            override suspend fun probeMtuStep(targetHost: String, mtu: Int, timeoutMs: Int): Boolean = mtu <= 1400
        }
        val scanner = AntiFilterScanner(backend = fakeBackend)
        val result = scanner.scan(
            scope = defaultScope,
            userSnis = listOf("www.cloudflare.com", "chatgpt.com")
        )
        assertFalse(result.cancelled)
        assertEquals("162.159.198.1:443", result.bestGateway?.endpoint)
        assertEquals("www.cloudflare.com", result.bestSni?.sni)
        assertEquals(1400, result.probedMtu)
        assertTrue(result.blockedServices.any { it.serviceId == "telegram" })
    }

    @Test
    fun `i0 throttled classification mobile upload threshold and i2 opendns`() = runBlocking {
        assertEquals(20.0, AntiFilterScanConfig.defaultMinUploadKbpsForTransport("cellular"), 0.01)
        assertEquals(50.0, AntiFilterScanConfig.defaultMinUploadKbpsForTransport("wifi"), 0.01)
        assertTrue(
            app.novavpn.core.net.diag.DnsProviderAnalyzer.DEFAULT_PROVIDERS.any { it.server == "208.67.222.222" }
        )

        val throttledBackend = object : AntiFilterProbeBackend {
            override suspend fun probeGateway(host: String, port: Int, sni: String, timeoutMs: Int): GatewayProbeEntry? =
                if (host == "162.159.198.1" && port == 443) GatewayProbeEntry(host, port, 35L, probeSni = sni) else null

            override suspend fun probeSni(gatewayHost: String, gatewayPort: Int, sni: String, uploadBytes: Int, minUploadKbps: Double, timeoutMs: Int): SniScanEntry =
                SniScanEntry(sni, "$gatewayHost:$gatewayPort", ok = false, connected = true, isCloudflare = true, uploadKbps = 8.0, rejectReason = SniRejectReason.THROTTLED)

            override suspend fun probeReachability(target: MasquePresets.ReachabilityTarget, socksHost: String?, socksPort: Int?, timeoutMs: Int): ReachabilityEntry =
                ReachabilityEntry(target.id, target.host, reachable = false, viaTunnel = false)

            override suspend fun probeInTunnelDns(socksHost: String, socksPort: Int, timeoutMs: Int): Boolean = false
            override suspend fun probeMtuStep(targetHost: String, mtu: Int, timeoutMs: Int): Boolean = true
        }
        val netProf = app.novavpn.core.net.NetworkProfile(
            operatorKey = "mci",
            atMs = 1L,
            udpOpen = true,
            udpScore = 4,
            quicReachable = true,
            h2Port = 443,
            h2LatencyMs = 80L,
            dnsPoisoned = true,
            tcp443 = true,
            notes = emptyList()
        )
        val result = AntiFilterScanner(
            backend = throttledBackend,
            config = AntiFilterScanConfig(minUploadKbps = AntiFilterScanConfig.defaultMinUploadKbpsForTransport("cellular"))
        ).scan(scope = defaultScope, userSnis = listOf("grok.com", "chatgpt.com"), existingProfile = netProf)

        assertTrue(result.bestSni == null)
        assertTrue(result.throttledSnis.isNotEmpty())
        assertTrue(result.throttledSnis.all { it.isThrottled })
        assertTrue(result.notes.any { it.startsWith("h2_sni_empty_quic_open(") })
    }
}
