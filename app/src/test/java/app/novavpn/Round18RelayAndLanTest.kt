package app.novavpn

import app.novavpn.core.SessionProxyAuth
import app.novavpn.core.net.FixedPortSocksRelay
import app.novavpn.core.net.LanShareHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class Round18RelayAndLanTest {

    private inner class MockSocks5EchoServer(
        private val tag: String,
        private val expectedAuth: SessionProxyAuth? = null
    ) {
        private val running = AtomicBoolean(true)
        private val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0))
        }
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "mock-socks-$tag").apply { isDaemon = true }
        }
        val port: Int get() = server.localPort

        init {
            pool.submit {
                while (running.get() && !server.isClosed) {
                    val s = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    pool.submit { handle(s) }
                }
            }
        }

        private fun handle(s: Socket) {
            s.use { sock ->
                val inp = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val ver = inp.read()
                if (ver != 0x05) return
                val n = inp.read()
                if (n <= 0) return
                val methods = ByteArray(n)
                readExact(inp, methods)
                if (expectedAuth != null) {
                    out.write(byteArrayOf(0x05, 0x02))
                    out.flush()
                    if (inp.read() != 0x01) return
                    val uLen = inp.read()
                    val u = ByteArray(uLen).also { readExact(inp, it) }.toString(StandardCharsets.UTF_8)
                    val pLen = inp.read()
                    val p = ByteArray(pLen).also { readExact(inp, it) }.toString(StandardCharsets.UTF_8)
                    val ok = u == expectedAuth.username && p == expectedAuth.password
                    out.write(byteArrayOf(0x01, if (ok) 0x00 else 0x01))
                    out.flush()
                    if (!ok) return
                } else {
                    out.write(byteArrayOf(0x05, 0x00))
                    out.flush()
                }
                // CONNECT request
                val req = ByteArray(4)
                readExact(inp, req)
                when (req[3].toInt() and 0xFF) {
                    0x01 -> readExact(inp, ByteArray(6))
                    0x03 -> {
                        val len = inp.read()
                        readExact(inp, ByteArray(len + 2))
                    }
                    0x04 -> readExact(inp, ByteArray(18))
                    else -> return
                }
                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0))
                out.flush()

                // Echo prefixed with tag
                val buf = ByteArray(1024)
                val read = inp.read(buf)
                if (read > 0) {
                    val reply = "$tag:${String(buf, 0, read, StandardCharsets.UTF_8)}"
                    out.write(reply.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                }
            }
        }

        fun close() {
            running.set(false)
            runCatching { server.close() }
            pool.shutdownNow()
        }
    }

    private fun readExact(inp: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = inp.read(buf, off, buf.size - off)
            if (n < 0) throw IllegalStateException("EOF")
            off += n
        }
    }

    private fun socksRoundTrip(
        relayPort: Int,
        auth: SessionProxyAuth?,
        payload: String
    ): Pair<Boolean, String> {
        Socket("127.0.0.1", relayPort).use { s ->
            s.soTimeout = 3_000
            val out: OutputStream = s.getOutputStream()
            val inp = BufferedInputStream(s.getInputStream())
            if (auth != null) {
                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                val g = ByteArray(2).also { readExact(inp, it) }
                if (g[1].toInt() != 0x02) return false to "bad_method"
                val ub = auth.username.toByteArray(StandardCharsets.UTF_8)
                val pb = auth.password.toByteArray(StandardCharsets.UTF_8)
                out.write(0x01)
                out.write(ub.size)
                out.write(ub)
                out.write(pb.size)
                out.write(pb)
                out.flush()
                val ar = ByteArray(2).also { readExact(inp, it) }
                if (ar[1].toInt() != 0x00) return false to "auth_rejected"
            } else {
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                val g = ByteArray(2).also { readExact(inp, it) }
                if (g[1].toInt() != 0x00) return false to "bad_method"
            }
            out.write(byteArrayOf(0x05, 0x01, 0x00, 0x01, 1, 1, 1, 1, 0x00, 0x50))
            out.flush()
            val rep = ByteArray(10).also { readExact(inp, it) }
            if (rep[1].toInt() != 0x00) return false to "connect_failed_${rep[1]}"
            out.write(payload.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            val buf = ByteArray(256)
            val n = inp.read(buf)
            return true to if (n > 0) String(buf, 0, n, StandardCharsets.UTF_8) else ""
        }
    }

    @Test
    fun s1_relayAuthPipeUpstreamSwapAndPortBusyFallback() {
        val logs = CopyOnWriteArrayList<String>()
        val upAuth1 = SessionProxyAuth("up1", "secret1")
        val upAuth2 = SessionProxyAuth("up2", "secret2")
        val upstream1 = MockSocks5EchoServer("U1", expectedAuth = upAuth1)
        val upstream2 = MockSocks5EchoServer("U2", expectedAuth = upAuth2)
        val busyHolder = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("127.0.0.1", 0))
        }
        val relay = FixedPortSocksRelay(logger = { logs.add(it) }, upstreamReadyTimeoutMs = 2_000L)
        val clientCreds = SessionProxyAuth("nova_fixed", "fixedpass123")
        try {
            val res = relay.startOrUpdate(
                bindHost = "127.0.0.1",
                requestedPort = busyHolder.localPort,
                clientAuth = clientCreds,
                upstream = FixedPortSocksRelay.UpstreamTarget("127.0.0.1", upstream1.port, upAuth1),
                enforcePrivateLanAcl = false
            )
            assertTrue("Expected fallback port when requested port is busy", res.portFallbackUsed)
            assertTrue(res.actualPort != busyHolder.localPort)
            assertTrue(logs.any { it.contains("FixedRelay port busy ${busyHolder.localPort} -> ${res.actualPort}") })

            // Wrong auth rejected
            val bad = socksRoundTrip(res.actualPort, SessionProxyAuth("nova_fixed", "wrong"), "ping")
            assertFalse(bad.first)
            assertEquals("auth_rejected", bad.second)

            // Valid auth pipes cleanly to upstream1
            val ok1 = socksRoundTrip(res.actualPort, clientCreds, "hello")
            assertTrue(ok1.first)
            assertEquals("U1:hello", ok1.second)

            // Change upstream port & session auth mid-flight without closing relay listener
            relay.updateUpstream(FixedPortSocksRelay.UpstreamTarget("127.0.0.1", upstream2.port, upAuth2))
            assertEquals(res.actualPort, relay.listeningPort)
            val ok2 = socksRoundTrip(res.actualPort, clientCreds, "world")
            assertTrue(ok2.first)
            assertEquals("U2:world", ok2.second)
            assertTrue(logs.any { it.contains("FixedRelay upstream changed old=${upstream1.port} new=${upstream2.port}") })

            // UDP ASSOCIATE rejected with 0x07
            Socket("127.0.0.1", res.actualPort).use { s ->
                s.soTimeout = 3_000
                val out = s.getOutputStream()
                val inp = BufferedInputStream(s.getInputStream())
                out.write(byteArrayOf(0x05, 0x01, 0x02))
                out.flush()
                readExact(inp, ByteArray(2))
                val ub = clientCreds.username.toByteArray(StandardCharsets.UTF_8)
                val pb = clientCreds.password.toByteArray(StandardCharsets.UTF_8)
                out.write(0x01); out.write(ub.size); out.write(ub); out.write(pb.size); out.write(pb)
                out.flush()
                readExact(inp, ByteArray(2))
                // CMD = 0x03 (UDP ASSOCIATE)
                out.write(byteArrayOf(0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                out.flush()
                val rep = ByteArray(10).also { readExact(inp, it) }
                assertEquals(0x07, rep[1].toInt() and 0xFF)
            }
        } finally {
            relay.stop()
            busyHolder.close()
            upstream1.close()
            upstream2.close()
        }
    }

    @Test
    fun s2_privateLanAddressDetectionAndHotspotInterfaces() {
        assertTrue(LanShareHelper.isPrivateLanIpv4("10.0.0.1"))
        assertTrue(LanShareHelper.isPrivateLanIpv4("10.255.255.254"))
        assertTrue(LanShareHelper.isPrivateLanIpv4("172.16.0.1"))
        assertTrue(LanShareHelper.isPrivateLanIpv4("172.31.255.254"))
        assertTrue(LanShareHelper.isPrivateLanIpv4("192.168.43.1"))
        assertTrue(LanShareHelper.isPrivateLanIpv4("169.254.1.2"))

        assertFalse(LanShareHelper.isPrivateLanIpv4("8.8.8.8"))
        assertFalse(LanShareHelper.isPrivateLanIpv4("172.15.255.255"))
        assertFalse(LanShareHelper.isPrivateLanIpv4("172.32.0.1"))
        assertFalse(LanShareHelper.isPrivateLanIpv4("192.169.1.1"))
        assertFalse(LanShareHelper.isPrivateLanIpv4("100.64.0.1"))
        assertFalse(LanShareHelper.isPrivateLanIpv4("not-an-ip"))

        assertTrue(FixedPortSocksRelay.isClientAllowedForLan(InetAddress.getByName("192.168.43.55")))
        assertTrue(FixedPortSocksRelay.isClientAllowedForLan(InetAddress.getByName("127.0.0.1")))
        assertFalse(FixedPortSocksRelay.isClientAllowedForLan(InetAddress.getByName("1.1.1.1")))

        assertTrue(LanShareHelper.isHotspotOrWifi("wlan1"))
        assertTrue(LanShareHelper.isHotspotOrWifi("ap0"))
        assertTrue(LanShareHelper.isHotspotOrWifi("swlan0"))
    }
}
