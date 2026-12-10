package app.novavpn.core.firefox

import app.novavpn.domain.model.FirefoxSettings
import org.junit.Assert.assertEquals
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
}
