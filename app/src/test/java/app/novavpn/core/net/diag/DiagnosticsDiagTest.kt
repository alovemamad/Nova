package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.AntiFilterScopeKey
import app.novavpn.core.antifilter.ReachabilityEntry
import app.novavpn.core.net.DiagnosticSeverity
import app.novavpn.core.net.Finding
import app.novavpn.domain.model.SpeedTestResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsDiagTest {

    @Test
    fun `packetLossProbe computes loss percent p50 p90 and jitter`() = runBlocking {
        val seq = ArrayDeque(listOf(10L, null, 30L, 50L))
        val target = listOf(PacketLossTarget("1.1.1.1", 443, "CF"))
        val summary = PacketLossProbe.run(
            targets = target,
            samplesPerTarget = 4,
            probe = { _, _, _ -> if (seq.isEmpty()) null else seq.removeFirst() }
        )
        val res = summary.targets.single()
        assertEquals(25.0, res.lossPercent, 0.01)
        assertEquals(30L, res.p50Ms)
        assertEquals(50L, res.p90Ms)
        assertEquals(20.0, res.jitterMs ?: 0.0, 0.01)
    }

    @Test
    fun `dnsProviderAnalyzer detects poisoned system DNS and recommends fastest clean DoH`() = runBlocking {
        val report = DnsProviderAnalyzer.analyze { spec, _, _ ->
            when (spec.id) {
                "system" -> DnsProviderProbeResult(spec, true, 12L, poisoned = DnsProviderAnalyzer.hasPoisonedAnswer(listOf("10.10.34.35")), resolvedIps = listOf("10.10.34.35"))
                "quad9_doh" -> DnsProviderProbeResult(spec, true, 65L, poisoned = false)
                "cf_1111" -> DnsProviderProbeResult(spec, true, 20L, poisoned = false)
                else -> DnsProviderProbeResult(spec, false, null)
            }
        }
        assertTrue(report.systemPoisoned)
        assertEquals("quad9_doh", report.recommended?.spec?.id)
    }

    @Test
    fun `tlsChainAnalyzer flags short chain and unexpected issuer`() {
        val clean = TlsChainAnalyzer.evaluateChain("cloudflare.com", "cloudflare.com", 3, "CN=Cloudflare TLS Issuing ECC CA 1")
        assertFalse(clean.interceptedSuspected)

        val short = TlsChainAnalyzer.evaluateChain("cloudflare.com", "cloudflare.com", 1, "CN=Cloudflare TLS Issuing ECC CA 1")
        assertTrue(short.interceptedSuspected)

        val mitm = TlsChainAnalyzer.evaluateChain("cloudflare.com", "cloudflare.com", 2, "CN=Unknown Filter Proxy CA")
        assertTrue(mitm.interceptedSuspected)
        assertEquals("unexpected_issuer", mitm.interceptReason)
    }

    @Test
    fun `serviceReachabilityReport and compactReportFormatter include X1 and via tunnel`() {
        val scan = AntiFilterScanResult(
            scope = AntiFilterScopeKey.from("irancell", 1, "cellular"),
            scannedAtMs = 1_700_000_000_000L,
            durationMs = 1_200L,
            viaTunnel = true,
            reachability = listOf(
                ReachabilityEntry("google", "www.google.com", true, true, 40L),
                ReachabilityEntry("telegram", "telegram.org", false, true, 2500L)
            )
        )
        val summary = ServiceReachabilityReport.fromScanResult(scan)
        assertNotNull(summary)
        assertEquals(1, summary!!.reachableCount)
        assertEquals(1, summary.blockedCount)

        val speed = SpeedTestResult(
            downloadMbps = 12.5,
            bytesDownloaded = 1_000_000L,
            durationMs = 1_000L,
            baselineLatencyMs = 55,
            uploadMbps = 3.2,
            viaTunnel = true
        )
        val formatted = CompactReportFormatter.formatAppendix(
            lastSessionRoute = "SMART_AUTO",
            lastSessionCarrier = "MASQUE",
            speed = speed,
            scanResult = scan,
            timestampMs = 1_700_000_000_000L
        )
        assertTrue(formatted.contains("[last_session]"))
        assertTrue(formatted.contains("speed_via=tunnel"))
        assertTrue(formatted.contains("[x1_antifilter_scan]"))
        assertTrue(formatted.contains("[reachability]"))
    }

    @Test
    fun `findingRemedyMapper enables Remedy button only for findings with X1_2 rule`() {
        val findings = listOf(
            Finding("h3_blocked", DiagnosticSeverity.WARNING, "H3", "UDP=0/4", "switch H2", null),
            Finding("recent_connect_drops", DiagnosticSeverity.INFO, "Drops", "3 fails", "info only", null)
        )
        val rows = FindingRemedyMapper.toRows(findings)
        assertTrue(rows[0].canRemedy)
        assertEquals("UDP=0/4", rows[0].measuredValue)
        assertFalse(rows[1].canRemedy)
    }
}
