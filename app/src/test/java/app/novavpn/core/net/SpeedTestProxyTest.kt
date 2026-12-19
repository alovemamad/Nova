package app.novavpn.core.net

import app.novavpn.core.SessionProxyAuth
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import app.novavpn.ui.NovaVpnViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class SpeedTestProxyTest {

    @Test
    fun `resolveSpeedTestTunnelProxy uses final tunnelSocksPort and auth across Psiphon and Firefox routes`() {
        val controllerAuth = SessionProxyAuth("u_ctrl", "p_ctrl")

        val psiphonStatus = VpnRuntimeStatus(
            state = VpnState.CONNECTED,
            activeRoute = RouteChain.AETHER_PSIPHON,
            socksPort = 10808,
            tunnelSocksPort = 10899,
            tunnelSocksUsesAuth = true,
            sessionProxyUser = "u_st",
            sessionProxyPass = "p_st"
        )
        val (psiphonPort, psiphonAuth) = NovaVpnViewModel.resolveSpeedTestTunnelProxy(psiphonStatus, controllerAuth)
        assertEquals(10899, psiphonPort)
        assertEquals(controllerAuth, psiphonAuth)

        val fallbackStatusAuth = NovaVpnViewModel.resolveSpeedTestTunnelProxy(psiphonStatus, null)
        assertEquals(10899, fallbackStatusAuth.first)
        assertEquals(SessionProxyAuth("u_st", "p_st"), fallbackStatusAuth.second)

        val firefoxStatus = VpnRuntimeStatus(
            state = VpnState.CONNECTED,
            activeRoute = RouteChain.AETHER_FIREFOX,
            socksPort = 20808,
            tunnelSocksPort = 20808,
            tunnelSocksUsesAuth = false
        )
        val (fxPort, fxAuth) = NovaVpnViewModel.resolveSpeedTestTunnelProxy(firefoxStatus, controllerAuth)
        assertEquals(20808, fxPort)
        assertNull(fxAuth)

        val disconnected = NovaVpnViewModel.resolveSpeedTestTunnelProxy(
            firefoxStatus.copy(state = VpnState.DISCONNECTED),
            controllerAuth
        )
        assertNull(disconnected.first)
        assertNull(disconnected.second)
    }

    @Test
    fun `speed test traverses authenticated local fake SOCKS5 proxy and logs SpeedTest tag`() = runBlocking {
        LogRepository.clear()
        val running = AtomicBoolean(true)
        val socksConnections = AtomicInteger(0)
        val httpPayload = ByteArray(128 * 1024) { 0x41 }

        val httpServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val socksServer = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))

        val httpThread = thread(isDaemon = true, name = "fake-http") {
            while (running.get()) {
                val client = runCatching { httpServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    handleHttpClient(client, httpPayload)
                }
            }
        }

        val socksThread = thread(isDaemon = true, name = "fake-socks5") {
            while (running.get()) {
                val client = runCatching { socksServer.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    socksConnections.incrementAndGet()
                    handleSocks5Client(client, expectedUser = "u_test", expectedPass = "p_test")
                }
            }
        }

        try {
            val baseUrl = "http://127.0.0.1:${httpServer.localPort}"
            val res = DiagnosticsEngine().runSpeedAndBufferbloatTest(
                socksPort = socksServer.localPort,
                auth = SessionProxyAuth("u_test", "p_test"),
                vpnConnected = true,
                probeUrl = "$baseUrl/probe",
                downloadUrl = "$baseUrl/down",
                uploadUrl = "$baseUrl/up",
                downloadTargetBytes = 64 * 1024L,
                uploadTargetBytes = 32 * 1024L,
                languageCode = "fa",
                probeUrls = listOf("$baseUrl/probe"),
                downloadUrls = listOf("$baseUrl/down"),
                uploadUrls = listOf("$baseUrl/up"),
                route = RouteChain.AETHER_PSIPHON.name,
                onProgress = {}
            )

            assertTrue("Expected speed test via fake SOCKS5 to succeed: ${res.exceptionOrNull()}", res.isSuccess)
            val speed = res.getOrThrow()
            assertTrue(speed.viaTunnel)
            assertTrue(socksConnections.get() > 0)
            assertEquals(64 * 1024L, speed.bytesDownloaded)
            assertEquals(32 * 1024L, speed.bytesUploaded)
            assertTrue(speed.downloadMbps > 0.0)
            assertTrue(speed.uploadMbps > 0.0)

            val speedLogs = LogRepository.lastLines(200).filter { it.contains("SpeedTest") }
            assertTrue(speedLogs.any { it.contains("port=${socksServer.localPort}") && it.contains("route=AETHER_PSIPHON") })
            assertTrue(speedLogs.any { it.contains("result route=AETHER_PSIPHON port=${socksServer.localPort}") })
        } finally {
            running.set(false)
            runCatching { httpServer.close() }
            runCatching { socksServer.close() }
            httpThread.join(500L)
            socksThread.join(500L)
        }
    }

    @Test
    fun `speed test failure returns clear Persian error and logs SpeedTest result`() = runBlocking {
        LogRepository.clear()
        val deadServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val deadPort = deadServer.localPort
        deadServer.close()

        val res = DiagnosticsEngine().runSpeedAndBufferbloatTest(
            socksPort = deadPort,
            auth = null,
            vpnConnected = true,
            probeUrl = "http://127.0.0.1:1/probe",
            downloadUrl = "http://127.0.0.1:1/down",
            uploadUrl = "http://127.0.0.1:1/up",
            languageCode = "fa",
            probeUrls = listOf("http://127.0.0.1:1/probe"),
            downloadUrls = listOf("http://127.0.0.1:1/down"),
            uploadUrls = listOf("http://127.0.0.1:1/up"),
            route = RouteChain.FIREFOX.name,
            onProgress = {}
        )

        assertTrue(res.isFailure)
        val msg = res.exceptionOrNull()?.message
        assertNotNull(msg)
        assertTrue(msg!!.isNotBlank() && msg != "-")
        assertTrue("Expected Persian error message, got: $msg", msg.contains("تست") || msg.contains("سرور آزمایش"))

        val logs = LogRepository.lastLines(200).filter { it.contains("SpeedTest") }
        assertTrue(logs.any { it.contains("route=FIREFOX") && it.contains("port=$deadPort") && it.contains("result=failed") })
    }

    private fun handleHttpClient(socket: Socket, payload: ByteArray) {
        socket.use { sock ->
            sock.soTimeout = 5_000
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            while (true) {
                val headers = readHttpHeaders(inp) ?: break
                val firstLine = headers.lineSequence().firstOrNull().orEmpty()
                val isPost = firstLine.startsWith("POST ")
                val contentLen = headers.lineSequence()
                    .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                    ?.substringAfter(':')
                    ?.trim()
                    ?.toIntOrNull()
                    ?: 0
                if (contentLen > 0) {
                    var rem = contentLen
                    val buf = ByteArray(8192)
                    while (rem > 0) {
                        val n = inp.read(buf, 0, minOf(buf.size, rem))
                        if (n <= 0) break
                        rem -= n
                    }
                }
                when {
                    firstLine.contains("/probe") || isPost -> {
                        val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: keep-alive\r\n\r\nok"
                        out.write(resp.toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }
                    firstLine.contains("/down") -> {
                        val slice = payload.copyOfRange(0, minOf(payload.size, 64 * 1024))
                        val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${slice.size}\r\nConnection: keep-alive\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.write(slice)
                        out.flush()
                    }
                    else -> {
                        val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        out.write(resp.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        break
                    }
                }
            }
        }
    }

    private fun readHttpHeaders(inp: InputStream): String? {
        val sb = StringBuilder()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = inp.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return sb.toString()
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
            if (sb.length > 16_384) return null
        }
    }

    private fun handleSocks5Client(client: Socket, expectedUser: String?, expectedPass: String?) {
        client.use { sock ->
            sock.soTimeout = 5_000
            val inp = sock.getInputStream()
            val out = sock.getOutputStream()
            val ver = inp.read()
            val nMethods = inp.read()
            if (ver != 0x05 || nMethods <= 0) return
            val methods = ByteArray(nMethods)
            if (!readFully(inp, methods)) return

            if (expectedUser != null && expectedPass != null) {
                out.write(byteArrayOf(0x05, 0x02))
                out.flush()
                val authVer = inp.read()
                val uLen = inp.read()
                if (authVer != 0x01 || uLen < 0) return
                val uBytes = ByteArray(uLen)
                if (!readFully(inp, uBytes)) return
                val pLen = inp.read()
                if (pLen < 0) return
                val pBytes = ByteArray(pLen)
                if (!readFully(inp, pBytes)) return
                val ok = String(uBytes, Charsets.UTF_8) == expectedUser &&
                    String(pBytes, Charsets.UTF_8) == expectedPass
                out.write(byteArrayOf(0x01, if (ok) 0x00 else 0x01))
                out.flush()
                if (!ok) return
            } else {
                out.write(byteArrayOf(0x05, 0x00))
                out.flush()
            }

            val reqHead = ByteArray(4)
            if (!readFully(inp, reqHead)) return
            val atyp = reqHead[3].toInt() and 0xFF
            val targetHost = when (atyp) {
                0x01 -> {
                    val ip = ByteArray(4)
                    if (!readFully(inp, ip)) return
                    InetAddress.getByAddress(ip).hostAddress ?: "127.0.0.1"
                }
                0x03 -> {
                    val len = inp.read()
                    if (len <= 0) return
                    val h = ByteArray(len)
                    if (!readFully(inp, h)) return
                    String(h, Charsets.UTF_8)
                }
                0x04 -> {
                    val ip = ByteArray(16)
                    if (!readFully(inp, ip)) return
                    InetAddress.getByAddress(ip).hostAddress ?: "::1"
                }
                else -> return
            }
            val portBytes = ByteArray(2)
            if (!readFully(inp, portBytes)) return
            val targetPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

            Socket(targetHost, targetPort).use { upstream ->
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                out.flush()
                val t1 = thread(isDaemon = true) { pipe(inp, upstream.getOutputStream()) }
                pipe(upstream.getInputStream(), out)
                t1.join(500L)
            }
        }
    }

    private fun readFully(inp: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun pipe(inp: InputStream, out: OutputStream) {
        val buf = ByteArray(8192)
        runCatching {
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                out.flush()
            }
        }
    }
}
