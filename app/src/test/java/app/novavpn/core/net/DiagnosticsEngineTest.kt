package app.novavpn.core.net

import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.domain.model.SpeedTestResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis

class DiagnosticsEngineTest {

    @Test
    fun `Socks5RemoteDns preserves domain hostname for SOCKS5 ATYP 0x03 without local DNS`() {
        val resolved = Socks5RemoteDns.lookup("cloudflare-dns.com")
        assertEquals(1, resolved.size)
        val socketAddr = InetSocketAddress(resolved.first(), 443)
        assertEquals("cloudflare-dns.com", socketAddr.hostString)
        assertEquals(443, socketAddr.port)
    }

    @Test
    fun `Socks5RemoteDns passes IP literals through cleanly`() {
        val resolved = Socks5RemoteDns.lookup("1.1.1.1")
        assertEquals(1, resolved.size)
        assertEquals("1.1.1.1", resolved.first().hostAddress)
    }

    @Test
    fun `verifyRealHttpsConnectivity races probe URLs concurrently without waiting on slow sockets`() = runBlocking {
        val slowServer = ServerSocket(0)
        val fastServer = ServerSocket(0)
        val slowThread = thread(isDaemon = true) {
            runCatching {
                slowServer.accept().use {
                    Thread.sleep(6_000L)
                }
            }
        }
        val fastThread = thread(isDaemon = true) {
            runCatching {
                fastServer.accept().use { s ->
                    val reader = s.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    s.getOutputStream().write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    s.getOutputStream().flush()
                }
            }
        }

        try {
            val engine = DiagnosticsEngine()
            var res: Result<Int>? = null
            val elapsedMs = measureTimeMillis {
                res = engine.verifyRealHttpsConnectivity(
                    socksPort = null,
                    auth = null,
                    timeoutMs = 5_000L,
                    probeUrls = listOf(
                        "http://127.0.0.1:${slowServer.localPort}/slow",
                        "http://127.0.0.1:${fastServer.localPort}/fast"
                    )
                )
            }
            assertTrue("Expected fast probe to succeed, got $res", res?.isSuccess == true)
            assertTrue("Expected concurrent race to finish < 1500ms, took ${elapsedMs}ms", elapsedMs < 1_500L)
        } finally {
            runCatching { slowServer.close() }
            runCatching { fastServer.close() }
            slowThread.interrupt()
            fastThread.interrupt()
        }
    }

    @Test
    fun `parseClockSkewMs computes skew accurately and handles invalid headers`() {
        val nowMs = 1_750_000_000_000L
        val serverPlus180s = DateTimeFormatter.RFC_1123_DATE_TIME
            .withZone(ZoneOffset.UTC)
            .format(Instant.ofEpochMilli(nowMs + 180_000L))
        assertEquals(180_000L, DiagnosticsEngine.parseClockSkewMs(serverPlus180s, nowMs))
        assertNull(DiagnosticsEngine.parseClockSkewMs(null, nowMs))
        assertNull(DiagnosticsEngine.parseClockSkewMs("not-a-date", nowMs))
    }

    @Test
    fun `classifyCaptivePortalHttpCode distinguishes 204 redirects and failures`() {
        assertEquals(DiagnosticCheckStatus.OK, DiagnosticsEngine.classifyCaptivePortalHttpCode(204))
        assertEquals(DiagnosticCheckStatus.WARNING, DiagnosticsEngine.classifyCaptivePortalHttpCode(302))
        assertEquals(DiagnosticCheckStatus.WARNING, DiagnosticsEngine.classifyCaptivePortalHttpCode(200))
        assertEquals(DiagnosticCheckStatus.WARNING, DiagnosticsEngine.classifyCaptivePortalHttpCode(511))
        assertEquals(DiagnosticCheckStatus.FAIL, DiagnosticsEngine.classifyCaptivePortalHttpCode(null))
        assertEquals(DiagnosticCheckStatus.FAIL, DiagnosticsEngine.classifyCaptivePortalHttpCode(500))
    }

    @Test
    fun `calculateMbps and computeBufferbloatDeltaMs compute expected values`() {
        // 4,000,000 bytes in 1000 ms = 32.0 Mbps
        assertEquals(32.0, DiagnosticsEngine.calculateMbps(4_000_000L, 1_000L), 0.001)
        assertEquals(0.0, DiagnosticsEngine.calculateMbps(0L, 1_000L), 0.001)
        assertEquals(145, DiagnosticsEngine.computeBufferbloatDeltaMs(45, 190))
        assertNull(DiagnosticsEngine.computeBufferbloatDeltaMs(null, 190))
    }

    @Test
    fun `formatPlainTextReport masks private keys credentials public IPv4 and IPv6 addresses`() {
        val sampleReport = DiagnosticReport(
            running = false,
            exitIp = "203.0.113.42",
            exitCountry = "NL",
            exitCity = "Amsterdam",
            recommendedMtu = 1280,
            timestampMs = 1_750_000_000_000L,
            checks = listOf(
                DiagnosticCheckRow(
                    id = DiagnosticCheckId.EXIT_IP,
                    title = "Exit IP",
                    status = DiagnosticCheckStatus.OK,
                    summary = "203.0.113.42 · v6=2001:0db8:85a3:0000:0000:8a2e:0370:7334",
                    explanation = "Exit check",
                    durationMs = 82L
                )
            ),
            speedTestResult = SpeedTestResult(
                downloadMbps = 25.5,
                bytesDownloaded = 4_000_000L,
                durationMs = 1254L,
                baselineLatencyMs = 40,
                loadedLatencyMs = 95,
                bufferbloatDeltaMs = 55
            )
        )
        val secretLogs = listOf(
            "Connected to 198.51.100.77 with PrivateKey=superSecretKey123456==",
            "Proxy socks5://user123:passSecret99@192.0.2.55:1080",
            "-----BEGIN EC PRIVATE KEY-----\nMIIEpAIBAAKCAQEAsecret\n-----END EC PRIVATE KEY-----",
            "Local loopback 127.0.0.1 OK"
        )

        val formatted = DiagnosticsEngine.formatPlainTextReport(sampleReport, secretLogs, "en")

        assertFalse("Public IPv4 203.0.113.42 leaked", formatted.contains("203.0.113.42"))
        assertFalse("Public IPv4 198.51.100.77 leaked", formatted.contains("198.51.100.77"))
        assertFalse("Public IPv4 192.0.2.55 leaked", formatted.contains("192.0.2.55"))
        assertFalse("Full IPv6 leaked", formatted.contains("0370:7334"))
        assertFalse("Private key value leaked", formatted.contains("superSecretKey123456=="))
        assertFalse("PEM private key leaked", formatted.contains("MIIEpAIBAAKCAQEAsecret"))
        assertFalse("Password leaked", formatted.contains("passSecret99"))
        assertTrue("Loopback IPv4 should remain readable", formatted.contains("127.0.0.1"))
        assertTrue("Report should preserve Speed result", formatted.contains("25.50 Mbps"))
    }
}
