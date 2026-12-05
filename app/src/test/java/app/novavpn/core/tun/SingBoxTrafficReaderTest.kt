package app.novavpn.core.tun

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class SingBoxTrafficReaderTest {

    @Test
    fun `parses valid clash traffic lines and rejects invalid ones`() {
        assertEquals(120L to 4096L, SingBoxTrafficReader.parseTrafficLine("""{"up":120,"down":4096}"""))
        assertEquals(0L to 25000000L, SingBoxTrafficReader.parseTrafficLine("""  {"up": 0, "down": 25000000}  """))
        assertEquals(0L to 10L, SingBoxTrafficReader.parseTrafficLine("""{"up":-5,"down":10}"""))
        assertNull(SingBoxTrafficReader.parseTrafficLine(""))
        assertNull(SingBoxTrafficReader.parseTrafficLine("not json"))
        assertNull(SingBoxTrafficReader.parseTrafficLine("""{"up":12}"""))
    }

    @Test
    fun `streams loopback traffic with bearer auth, accumulates totals, and marks unavailable after 3s`() {
        val nowMs = AtomicLong(1_000L)
        val receivedAuth = AtomicReference<String?>(null)
        val receivedPath = AtomicReference<String?>(null)
        val secondSampleSent = CountDownLatch(1)
        val closeServerLatch = CountDownLatch(1)

        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort

        val serverThread = Thread {
            server.use { srv ->
                srv.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val requestLine = reader.readLine()
                    receivedPath.set(requestLine)
                    while (true) {
                        val header = reader.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.startsWith("Authorization:", ignoreCase = true)) {
                            receivedAuth.set(header.substringAfter(":").trim())
                        }
                    }
                    val out = PrintWriter(client.getOutputStream(), true)
                    out.print("HTTP/1.1 200 OK\r\n")
                    out.print("Content-Type: application/json\r\n")
                    out.print("Connection: close\r\n\r\n")
                    out.flush()

                    out.print("{\"up\":100,\"down\":1000}\n")
                    out.flush()
                    Thread.sleep(80)
                    out.print("{\"up\":50,\"down\":2500}\n")
                    out.flush()
                    secondSampleSent.countDown()
                    closeServerLatch.await(3, TimeUnit.SECONDS)
                }
            }
        }.apply { isDaemon = true; start() }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val trafficReader = SingBoxTrafficReader(nowMs = { nowMs.get() })
        try {
            assertFalse(trafficReader.isAvailable())
            assertNull(trafficReader.snapshotIfAvailable())

            trafficReader.start(scope, port, "my_test_secret", resetTotals = true)
            assertTrue("Expected samples from local test server", secondSampleSent.await(3, TimeUnit.SECONDS))

            // Wait briefly for reader coroutine to process the 2nd line
            val deadline = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline) {
                val snap = trafficReader.snapshotIfAvailable()
                if (snap != null && snap.totalDown == 3500L) break
                Thread.sleep(20)
            }

            assertEquals("GET /traffic HTTP/1.1", receivedPath.get())
            assertEquals("Bearer my_test_secret", receivedAuth.get())
            assertTrue(trafficReader.isAvailable())
            val snap = trafficReader.snapshotIfAvailable()
            assertNotNull(snap)
            assertEquals(50L, snap!!.upBps)
            assertEquals(2500L, snap.downBps)
            assertEquals(150L, snap.totalUp)
            assertEquals(3500L, snap.totalDown)

            // Advancing clock past 3s makes reader unavailable while keeping sessionTotals
            nowMs.addAndGet(3_500L)
            assertFalse(trafficReader.isAvailable())
            assertNull(trafficReader.snapshotIfAvailable())
            assertEquals(3500L to 150L, trafficReader.sessionTotals())
            assertTrue(trafficReader.hasSamples())

            trafficReader.stop()
            closeServerLatch.countDown()
            serverThread.join(1_000)

            trafficReader.resetSession()
            assertFalse(trafficReader.hasSamples())
            assertEquals(0L to 0L, trafficReader.sessionTotals())
        } finally {
            closeServerLatch.countDown()
            trafficReader.stop()
            scope.cancel()
        }
    }
}
