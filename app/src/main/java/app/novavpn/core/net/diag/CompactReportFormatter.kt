package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.domain.model.SpeedTestResult
import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * X2.5 Compact, AI-friendly report formatter emitting `section` + `key=value` lines
 * including last session route/carrier/speed `via=tunnel|direct`/timestamp and X1 scan data.
 */
object CompactReportFormatter {

    fun formatAppendix(
        lastSessionRoute: String,
        lastSessionCarrier: String,
        speed: SpeedTestResult?,
        scanResult: AntiFilterScanResult?,
        packetLoss: PacketLossSummary? = null,
        dnsAnalysis: DnsAnalysisReport? = null,
        cfTrace: CloudflareTraceHealth? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val isoTime = runCatching {
            DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(timestampMs))
        }.getOrElse { timestampMs.toString() }

        val lines = buildList {
            add("[last_session]")
            add("ts=$isoTime")
            add("route=$lastSessionRoute")
            add("carrier=$lastSessionCarrier")
            if (speed != null) {
                val via = if (speed.viaTunnel) "tunnel" else "direct"
                add("speed_via=$via")
                add("dl_mbps=${"%.2f".format(speed.downloadMbps)}")
                add("ul_mbps=${"%.2f".format(speed.uploadMbps)}")
                add("ping_ms=${speed.baselineLatencyMs ?: -1}")
            }

            if (scanResult != null) {
                add("")
                add("[x1_antifilter_scan]")
                add("scope=${scanResult.scope.storageKey()}")
                add("via=${if (scanResult.viaTunnel) "tunnel" else "direct"}")
                add("duration_ms=${scanResult.durationMs}")
                add("best_gw=${scanResult.bestGateway?.endpoint ?: "none"}")
                add("best_sni=${scanResult.bestSni?.let { "${it.sni}@${it.uploadKbps.toInt()}kbps" } ?: "none"}")
                add("quic=${scanResult.quicReachable}")
                add("dns_poisoned=${scanResult.dns.poisoned}")
                add("doh=${scanResult.dns.dohReachable}")
                add("mtu=${scanResult.probedMtu ?: "unknown"}")
                add("tcp443_cf_blocked=${scanResult.tcp443CfBlocked}")
                val reachLines = ServiceReachabilityReport.formatCompactLines(scanResult)
                if (reachLines.isNotEmpty()) {
                    add("")
                    addAll(reachLines)
                }
            }

            if (packetLoss != null) {
                add("")
                add("[packet_loss]")
                add("loss_pct=${"%.1f".format(packetLoss.overallLossPercent)}")
                add("p50_ms=${packetLoss.overallP50Ms ?: -1}")
                add("p90_ms=${packetLoss.overallP90Ms ?: -1}")
                add("jitter_ms=${packetLoss.overallJitterMs?.let { "%.1f".format(it) } ?: "na"}")
            }

            if (dnsAnalysis != null) {
                add("")
                add("[dns_providers]")
                add("system_poisoned=${dnsAnalysis.systemPoisoned}")
                add("recommended=${dnsAnalysis.recommended?.spec?.id ?: "none"}")
            }

            if (cfTrace != null) {
                add("")
                add("[cf_trace]")
                add("ok=${cfTrace.ok} colo=${cfTrace.colo ?: "-"} loc=${cfTrace.loc ?: "-"} warp=${cfTrace.warp ?: "-"}")
            }

            val fxRejected = app.novavpn.core.firefox.FxRejectedPortCounter.formatCompactLine()
            if (fxRejected != null) {
                add("")
                add("[fx_rejected_ports]")
                add(fxRejected)
            }
        }
        return lines.joinToString("\n")
    }
}
