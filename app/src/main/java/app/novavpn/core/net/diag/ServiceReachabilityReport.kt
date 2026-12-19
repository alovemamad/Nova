package app.novavpn.core.net.diag

import app.novavpn.core.antifilter.AntiFilterScanResult
import app.novavpn.core.antifilter.ReachabilityEntry

/**
 * X2.4 Reuses X1.1e reachability matrix directly so websites/social services are never scanned twice.
 */
object ServiceReachabilityReport {

    data class Summary(
        val viaTunnel: Boolean,
        val entries: List<ReachabilityEntry>,
        val reachableCount: Int,
        val blockedCount: Int
    )

    fun fromScanResult(scan: AntiFilterScanResult?): Summary? {
        val list = scan?.reachability ?: return null
        if (list.isEmpty()) return null
        return Summary(
            viaTunnel = scan.viaTunnel,
            entries = list,
            reachableCount = list.count { it.reachable },
            blockedCount = list.count { !it.reachable }
        )
    }

    fun formatCompactLines(scan: AntiFilterScanResult?): List<String> {
        val summary = fromScanResult(scan) ?: return emptyList()
        return buildList {
            add("[reachability]")
            add("via=${if (summary.viaTunnel) "tunnel" else "direct"}")
            add("ok=${summary.reachableCount} blocked=${summary.blockedCount}")
            summary.entries.forEach { entry ->
                val state = if (entry.reachable) "OK" else "BLOCKED"
                val rtt = entry.rttMs?.let { "${it}ms" } ?: "-"
                add("${entry.serviceId}=$state rtt=$rtt")
            }
        }
    }
}
