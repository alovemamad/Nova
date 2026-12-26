package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.net.NetworkProfile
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
        timestampMs: Long = System.currentTimeMillis(),
        networkProfile: NetworkProfile? = null,
        dotUnstable: Boolean = false,
        bestDnsRemedy: String? = null,
        momentaryThrottle: Boolean = false,
        summaryLinesFa: List<String> = emptyList(),
        isH3Route: Boolean = false,
        includeReachabilitySection: Boolean = true,
        includeScanSection: Boolean = true,
        appliedActionsLines: List<String> = emptyList(),
        h3DataplaneLabel: String? = null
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

            if (includeScanSection && (scanResult != null || networkProfile != null)) {
                val resolvedQuic = scanResult?.quicReachable ?: networkProfile?.quicReachable
                val rawMtu = scanResult?.probedMtu ?: networkProfile?.probedMtu ?: 1420
                val resolvedMtu = if (isH3Route) {
                    minOf(rawMtu, app.novavpn.core.net.MtuOverhead.QUIC_H3_CAP_MTU)
                } else {
                    rawMtu
                }
                val resolvedPoisoned = scanResult?.dns?.poisoned ?: networkProfile?.dnsPoisoned ?: false
                val resolvedDoh = scanResult?.dns?.dohReachable ?: networkProfile?.dohReachable ?: false
                val resolvedDot = scanResult?.dns?.dotReachable ?: networkProfile?.dotReachable ?: false
                val resolvedTcp443Blocked = scanResult?.tcp443CfBlocked
                    ?: (networkProfile?.let { !it.tcp443 } ?: false)
                val rttMedian = networkProfile?.rttMedianMs
                val slowNet = DiagnosticsPlaybook.isVerySlowNetwork(networkProfile)
                val bestGwFiltered = scanResult?.gateways
                    ?.firstOrNull { !it.isIpv6 || networkProfile?.h2V6Reachable == true }
                    ?.endpoint ?: "none"

                add("")
                add("[x1_antifilter_scan]")
                add("scope=${scanResult?.scope?.storageKey() ?: networkProfile?.operatorKey ?: "unknown"}")
                add("via=${if (scanResult?.viaTunnel == true) "tunnel" else "direct"}")
                add("duration_ms=${scanResult?.durationMs ?: 0L}")
                add("best_gw=$bestGwFiltered")
                add("best_sni=${scanResult?.bestSni?.let { "${it.sni}@${it.uploadKbps.toInt()}kbps" } ?: "none"}")
                add("quic=${resolvedQuic ?: false}")
                if (h3DataplaneLabel != null) {
                    add("h3_dataplane=$h3DataplaneLabel")
                }
                if (rttMedian != null) {
                    add("rtt_median_ms=$rttMedian")
                }
                if (slowNet) {
                    add("slow_network=true")
                }
                add("dns_poisoned=$resolvedPoisoned")
                add("doh=$resolvedDoh")
                add("dot=${if (dotUnstable) "ناپایدار" else resolvedDot.toString()}")
                add("dns=${if (resolvedPoisoned) "poisoned" else if (resolvedDoh) "doh_ok" else if (resolvedDot && !dotUnstable) "dot_ok" else if (networkProfile?.udpScore ?: 0 >= 1) "udp_ok" else "restricted"}")
                add("mtu=$resolvedMtu${if (isH3Route) " (H3 cap=1280)" else ""}")
                add("tcp443_cf_blocked=$resolvedTcp443Blocked")
                if (momentaryThrottle) {
                    add("throttle_hint=احتمال throttle لحظه‌ای")
                }
                if (!bestDnsRemedy.isNullOrBlank()) {
                    add("dns_remedy_candidate=$bestDnsRemedy")
                }
            }

            if (includeReachabilitySection && scanResult != null) {
                val reachLines = ServiceReachabilityReport.formatCompactLines(scanResult)
                if (reachLines.isNotEmpty()) {
                    add("")
                    addAll(reachLines)
                }
            }

            if (appliedActionsLines.isNotEmpty()) {
                add("")
                add("[applied_actions]")
                addAll(appliedActionsLines)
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

            if (summaryLinesFa.isNotEmpty()) {
                add("")
                add("[summary_fa]")
                addAll(summaryLinesFa)
            }
        }
        return lines.joinToString("\n")
    }
}
