package app.novavpn.core.firefox

import app.novavpn.domain.model.FirefoxSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class FirefoxCoreTest {

    @Test
    fun `countryArg maps fast to fastest pick to uppercase country and recommended to empty`() {
        assertEquals("fastest", FirefoxCore.countryArg(FirefoxSettings(mode = "fast", country = "de")))
        assertEquals("US", FirefoxCore.countryArg(FirefoxSettings(mode = "pick", country = "us")))
        assertEquals("", FirefoxCore.countryArg(FirefoxSettings(mode = "recommended", country = "nl")))
    }

    @Test
    fun `buildArgs enforces h2 when upstream is present and preserves h3 when direct`() {
        val settingsH3 = FirefoxSettings(mode = "fast", transport = "h3", ipVersion = "dual")
        val dataDir = File("/tmp/fxdata")

        val withUpstream = FirefoxCore.buildArgs(
            nativeLibDir = "/data/local/lib",
            dataDir = dataDir,
            listenAddress = "127.0.0.1:20817",
            settings = settingsH3,
            off = false,
            upstream = "127.0.0.1:20800"
        )
        assertEquals("h2", withUpstream[withUpstream.indexOf("-transport") + 1])
        assertEquals("fastest", withUpstream[withUpstream.indexOf("-country") + 1])
        assertEquals("127.0.0.1:20800", withUpstream[withUpstream.indexOf("-upstream") + 1])

        val direct = FirefoxCore.buildArgs(
            nativeLibDir = "/data/local/lib",
            dataDir = dataDir,
            listenAddress = "127.0.0.1:0",
            settings = settingsH3,
            off = true,
            upstream = null
        )
        assertEquals("h3", direct[direct.indexOf("-transport") + 1])
        assertTrue("-off" in direct)
        assertTrue("-upstream" !in direct)
    }

    @Test
    fun `parsePingNdjsonLine parses start location result and error events`() {
        val start = FirefoxCore.parsePingNdjsonLine("""{"type":"start","codes":["de","us"]}""")
        assertTrue(start is FxPingEvent.Start)
        assertEquals(listOf("DE", "US"), (start as FxPingEvent.Start).codes)

        val loc = FirefoxCore.parsePingNdjsonLine("""{"type":"location","location":{"code":"nl","name":"Netherlands","city":"Amsterdam","recommended":true,"ping_ms":94}}""")
        assertTrue(loc is FxPingEvent.Location)
        assertEquals("NL", (loc as FxPingEvent.Location).location.code)
        assertEquals(94L, loc.location.pingMs)
        assertTrue(loc.location.recommended)

        val res = FirefoxCore.parsePingNdjsonLine("""{"type":"result","locations":[{"code":"gb","name":"UK","ping_ms":140,"ping_error":""}]}""")
        assertTrue(res is FxPingEvent.Result)
        assertEquals(1, (res as FxPingEvent.Result).locations.size)

        val err = FirefoxCore.parsePingNdjsonLine("""{"type":"error","error":"timeout reaching relay"}""")
        assertTrue(err is FxPingEvent.Error)
        assertEquals("timeout reaching relay", (err as FxPingEvent.Error).message)
    }

    @Test
    fun `streamNdjsonBody decodes chunked NDJSON ping events incrementally`() {
        val line1 = """{"type":"start","codes":["DE"]}""" + "\n"
        val line2 = """{"type":"location","location":{"code":"DE","name":"Germany","ping_ms":88}}""" + "\n"
        val chunkedPayload = buildString {
            append(Integer.toHexString(line1.toByteArray().size)).append("\r\n").append(line1).append("\r\n")
            append(Integer.toHexString(line2.toByteArray().size)).append("\r\n").append(line2).append("\r\n")
            append("0\r\n\r\n")
        }

        val events = mutableListOf<FxPingEvent>()
        FirefoxCore.streamNdjsonBody(
            input = ByteArrayInputStream(chunkedPayload.toByteArray(Charsets.UTF_8)),
            chunked = true
        ) { events += it }

        assertEquals(2, events.size)
        assertTrue(events[0] is FxPingEvent.Start)
        assertTrue(events[1] is FxPingEvent.Location)
        assertEquals(88L, (events[1] as FxPingEvent.Location).location.pingMs)
    }

    @Test
    fun `parseStatusSnapshot readiness and fatal states`() {
        val jsonReady = org.json.JSONObject("""{"state":{"phase":"running","message":"Running"},"proxy":{"listen":"127.0.0.1:20137","country_code":"BE"},"connect_pending":false}""")
        val snapReady = FirefoxCore.parseStatusSnapshot(jsonReady)
        assertTrue(snapReady.isReadyForConnect)

        val jsonPending = org.json.JSONObject("""{"state":{"phase":"running","message":"Running"},"proxy":{"listen":"127.0.0.1:20137","country_code":"BE"},"connect_pending":true}""")
        val snapPending = FirefoxCore.parseStatusSnapshot(jsonPending)
        assertTrue(!snapPending.isReadyForConnect)

        val jsonNoProxy = org.json.JSONObject("""{"state":{"phase":"running","message":"Running"},"connect_pending":false}""")
        val snapNoProxy = FirefoxCore.parseStatusSnapshot(jsonNoProxy)
        assertTrue(!snapNoProxy.isReadyForConnect)

        val jsonWaiting = org.json.JSONObject("""{"state":{"phase":"waiting","code":"no_accounts"}}""")
        val snapWaiting = FirefoxCore.parseStatusSnapshot(jsonWaiting)
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        org.junit.Assert.assertNotNull(FirefoxCore.fatalStatusMessage(ctx, snapWaiting))

        val jsonError = org.json.JSONObject("""{"state":{"phase":"error","code":"proxy_port_in_use","message":"port busy"}}""")
        val snapError = FirefoxCore.parseStatusSnapshot(jsonError)
        org.junit.Assert.assertNotNull(FirefoxCore.fatalStatusMessage(ctx, snapError))
    }

    @Test
    fun `parseSignInResponse for HTTP 409 body returns step working and errorCode already_answered`() {
        val resp409 = FirefoxCore.Resp(
            code = 409,
            bytes = """{"error":"this sign-in is not waiting for input"}""".toByteArray(Charsets.UTF_8)
        )
        val signin409 = FirefoxCore.parseSignInResponse(resp409, fallbackId = "sid-123")
        org.junit.Assert.assertNotNull(signin409)
        assertEquals("working", signin409?.step)
        assertEquals("already_answered", signin409?.errorCode)
        assertEquals("sid-123", signin409?.id)
    }

    @Test
    fun `parseSignInResponse for HTTP 404 body returns step failed and errorCode unknown_sign_in`() {
        val resp404 = FirefoxCore.Resp(
            code = 404,
            bytes = """{"error":"unknown sign-in"}""".toByteArray(Charsets.UTF_8)
        )
        val signin404 = FirefoxCore.parseSignInResponse(resp404, fallbackId = "sid-456")
        org.junit.Assert.assertNotNull(signin404)
        assertEquals("failed", signin404?.step)
        assertEquals("unknown_sign_in", signin404?.errorCode)
        assertEquals("sid-456", signin404?.id)
    }

    @Test
    fun `isStaleSnapshot correctly identifies stale versus fresh snapshots`() {
        // Case 1: Stale (same need_* step and same updated timestamp)
        val prev1 = FxSignIn("1", "need_email_code", "", "", "", "", updated = "2026-03-01T12:00:00Z")
        val next1 = FxSignIn("1", "need_email_code", "", "", "", "", updated = "2026-03-01T12:00:00Z")
        assertTrue(isStaleSnapshot(prev1, next1))

        // Case 2: Stale (same need_captcha and same captcha base64)
        val prevCaptcha = FxSignIn("1", "need_captcha", "", "", "", captcha = "data:image/png;base64,abc")
        val nextCaptcha = FxSignIn("1", "need_captcha", "", "", "", captcha = "data:image/png;base64,abc")
        assertTrue(isStaleSnapshot(prevCaptcha, nextCaptcha))

        // Case 3: New captcha (different captcha image)
        val newCaptcha = FxSignIn("1", "need_captcha", "", "", "", captcha = "data:image/png;base64,xyz")
        assertFalse(isStaleSnapshot(prevCaptcha, newCaptcha))

        // Case 4: New step (e.g. need_captcha -> working or need_email_code)
        val working = FxSignIn("1", "working", "", "", "", "")
        assertFalse(isStaleSnapshot(prev1, working))
        assertFalse(isStaleSnapshot(prev1, FxSignIn("1", "need_totp", "", "", "", "")))

        // Case 5: New updated timestamp
        val updatedNext = FxSignIn("1", "need_email_code", "", "", "", "", updated = "2026-03-01T12:00:05Z")
        assertFalse(isStaleSnapshot(prev1, updatedNext))

        // Case 6: Finished steps are not stale waiting steps
        val done = FxSignIn("1", "done", "", "", "", "")
        assertFalse(isStaleSnapshot(done, done))
    }

    @Test
    fun `Op carries httpCode and body`() {
        val opSuccess = FirefoxCore.Op(ok = true, error = "", httpCode = 200, body = """{"ok":true}""")
        assertTrue(opSuccess.ok)
        assertEquals(200, opSuccess.httpCode)
        assertEquals("""{"ok":true}""", opSuccess.body)
        assertEquals("", opSuccess.error)

        val opFail = FirefoxCore.Op(ok = false, error = "expired", httpCode = 401, body = "Unauthorized")
        assertFalse(opFail.ok)
        assertEquals(401, opFail.httpCode)
        assertEquals("Unauthorized", opFail.body)
        assertEquals("expired", opFail.error)
    }

    @Test
    fun `fatalStatusMessage returns localized error for all 7 fatal codes`() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val fatalCodes = listOf(
            "no_accounts",
            "no_usable_account",
            "sign_in",
            "quota",
            "not_entitled",
            "region",
            "location_refused"
        )
        fatalCodes.forEach { code ->
            val snap = FxStatusSnapshot(
                phase = "error",
                connectPending = false,
                hasProxy = false,
                stateCode = code,
                stateReason = "",
                connectFailure = "",
                exitCountry = ""
            )
            val msg = FirefoxCore.fatalStatusMessage(ctx, snap)
            org.junit.Assert.assertNotNull("Expected fatal message for $code", msg)
            assertTrue("Expected non-blank message for $code", msg!!.isNotBlank())
            assertFalse("Expected localized message instead of raw 'Error: $code'", msg == "Error: $code")
        }
    }

    @Test
    fun `runFirefoxWithFallback tries Direct first, falls back to Aether H2 on non-fatal failure, stops on fatal, and next cycle starts Direct`() =
        kotlinx.coroutines.test.runTest {
            val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
            val orchestrator = app.novavpn.core.tun.TunnelStartOrchestrator(
                settingsRepo = app.novavpn.data.store.SettingsRepository(ctx),
                diagnostics = app.novavpn.core.net.DiagnosticsEngine(),
                delayFn = { }
            )
            val dummyPlan = app.novavpn.core.process.BuiltLaunchPlan(
                effectiveRoute = app.novavpn.domain.model.RouteChain.FIREFOX,
                stages = emptyList(),
                finalSocksPort = 20817,
                finalHttpPort = null,
                internalChainPort = null,
                sessionAuth = null,
                generatedConfigFiles = emptyList(),
                workDir = File("/tmp")
            )

            // 1. Direct failure + fxFallback=true -> Aether Firefox (H2) fallback
            val triedRoutes1 = mutableListOf<app.novavpn.domain.model.RouteChain>()
            val backendFallback = object : app.novavpn.core.tun.TunnelStartOrchestrator.SingleRouteBackend {
                override suspend fun stopAll(killOrphans: Boolean) = Unit
                override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
                override suspend fun runAttemptWithSpec(
                    useFreshScan: Boolean,
                    attemptProfile: app.novavpn.domain.model.VpnProfile
                ): app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult {
                    triedRoutes1 += attemptProfile.routeChain
                    return if (attemptProfile.routeChain == app.novavpn.domain.model.RouteChain.FIREFOX) {
                        app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult.Failed(
                            app.novavpn.core.tun.SmartAutoCandidate(app.novavpn.domain.model.RouteChain.FIREFOX, app.novavpn.domain.model.AetherProtocol.MASQUE),
                            "direct timeout",
                            app.novavpn.domain.model.DropReason.CONNECT_TIMEOUT
                        )
                    } else {
                        assertTrue(attemptProfile.masqueOverH2)
                        app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult.Success(
                            candidate = app.novavpn.core.tun.SmartAutoCandidate(app.novavpn.domain.model.RouteChain.AETHER_FIREFOX, app.novavpn.domain.model.AetherProtocol.MASQUE, masqueOverH2 = true),
                            route = app.novavpn.domain.model.RouteChain.AETHER_FIREFOX,
                            plan = dummyPlan.copy(effectiveRoute = app.novavpn.domain.model.RouteChain.AETHER_FIREFOX),
                            socksPort = 20817,
                            httpPort = null,
                            auth = null,
                            detectedEndpoint = "162.159.192.1:443",
                            connectElapsedMs = 3200L,
                            pingMs = null,
                            usedSavedEndpoint = false,
                            usedQuickCache = false,
                            effectiveProfile = attemptProfile
                        )
                    }
                }
            }
            val out1 = orchestrator.runFirefoxWithFallback(
                backend = backendFallback,
                profile = app.novavpn.domain.model.VpnProfile(id = "fx", name = "FX", routeChain = app.novavpn.domain.model.RouteChain.FIREFOX),
                fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
                networkKey = "cell:mci",
                useFreshScan = false,
                hadBeenConnectedOnce = false,
                compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
                isNetworkOnline = { true },
                waitForOnline = {},
                isCancelled = { false },
                onProbeProgress = {},
                verifyHttpsAfterCoreStart = false
            )
            assertEquals(listOf(app.novavpn.domain.model.RouteChain.FIREFOX, app.novavpn.domain.model.RouteChain.AETHER_FIREFOX), triedRoutes1)
            assertTrue(out1 is app.novavpn.core.tun.CoreProbeOutcome.Ready)
            assertEquals(app.novavpn.domain.model.RouteChain.AETHER_FIREFOX, (out1 as app.novavpn.core.tun.CoreProbeOutcome.Ready).route)

            // 2. Fatal error on Direct (INVALID_CONFIG) -> must NOT fall back to Aether
            val triedRoutes2 = mutableListOf<app.novavpn.domain.model.RouteChain>()
            val backendFatal = object : app.novavpn.core.tun.TunnelStartOrchestrator.SingleRouteBackend {
                override suspend fun stopAll(killOrphans: Boolean) = Unit
                override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
                override suspend fun runAttemptWithSpec(
                    useFreshScan: Boolean,
                    attemptProfile: app.novavpn.domain.model.VpnProfile
                ): app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult {
                    triedRoutes2 += attemptProfile.routeChain
                    return app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult.Failed(
                        app.novavpn.core.tun.SmartAutoCandidate(app.novavpn.domain.model.RouteChain.FIREFOX, app.novavpn.domain.model.AetherProtocol.MASQUE),
                        "sign_in required",
                        app.novavpn.domain.model.DropReason.INVALID_CONFIG
                    )
                }
            }
            val out2 = orchestrator.runFirefoxWithFallback(
                backend = backendFatal,
                profile = app.novavpn.domain.model.VpnProfile(id = "fx", name = "FX", routeChain = app.novavpn.domain.model.RouteChain.FIREFOX),
                fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
                networkKey = "cell:mci",
                useFreshScan = false,
                hadBeenConnectedOnce = false,
                compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
                isNetworkOnline = { true },
                waitForOnline = {},
                isCancelled = { false },
                onProbeProgress = {},
                verifyHttpsAfterCoreStart = false
            )
            assertEquals(listOf(app.novavpn.domain.model.RouteChain.FIREFOX), triedRoutes2)
            assertTrue(out2 is app.novavpn.core.tun.CoreProbeOutcome.Failure)

            // 3. Cycle 2 after both fail -> starts Direct again before trying Aether again
            val triedRoutes3 = mutableListOf<app.novavpn.domain.model.RouteChain>()
            var callCount = 0
            val backendRetryCycle = object : app.novavpn.core.tun.TunnelStartOrchestrator.SingleRouteBackend {
                override suspend fun stopAll(killOrphans: Boolean) = Unit
                override suspend fun runAttempt(useFreshScan: Boolean) = error("unused")
                override suspend fun runAttemptWithSpec(
                    useFreshScan: Boolean,
                    attemptProfile: app.novavpn.domain.model.VpnProfile
                ): app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult {
                    callCount++
                    triedRoutes3 += attemptProfile.routeChain
                    return if (callCount < 3) {
                        app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult.Failed(
                            app.novavpn.core.tun.SmartAutoCandidate(attemptProfile.routeChain, app.novavpn.domain.model.AetherProtocol.MASQUE),
                            "transient",
                            app.novavpn.domain.model.DropReason.CONNECT_TIMEOUT
                        )
                    } else {
                        app.novavpn.core.tun.TunnelStartOrchestrator.SmartCandidateResult.Success(
                            candidate = app.novavpn.core.tun.SmartAutoCandidate(attemptProfile.routeChain, app.novavpn.domain.model.AetherProtocol.MASQUE),
                            route = attemptProfile.routeChain,
                            plan = dummyPlan,
                            socksPort = 20817,
                            httpPort = null,
                            auth = null,
                            detectedEndpoint = null,
                            connectElapsedMs = 900L,
                            pingMs = null,
                            usedSavedEndpoint = false,
                            usedQuickCache = false,
                            effectiveProfile = attemptProfile
                        )
                    }
                }
            }
            val out3 = orchestrator.runFirefoxWithFallback(
                backend = backendRetryCycle,
                profile = app.novavpn.domain.model.VpnProfile(id = "fx", name = "FX", routeChain = app.novavpn.domain.model.RouteChain.FIREFOX),
                fxSettings = FirefoxSettings(viaAether = false, fxFallback = true),
                networkKey = "cell:mci",
                useFreshScan = false,
                hadBeenConnectedOnce = true,
                compiledGeo = app.novavpn.domain.routing.GeoDatParser.CompiledProfileGeoRules(),
                isNetworkOnline = { true },
                waitForOnline = {},
                isCancelled = { false },
                onProbeProgress = {},
                verifyHttpsAfterCoreStart = false
            )
            assertEquals(
                listOf(
                    app.novavpn.domain.model.RouteChain.FIREFOX,
                    app.novavpn.domain.model.RouteChain.AETHER_FIREFOX,
                    app.novavpn.domain.model.RouteChain.FIREFOX
                ),
                triedRoutes3
            )
            assertTrue(out3 is app.novavpn.core.tun.CoreProbeOutcome.Ready)
            assertEquals(app.novavpn.domain.model.RouteChain.FIREFOX, (out3 as app.novavpn.core.tun.CoreProbeOutcome.Ready).route)
        }
}
