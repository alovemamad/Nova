package app.novavpn.core.net

import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckRow
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticReport
import app.novavpn.domain.model.SpeedTestResult
import app.novavpn.core.SessionProxyAuth
import kotlinx.coroutines.CancellationException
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
    fun `traffic check retries blocked endpoint then accepts expected response from alternate tunnel target`() = runBlocking {
        val auth = SessionProxyAuth("user", "pass")
        val attempts = mutableListOf<TunnelTrafficEndpoint>()
        val result = DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = 32123,
            auth = auth,
            route = "AETHER",
            languageCode = "en",
            // C4: AETHER/MASQUE defaults to parallelFirstSuccess=true; test sequential retry order explicitly.
            parallelFirstSuccess = false,
            endpointProber = TunnelTrafficEndpointProber { port, passedAuth, endpoint, timeoutMs ->
                assertEquals(32123, port)
                assertEquals(auth, passedAuth)
                assertEquals(6_000L, timeoutMs)
                attempts += endpoint
                if (endpoint.expectedStatusCode == 204) {
                    Result.failure(java.net.SocketTimeoutException("blocked"))
                } else {
                    Result.success(TunnelTrafficProbeResponse(statusCode = 200, latencyMs = 37))
                }
            }
        )

        assertTrue(result.isSuccess)
        assertEquals(37, result.getOrThrow())
        assertEquals(listOf(204, 204, 200), attempts.map { it.expectedStatusCode })
        assertTrue(attempts.last().useCloudflareIp)
        assertEquals("cloudflare.com", attempts.last().hostHeader)
    }

    @Test
    fun `traffic check fails only after both targets exhaust their bounded retries`() = runBlocking {
        val attempts = mutableListOf<TunnelTrafficEndpoint>()
        val result = DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = 32123,
            auth = null,
            route = "SMART_AUTO",
            languageCode = "fa",
            parallelFirstSuccess = false,
            endpointProber = TunnelTrafficEndpointProber { _, _, endpoint, _ ->
                attempts += endpoint
                Result.failure(java.net.SocketTimeoutException("timeout"))
            }
        )

        assertTrue(result.isFailure)
        assertEquals(4, attempts.size)
        assertTrue(result.exceptionOrNull()?.message?.contains("مهلت") == true)
    }

    @Test
    fun `traffic check parallel mode returns first success and cancels slower sibling`() = runBlocking {
        val attemptedCodes = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val gstaticStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val neverCompletes = kotlinx.coroutines.CompletableDeferred<Unit>()
        val siblingCancelled = java.util.concurrent.atomic.AtomicBoolean(false)

        val result = DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = 32123,
            auth = null,
            route = "AETHER",
            languageCode = "en",
            endpointProber = TunnelTrafficEndpointProber { _, _, endpoint, _ ->
                attemptedCodes += endpoint.expectedStatusCode
                if (endpoint.expectedStatusCode == 204) {
                    gstaticStarted.complete(Unit)
                    try {
                        neverCompletes.await()
                        Result.failure(java.net.SocketTimeoutException("timeout"))
                    } catch (ce: CancellationException) {
                        siblingCancelled.set(true)
                        throw ce
                    }
                } else {
                    gstaticStarted.await()
                    Result.success(TunnelTrafficProbeResponse(statusCode = 200, latencyMs = 42))
                }
            }
        )

        assertTrue(result.isSuccess)
        assertEquals(42, result.getOrThrow())
        assertEquals(setOf(204, 200), attemptedCodes.toSet())
        assertTrue("Slower sibling probe must be cancelled after first success", siblingCancelled.get())
    }

    @Test
    fun `traffic check parallel mode returns failure when both endpoints fail`() = runBlocking {
        val attemptedCodes = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        val result = DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = 32123,
            auth = null,
            route = "AETHER",
            languageCode = "en",
            fastFailOnFirstTimeout = true,
            endpointProber = TunnelTrafficEndpointProber { _, _, endpoint, _ ->
                attemptedCodes += endpoint.expectedStatusCode
                Result.failure(java.net.SocketTimeoutException("timeout"))
            }
        )

        assertTrue(result.isFailure)
        assertEquals(setOf(204, 200), attemptedCodes.toSet())
    }

    @Test
    fun `traffic check never probes directly when final tunnel port is missing`() = runBlocking {
        var probeCalled = false
        val result = DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = null,
            auth = null,
            route = "AETHER",
            languageCode = "fa",
            endpointProber = TunnelTrafficEndpointProber { _, _, _, _ ->
                probeCalled = true
                Result.success(TunnelTrafficProbeResponse(204, 1))
            }
        )

        assertTrue(result.isFailure)
        assertFalse(probeCalled)
        assertTrue(result.exceptionOrNull()?.message?.contains("پورت") == true)
    }

    @Test(expected = CancellationException::class)
    fun `traffic check does not convert user cancellation into a failed probe`(): Unit = runBlocking {
        DiagnosticsEngine().verifyTunnelTraffic(
            socksPort = 32123,
            auth = null,
            route = "AETHER",
            endpointProber = TunnelTrafficEndpointProber { _, _, _, _ ->
                throw CancellationException("user stopped")
            }
        )
    }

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
    fun `Cloudflare trace domain resolves to pinned IP`() {
        val resolved = Socks5CloudflareIpDns.lookup("cloudflare.com")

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

    @Test
    fun `maskSensitiveReportText preserves timestamps and colons in identifiers while masking IPv6`() {
        val sample = """
            Generated: 2026-11-29 18:13:45
            18:12:45.583 I/SmartAuto: carrier aether::exitloc ready
            Peer v6=2001:0db8:85a3:0000:0000:8a2e:0370:7334 and [2606:4700::1111]
        """.trimIndent()

        val masked = DiagnosticsEngine.maskSensitiveReportText(sample)
        assertTrue("Timestamp date/time mangled: $masked", masked.contains("2026-11-29 18:13:45"))
        assertTrue("Log timestamp HH:MM:SS.mmm mangled: $masked", masked.contains("18:12:45.583"))
        assertTrue("Double-colon identifier mangled: $masked", masked.contains("aether::exitloc"))
        assertFalse("Full IPv6 leaked: $masked", masked.contains("0370:7334"))
        assertFalse("Compressed IPv6 leaked: $masked", masked.contains("1111"))
    }

    @Test
    fun `median p90 clamped delta and bufferbloat grade calculations are exact`() {
        assertEquals(45, DiagnosticsEngine.medianInt(listOf(100, 30, 40, 50)))
        assertEquals(45, DiagnosticsEngine.medianInt(listOf(10, 45, 90)))
        assertEquals(90, DiagnosticsEngine.percentile90Int(listOf(10, 20, 30, 40, 50, 60, 70, 80, 90, 100)))
        assertEquals(0, DiagnosticsEngine.computeBufferbloatDeltaMs(50, 35))
        assertEquals(app.novavpn.domain.model.BufferbloatGrade.GOOD, DiagnosticsEngine.classifyBufferbloatGrade(25))
        assertEquals(app.novavpn.domain.model.BufferbloatGrade.MODERATE, DiagnosticsEngine.classifyBufferbloatGrade(30))
        assertEquals(app.novavpn.domain.model.BufferbloatGrade.BAD, DiagnosticsEngine.classifyBufferbloatGrade(120))
    }

    @Test
    fun `evaluateIpv6LeakResult returns WARNING when app is self-excluded and FAIL on real leak`() {
        val excluded = DiagnosticsEngine.evaluateIpv6LeakResult(
            vpnConnected = true,
            ipv6Enabled = false,
            selfExcludedFromVpn = true,
            directIpv6Reachable = true,
            directIpv6Ip = "2001:db8::1",
            tunnelExitIp = "203.0.113.5",
            isFa = false
        )
        assertEquals(DiagnosticCheckStatus.WARNING, excluded.status)
        assertNull(excluded.safe)
        assertTrue(excluded.summary.contains("Not testable", ignoreCase = true))

        val leaked = DiagnosticsEngine.evaluateIpv6LeakResult(
            vpnConnected = true,
            ipv6Enabled = false,
            selfExcludedFromVpn = false,
            directIpv6Reachable = true,
            directIpv6Ip = "2001:db8::1",
            tunnelExitIp = "203.0.113.5",
            isFa = false
        )
        assertEquals(DiagnosticCheckStatus.FAIL, leaked.status)
        assertEquals(false, leaked.safe)
        assertEquals(app.novavpn.domain.model.DiagnosticFixAction.ENFORCE_IPV6_DROP, leaked.fixAction)

        val protectedRow = DiagnosticsEngine.evaluateIpv6LeakResult(
            vpnConnected = true,
            ipv6Enabled = false,
            selfExcludedFromVpn = false,
            directIpv6Reachable = false,
            directIpv6Ip = null,
            tunnelExitIp = "203.0.113.5",
            isFa = false
        )
        assertEquals(DiagnosticCheckStatus.OK, protectedRow.status)
        assertEquals(true, protectedRow.safe)
    }

    @Test
    fun `5-group mapping auto-expand helper and plain-text Info omission work as expected`() {
        assertEquals(app.novavpn.domain.model.DiagnosticGroup.CONNECTION, DiagnosticsEngine.groupForCheck(DiagnosticCheckId.CORE_HEALTH))
        assertEquals(app.novavpn.domain.model.DiagnosticGroup.ROUTING_GEO, DiagnosticsEngine.groupForCheck(DiagnosticCheckId.ROUTING_GEO))
        assertEquals(app.novavpn.domain.model.DiagnosticGroup.LEAKS_DNS, DiagnosticsEngine.groupForCheck(DiagnosticCheckId.IPV6_LEAK))
        assertEquals(app.novavpn.domain.model.DiagnosticGroup.DEVICE, DiagnosticsEngine.groupForCheck(DiagnosticCheckId.DEVICE_BATTERY))
        assertEquals(app.novavpn.domain.model.DiagnosticGroup.SPEED, DiagnosticsEngine.groupForCheck(DiagnosticCheckId.SPEED_TEST))

        val okRow = DiagnosticCheckRow(
            id = DiagnosticCheckId.DNS_LEAK,
            title = "DNS Leak",
            status = DiagnosticCheckStatus.OK,
            summary = "DoH active",
            explanation = "Redundant explanation on OK check",
            group = app.novavpn.domain.model.DiagnosticGroup.LEAKS_DNS
        )
        val warnRow = DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_BATTERY,
            title = "Battery",
            status = DiagnosticCheckStatus.WARNING,
            summary = "Optimization active",
            explanation = "Doze may pause sockets",
            group = app.novavpn.domain.model.DiagnosticGroup.DEVICE
        )
        assertFalse(DiagnosticsEngine.shouldExpandDiagnosticGroup(listOf(okRow)))
        assertTrue(DiagnosticsEngine.shouldExpandDiagnosticGroup(listOf(okRow, warnRow)))
        assertTrue(DiagnosticsEngine.shouldExpandDiagnosticGroup(emptyList(), speedTestError = "timeout"))

        val formatted = DiagnosticsEngine.formatPlainTextReport(
            DiagnosticReport(checks = listOf(okRow, warnRow), timestampMs = 1_750_000_000_000L),
            logLines = emptyList(),
            languageCode = "en"
        )
        assertFalse("OK row should omit Info line", formatted.contains("Redundant explanation on OK check"))
        assertTrue("Warning row should preserve Info line", formatted.contains("Info: Doze may pause sockets"))
    }

    @Test
    fun `runSpeedAndBufferbloatTest measures download and upload throughput and reports unreachable errors`() = runBlocking {
        val server = ServerSocket(0)
        val serverThread = thread(isDaemon = true) {
            runCatching {
                while (!server.isClosed) {
                    val sock = server.accept()
                    thread(isDaemon = true) {
                        sock.use { s ->
                            val input = s.getInputStream()
                            val headerBuf = StringBuilder()
                            var prev = -1
                            var matched = 0
                            while (true) {
                                val b = input.read()
                                if (b == -1) break
                                headerBuf.append(b.toChar())
                                if ((matched == 0 && b == '\r'.code) ||
                                    (matched == 1 && prev == '\r'.code && b == '\n'.code) ||
                                    (matched == 2 && prev == '\n'.code && b == '\r'.code) ||
                                    (matched == 3 && prev == '\r'.code && b == '\n'.code)
                                ) {
                                    matched++
                                    if (matched == 4) break
                                } else {
                                    matched = if (b == '\r'.code) 1 else 0
                                }
                                prev = b
                            }
                            val reqHeader = headerBuf.toString()
                            val contentLength = Regex("""(?im)^Content-Length:\s*(\d+)""")
                                .find(reqHeader)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            if (contentLength > 0) {
                                val drain = ByteArray(8192)
                                var left = contentLength
                                while (left > 0) {
                                    val r = input.read(drain, 0, minOf(drain.size, left))
                                    if (r <= 0) break
                                    left -= r
                                }
                            }
                            val out = s.getOutputStream()
                            when {
                                reqHeader.startsWith("GET /__down") -> {
                                    val payload = ByteArray(128 * 1024) { 0x41 }
                                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n".toByteArray())
                                    out.write(payload)
                                }
                                reqHeader.startsWith("POST /__up") -> {
                                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
                                }
                                else -> {
                                    out.write("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                }
                            }
                            out.flush()
                        }
                    }
                }
            }
        }

        try {
            val engine = DiagnosticsEngine()
            val port = server.localPort
            val res = engine.runSpeedAndBufferbloatTest(
                socksPort = null,
                auth = null,
                vpnConnected = false,
                probeUrl = "http://127.0.0.1:$port/generate_204",
                downloadUrl = "http://127.0.0.1:$port/__down",
                uploadUrl = "http://127.0.0.1:$port/__up",
                downloadTargetBytes = 128L * 1024L,
                uploadTargetBytes = 64L * 1024L,
                onProgress = {}
            )
            assertTrue("Expected success, got $res", res.isSuccess)
            val speed = res.getOrThrow()
            assertEquals(128L * 1024L, speed.bytesDownloaded)
            assertEquals(64L * 1024L, speed.bytesUploaded)
            assertTrue(speed.downloadMbps > 0.0)
            assertTrue(speed.uploadMbps > 0.0)
            assertFalse(speed.viaTunnel)
            assertNull(speed.errorMessage)
        } finally {
            runCatching { server.close() }
            serverThread.interrupt()
        }

        // Unreachable endpoint surfaces explicit failure (no stale baseline)
        val deadServer = ServerSocket(0)
        val deadPort = deadServer.localPort
        deadServer.close()
        val failRes = DiagnosticsEngine().runSpeedAndBufferbloatTest(
            socksPort = null,
            auth = null,
            vpnConnected = false,
            probeUrl = "http://127.0.0.1:$deadPort/generate_204",
            downloadUrl = "http://127.0.0.1:$deadPort/__down",
            uploadUrl = "http://127.0.0.1:$deadPort/__up",
            probeUrls = listOf("http://127.0.0.1:$deadPort/generate_204"),
            downloadUrls = listOf("http://127.0.0.1:$deadPort/__down"),
            uploadUrls = listOf("http://127.0.0.1:$deadPort/__up"),
            onProgress = {}
        )
        assertTrue(failRes.isFailure)
    }

    @Test
    fun `safe diagnostic fix helpers modify profile deterministically and format summary`() {
        val prof = app.novavpn.domain.model.VpnProfile(
            id = "fix1",
            name = "FixTest",
            mtu = 1400,
            ipv6Enabled = true,
            dnsMode = app.novavpn.domain.model.DnsMode.PLAIN
        )
        val (noV6, _) = app.novavpn.ui.NovaVpnViewModel.applyProfileFixForFinding(
            prof,
            app.novavpn.domain.model.DiagnosticFixAction.ENFORCE_IPV6_DROP,
            null
        )!!
        assertFalse(noV6.ipv6Enabled)

        val (dohProf, _) = app.novavpn.ui.NovaVpnViewModel.applyProfileFixForFinding(
            prof,
            app.novavpn.domain.model.DiagnosticFixAction.SWITCH_DNS_DOH,
            null
        )!!
        assertEquals(app.novavpn.domain.model.DnsMode.DOH, dohProf.dnsMode)

        val (mtuProf, _) = app.novavpn.ui.NovaVpnViewModel.applyProfileFixForFinding(
            prof,
            app.novavpn.domain.model.DiagnosticFixAction.APPLY_PROBED_MTU,
            "1280"
        )!!
        assertEquals(1280, mtuProf.mtu)

        assertTrue(app.novavpn.ui.NovaVpnViewModel.isSafeAutomaticDiagnosticFix(app.novavpn.domain.model.DiagnosticFixAction.ENFORCE_IPV6_DROP))
        assertFalse(app.novavpn.ui.NovaVpnViewModel.isSafeAutomaticDiagnosticFix(app.novavpn.domain.model.DiagnosticFixAction.REQUEST_BATTERY_EXEMPT))
        assertEquals("2 fixed, 1 need manual action", app.novavpn.ui.NovaVpnViewModel.formatFixAllSummary(2, 1, isFa = false))
    }

    @Test
    fun `evaluateDisconnectedDnsBlockPage detects Iran ISP 10_10_34_x block-page IPs`() {
        val enRes = DiagnosticsEngine.evaluateDisconnectedDnsBlockPage(listOf("10.10.34.35"), isFa = false)
        assertTrue(enRes != null && enRes.first == "DNS is filtered by your ISP (expected in Iran)")

        val faRes = DiagnosticsEngine.evaluateDisconnectedDnsBlockPage(listOf("10.10.34.34"), isFa = true)
        assertTrue(faRes != null && faRes.first.contains("فیلتر"))

        assertNull(DiagnosticsEngine.evaluateDisconnectedDnsBlockPage(listOf("104.16.248.249"), isFa = false))
    }

    @Test
    fun `evaluateDomainTestResult warns and allows exclude when DIRECT connection is reset or ISP-blocked`() {
        val res = DiagnosticsEngine.evaluateDomainTestResult(
            queryDomain = "example.org",
            ruleMatch = app.novavpn.domain.model.DomainRuleMatch(
                action = app.novavpn.domain.model.DomainRuleAction.DIRECT,
                matchedRule = "*.example.org",
                sourceLabel = "geosite:other"
            ),
            systemIps = listOf("10.10.34.36"),
            tunnelIps = listOf("93.184.216.34"),
            tunnelFetch = null,
            directFetch = app.novavpn.domain.model.DomainFetchOutcome(
                reachable = false,
                errorType = app.novavpn.domain.model.DomainFetchErrorType.RESET,
                errorDetail = "Connection reset"
            ),
            vpnConnected = true,
            isFa = false
        )
        assertTrue(res.systemDnsIspBlocked)
        assertFalse(res.tunnelDnsIspBlocked)
        assertTrue(res.verdictWarning)
        assertTrue(res.canExcludeFromDirect)
        assertTrue(res.verdictMessage.contains("reset", ignoreCase = true))
    }

    @Test
    fun `formatTunErrorSummaryLine surfaces missing sing-box build tag clearly in EN and FA`() {
        val rawErr = "libbox failed to start: create service: create clash-server: clash api is not included in this build, rebuild with -tags with_clash_api"
        val enSummary = DiagnosticsEngine.formatTunErrorSummaryLine(rawErr, isFa = false)
        assertTrue(enSummary.contains("sing-box library built without feature with_clash_api"))
        assertTrue(enSummary.contains(rawErr))

        val faSummary = DiagnosticsEngine.formatTunErrorSummaryLine(rawErr, isFa = true)
        assertTrue(faSummary.contains("with_clash_api"))
        assertTrue(faSummary.contains("sing-box"))
    }

    @Test
    fun `diagnostic report prints before after evidence and error and never marks unverified warning as fixed`() = runBlocking {
        val rowBefore = DiagnosticCheckRow(
            id = DiagnosticCheckId.DEVICE_BATTERY,
            title = "Battery Optimization",
            status = DiagnosticCheckStatus.WARNING,
            summary = "Restricted by OEM battery saver"
        )
        val initialReport = DiagnosticReport(checks = listOf(rowBefore))
        val updatedReport = DiagnosticsEngine().runSingleDiagnosticCheck(
            checkId = DiagnosticCheckId.DEVICE_BATTERY,
            context = null,
            profile = app.novavpn.domain.model.VpnProfile(id = "p1", name = "Test"),
            appSettings = app.novavpn.domain.model.AppSettings(),
            runtimeStatus = app.novavpn.domain.model.VpnRuntimeStatus(),
            geoRepo = null,
            socksPort = null,
            auth = null,
            vpnConnected = false,
            languageCode = "en",
            currentReport = initialReport,
            markFixedIfOk = true,
            beforeSummary = rowBefore.summary,
            fixEvidence = "User opened settings"
        )
        // With null context runBatteryOptimizationCheck returns OK ("Battery optimization is disabled" or similar)
        val refreshed = updatedReport.checks.single()
        assertEquals("Restricted by OEM battery saver", refreshed.beforeSummary)
        assertEquals("User opened settings", refreshed.fixEvidence)
        assertTrue(refreshed.fixApplied)

        val unfixedWithErr = DiagnosticCheckRow(
            id = DiagnosticCheckId.DNS_LEAK,
            title = "DNS Leak",
            status = DiagnosticCheckStatus.FAIL,
            summary = "DNS timeout after DoH switch",
            fixApplied = false,
            beforeSummary = "Plain UDP blocked",
            afterSummary = "DoH timed out",
            fixEvidence = "Switched to Cloudflare DoH",
            fixError = "Post-fix probe failed: timeout"
        )
        val plain = DiagnosticsEngine.formatPlainTextReport(
            DiagnosticReport(checks = listOf(unfixedWithErr), timestampMs = 1_750_000_000_000L),
            logLines = emptyList(),
            languageCode = "en"
        )
        assertTrue(plain.contains("Before: Plain UDP blocked"))
        assertTrue(plain.contains("After: DoH timed out"))
        assertTrue(plain.contains("Evidence: Switched to Cloudflare DoH"))
        assertTrue(plain.contains("FixError: Post-fix probe failed: timeout"))
    }
}
