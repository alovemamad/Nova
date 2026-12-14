package app.novavpn.core.tun

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class TunnelHealthSamplerTest {

    @Test
    fun `sample computes true delta bytes per second from Clash connections and ignores direct traffic`() {
        var now = 10_000L
        val responseQueue = ArrayDeque<String>(
            listOf(
                """{"downloadTotal":1000,"connections":[{"id":"c1","outbound":"proxy","chains":["socks-out"],"download":1000},{"id":"d1","outbound":"direct","chains":["direct"],"download":5000}]}""",
                """{"downloadTotal":6000,"connections":[{"id":"c1","outbound":"proxy","chains":["socks-out"],"download":3000},{"id":"d1","outbound":"direct","chains":["direct"],"download":99000}]}"""
            )
        )
        val server = ServerSocket(0)
        val thread = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    val sock = server.accept()
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = synchronized(responseQueue) {
                            if (responseQueue.isNotEmpty()) responseQueue.removeFirst() else "{}"
                        }
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val out = s.getOutputStream()
                        out.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray()
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }

        try {
            val sampler = TunnelHealthSampler(baseClient = OkHttpClient(), nowMs = { now })
            val first = sampler.sample(clashPort = server.localPort, clashSecret = "sec")
            assertEquals("clash_connections", first.source)
            assertTrue(first.isCoreProxyRx)
            assertEquals(0L, first.coreRxBytesPerSec)

            // 2000ms later, proxy conn c1 increased by 2000 bytes (1000 -> 3000); direct conn d1 ignored
            now += 2_000L
            val second = sampler.sample(clashPort = server.localPort, clashSecret = "sec")
            assertEquals("clash_connections", second.source)
            assertTrue(second.isCoreProxyRx)
            assertEquals(1_000L, second.coreRxBytesPerSec)
        } finally {
            runCatching { server.close() }
            thread.interrupt()
        }
    }

    @Test
    fun `sample trips circuit breaker immediately on permanent 4xx and avoids useless polling`() {
        val requestCount = AtomicInteger(0)
        val server = ServerSocket(0)
        val thread = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    val sock = server.accept()
                    sock.use { s ->
                        requestCount.incrementAndGet()
                        val reader = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = s.getOutputStream()
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                }
            }
        }

        try {
            val sampler = TunnelHealthSampler(baseClient = OkHttpClient())
            val s1 = sampler.sample(clashPort = server.localPort, clashSecret = "sec")
            assertEquals("unavailable", s1.source)
            assertFalse(s1.isCoreProxyRx)
            assertEquals(0L, s1.coreRxBytesPerSec)

            val s2 = sampler.sample(clashPort = server.localPort, clashSecret = "sec")
            assertEquals("unavailable", s2.source)
            assertEquals(1, requestCount.get())
        } finally {
            runCatching { server.close() }
            thread.interrupt()
        }
    }

    @Test
    fun `sample prefers singbox_traffic when direct stats are available`() {
        val sampler = TunnelHealthSampler(baseClient = OkHttpClient())
        val sample = sampler.sample(
            clashPort = null,
            clashSecret = null,
            preferredDownBps = 45_678L,
            preferDirectStatsAvailable = true
        )
        assertEquals("singbox_traffic", sample.source)
        assertTrue(sample.isCoreProxyRx)
        assertEquals(45_678L, sample.coreRxBytesPerSec)
    }
}
