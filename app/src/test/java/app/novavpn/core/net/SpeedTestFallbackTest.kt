package app.novavpn.core.net

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTestFallbackTest {

    private fun fakeClient(handler: (okhttp3.Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun okResponse(req: okhttp3.Request, bodyBytes: Int = 0): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_2)
            .code(200)
            .message("OK")
            .body(ByteArray(bodyBytes) { 0x41 }.toResponseBody("application/octet-stream".toMediaType()))
            .build()

    @Test
    fun `403 on Cloudflare speed test falls back to mirror download and sets mobile User-Agent`() = runBlocking {
        val engine = DiagnosticsEngine()
        val seenAgents = mutableListOf<String?>()
        val seenNovaHeaders = mutableListOf<String?>()

        val client = fakeClient { req ->
            seenAgents += req.header("User-Agent")
            seenNovaHeaders += req.header(DiagnosticsEngine.NOVA_CLIENT_HEADER)
            val host = req.url.host
            when {
                req.url.encodedPath.contains("generate_204") -> okResponse(req, 0)
                req.method == "POST" && host == "speed.cloudflare.com" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(403)
                    .header("server", "cloudflare")
                    .header("cf-mitigated", "challenge")
                    .header("cf-ray", "ray-ul-403")
                    .message("Forbidden")
                    .body("".toResponseBody())
                    .build()
                req.method == "POST" -> okResponse(req, 0)
                host == "speed.cloudflare.com" -> Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(403)
                    .header("server", "cloudflare")
                    .header("cf-mitigated", "challenge")
                    .header("cf-ray", "ray-dl-403")
                    .message("Forbidden")
                    .body("".toResponseBody())
                    .build()
                else -> okResponse(req, 65_536)
            }
        }

        val res = engine.runSpeedAndBufferbloatTest(
            socksPort = 24808,
            auth = null,
            vpnConnected = true,
            downloadTargetBytes = 65_536L,
            uploadTargetBytes = 32_768L,
            httpClientOverride = client,
            onProgress = {}
        )

        assertTrue(res.isSuccess)
        val data = res.getOrThrow()
        assertEquals("cachefly.cachefly.net", data.downloadHost)
        assertEquals("postman-echo.com", data.uploadHost)
        assertTrue(seenAgents.all { it == DiagnosticsEngine.SPEED_MOBILE_USER_AGENT })
        assertTrue(seenNovaHeaders.all { it == DiagnosticsEngine.NOVA_CLIENT_VALUE })
        assertTrue("speed.cloudflare.com" in engine.blockedSpeedHostsSnapshot())
    }

    @Test
    fun `all download hosts returning 403 produce detailed non-generic failure in EN and FA`() = runBlocking {
        val engine = DiagnosticsEngine()
        val client = fakeClient { req ->
            if (req.url.encodedPath.contains("generate_204")) {
                okResponse(req, 0)
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_2)
                    .code(403)
                    .header("server", "cloudflare")
                    .header("cf-mitigated", "challenge")
                    .header("cf-ray", "cf-ray-xyz")
                    .message("Forbidden")
                    .body("".toResponseBody())
                    .build()
            }
        }

        val enRes = engine.runSpeedAndBufferbloatTest(
            socksPort = 24808,
            auth = null,
            vpnConnected = true,
            downloadTargetBytes = 65_536L,
            uploadTargetBytes = 32_768L,
            languageCode = "en",
            httpClientOverride = client,
            onProgress = {}
        )
        assertTrue(enRes.isSuccess)
        val enPartial = enRes.getOrThrow()
        assertEquals(0.0, enPartial.downloadMbps, 0.001)
        org.junit.Assert.assertNotNull(enPartial.baselineLatencyMs)
        val enMsg = enPartial.errorMessage.orEmpty()
        assertFalse(enMsg == "Download failed")
        assertTrue(enMsg.contains("Tested via tunnel"))
        assertTrue(enMsg.contains("HTTP 403"))
        assertTrue(enMsg.contains("server=cloudflare"))
        assertTrue(enMsg.contains("cf-mitigated=challenge"))
        assertTrue(enMsg.contains("cf-ray=cf-ray-xyz"))
        assertTrue(enMsg.contains("The test server refused this exit IP; trying another server"))

        // Second run with reset verifies FA message on 403
        engine.resetBlockedSpeedHosts()
        val faRes = engine.runSpeedAndBufferbloatTest(
            socksPort = 24808,
            auth = null,
            vpnConnected = true,
            downloadTargetBytes = 65_536L,
            uploadTargetBytes = 32_768L,
            languageCode = "fa",
            httpClientOverride = client,
            onProgress = {}
        )
        assertTrue(faRes.isSuccess)
        val faMsg = faRes.getOrThrow().errorMessage.orEmpty()
        assertTrue(faMsg.contains("تست از طریق تونل"))
        assertTrue(faMsg.contains("سرور تست این آی‌پی خروجی را رد کرد"))
    }

    @Test
    fun `429 skips blocked host for remainder of session on subsequent speed test runs`() = runBlocking {
        val engine = DiagnosticsEngine()
        val firstRunHosts = mutableListOf<String>()
        val secondRunHosts = mutableListOf<String>()
        var currentLog = firstRunHosts

        val client = fakeClient { req ->
            if (req.url.encodedPath.contains("generate_204")) {
                okResponse(req, 0)
            } else {
                val host = req.url.host
                currentLog += host
                if (host == "speed.cloudflare.com") {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_2)
                        .code(429)
                        .header("server", "cloudflare")
                        .message("Too Many Requests")
                        .body("".toResponseBody())
                        .build()
                } else {
                    okResponse(req, 32_768)
                }
            }
        }

        val first = engine.runSpeedAndBufferbloatTest(
            socksPort = null,
            auth = null,
            vpnConnected = false,
            downloadTargetBytes = 32_768L,
            uploadTargetBytes = 16_384L,
            httpClientOverride = client,
            onProgress = {}
        )
        assertTrue(first.isSuccess)
        assertTrue("speed.cloudflare.com" in firstRunHosts)
        assertTrue("speed.cloudflare.com" in engine.blockedSpeedHostsSnapshot())

        currentLog = secondRunHosts
        val second = engine.runSpeedAndBufferbloatTest(
            socksPort = null,
            auth = null,
            vpnConnected = false,
            downloadTargetBytes = 32_768L,
            uploadTargetBytes = 16_384L,
            httpClientOverride = client,
            onProgress = {}
        )
        assertTrue(second.isSuccess)
        assertFalse("speed.cloudflare.com" in secondRunHosts)
        assertEquals("cachefly.cachefly.net", second.getOrThrow().downloadHost)
    }
}
