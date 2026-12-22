// Adapted from armanlife/arman-vpn-client (GPL-3.0), core/mobile/mobile.go & app/android/app/src/main/kotlin/com/arman/firefoxvpn/CoreService.kt
package app.novavpn.core.firefox

import app.novavpn.domain.model.SplitTunnelMode
import java.util.concurrent.ConcurrentHashMap

/** Parsed output from `fxcore`'s stdout line `FXCORE_TUN <abs path> <mtu>`. */
data class FxTunConfig(
    val configPath: String,
    val mtu: Int
)

/** Pure, testable Android VpnService.Builder parameters for Firefox routes (Arman data path). */
data class FirefoxVpnBuilderParams(
    val mtu: Int,
    val ipv4Address: String,
    val ipv4Prefix: Int,
    val ipv4Route: String,
    val ipv4RoutePrefix: Int,
    val ipv6Address: String,
    val ipv6Prefix: Int,
    val ipv6Route: String,
    val ipv6RoutePrefix: Int,
    val dnsServer: String,
    val metered: Boolean,
    val allowedApps: List<String>,
    val disallowedApps: List<String>
)

/**
 * Arman-aligned Firefox VPN TUN constants, stdout line parsers, builder parameter construction,
 * and rate-limited per-destination failure logging.
 */
object FirefoxVpnConfig {
    const val VPN_IPV4 = "172.19.0.1"
    const val VPN_IPV4_PREFIX = 30
    const val VPN_DNS = "172.19.0.2"
    const val VPN_IPV6 = "fdfe:dcba:9876::1"
    const val VPN_IPV6_PREFIX = 126
    const val DEFAULT_MTU = 1500
    const val DIRECT_ATTEMPT_CAP_MS = 25_000L
    const val TUN_CONFIG_PREFIX = "FXCORE_TUN "
    const val DIRECT_APPS_PREFIX = "FXCORE_DIRECT_APPS "
    const val READY_PREFIX = "FXCORE_READY "
    const val MIN_VALID_MTU = 576
    const val MAX_VALID_MTU = 1500

    /** Parses `FXCORE_TUN <absolute path> <mtu>`, supporting paths that may contain spaces. */
    fun parseTunReadyLine(line: String): FxTunConfig? {
        val trimmed = line.trim()
        if (!trimmed.startsWith(TUN_CONFIG_PREFIX)) return null
        val payload = trimmed.removePrefix(TUN_CONFIG_PREFIX).trim()
        if (payload.isEmpty()) return null
        val lastSpace = payload.lastIndexOf(' ')
        if (lastSpace <= 0) return null
        val path = payload.substring(0, lastSpace).trim()
        val mtu = payload.substring(lastSpace + 1).trim().toIntOrNull() ?: return null
        if (path.isEmpty() || mtu <= 0) return null
        return FxTunConfig(configPath = path, mtu = mtu.coerceIn(MIN_VALID_MTU, MAX_VALID_MTU))
    }

    /** Parses `FXCORE_DIRECT_APPS pkg1,pkg2,...` (empty list is valid). */
    fun parseDirectAppsLine(line: String): List<String>? {
        val trimmed = line.trim()
        if (trimmed == DIRECT_APPS_PREFIX.trim()) return emptyList()
        if (!trimmed.startsWith(DIRECT_APPS_PREFIX)) return null
        val payload = trimmed.removePrefix(DIRECT_APPS_PREFIX).trim()
        if (payload.isEmpty()) return emptyList()
        return payload.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    /**
     * Builds VPN interface parameters matching Arman's `CoreService.startTunnel()`:
     * - `172.19.0.1/30` + `0.0.0.0/0`
     * - `fdfe:dcba:9876::1/126` + `::/0`
     * - DNS `172.19.0.2` (served by hev `mapdns` with fake addresses from `tun.FakeNet()`)
     * - `metered = false`
     * - Excludes [selfPackage] and [directApps] (skipping uninstalled when [installedPackages] is non-null).
     * - Honors [splitTunnelMode]: when INCLUDE results in zero installed apps, falls back to disallowing
     *   [selfPackage] (+ [directApps]) so the allow-list is NEVER empty (which causes a routing loop).
     */
    fun buildBuilderParams(
        selfPackage: String,
        tunMtu: Int,
        directApps: List<String> = emptyList(),
        splitTunnelMode: SplitTunnelMode = SplitTunnelMode.DISABLED,
        selectedPackages: Set<String> = emptySet(),
        installedPackages: Set<String>? = null
    ): FirefoxVpnBuilderParams {
        val effectiveMtu = (if (tunMtu > 0) tunMtu else DEFAULT_MTU).coerceIn(MIN_VALID_MTU, MAX_VALID_MTU)
        fun keepInstalled(pkgs: Collection<String>): List<String> =
            pkgs.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .filter { installedPackages == null || it in installedPackages }
                .distinct()
                .toList()

        val cleanSelected = selectedPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != selfPackage }
            .toSet()

        if (splitTunnelMode == SplitTunnelMode.INCLUDE) {
            val allowed = keepInstalled(cleanSelected)
            if (allowed.isNotEmpty()) {
                return FirefoxVpnBuilderParams(
                    mtu = effectiveMtu,
                    ipv4Address = VPN_IPV4,
                    ipv4Prefix = VPN_IPV4_PREFIX,
                    ipv4Route = "0.0.0.0",
                    ipv4RoutePrefix = 0,
                    ipv6Address = VPN_IPV6,
                    ipv6Prefix = VPN_IPV6_PREFIX,
                    ipv6Route = "::",
                    ipv6RoutePrefix = 0,
                    dnsServer = VPN_DNS,
                    metered = false,
                    allowedApps = allowed,
                    disallowedApps = emptyList()
                )
            }
            // Fall through to disallow-mode so we never pass an empty allow-list to VpnService.Builder.
        }

        val excludedDirect = keepInstalled(directApps.filter { it != selfPackage })
        val excludedSelected = if (splitTunnelMode == SplitTunnelMode.EXCLUDE) {
            keepInstalled(cleanSelected)
        } else {
            emptyList()
        }
        val disallowed = (listOf(selfPackage) + excludedDirect + excludedSelected)
            .filter { it.isNotBlank() }
            .distinct()

        return FirefoxVpnBuilderParams(
            mtu = effectiveMtu,
            ipv4Address = VPN_IPV4,
            ipv4Prefix = VPN_IPV4_PREFIX,
            ipv4Route = "0.0.0.0",
            ipv4RoutePrefix = 0,
            ipv6Address = VPN_IPV6,
            ipv6Prefix = VPN_IPV6_PREFIX,
            ipv6Route = "::",
            ipv6RoutePrefix = 0,
            dnsServer = VPN_DNS,
            metered = false,
            allowedApps = emptyList(),
            disallowedApps = disallowed
        )
    }

    /**
     * Parses per-destination proxy rejection / failure lines from fxcore logs into
     * `(destinationKey, port, reason)` for rate-limited INFO logging under `FirefoxTun`.
     */
    fun extractDestinationFailure(line: String): DestinationFailure? {
        val low = line.lowercase()
        val looksLikeFailure = low.contains("refused") ||
            low.contains("rejected") ||
            low.contains("blocked") ||
            low.contains("request rejected") ||
            low.contains("dial failed") ||
            low.contains("forbidden port")
        if (!looksLikeFailure) return null
        val withoutTimestamps = ISO_TIMESTAMP_REGEX.replace(line, " ")
        val hostPort = DEST_HOST_PORT_REGEX.find(withoutTimestamps)
            ?: HOST_PORT_REGEX.find(withoutTimestamps)
            ?: return null
        val host = hostPort.groupValues[1].trim().trimEnd('.')
        val port = hostPort.groupValues[2].toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        if (!isValidFailureHost(host)) return null
        val reason = when {
            low.contains("code=2") || low.contains("not allowed") || low.contains("forbidden") -> "port_rejected"
            low.contains("refused") -> "refused"
            low.contains("timeout") || low.contains("deadline") -> "timeout"
            else -> "rejected"
        }
        return DestinationFailure(destination = host, port = port, reason = reason)
    }

    private fun isValidFailureHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (ISO_DATE_PREFIX_REGEX.containsMatchIn(host)) return false
        if (host.equals("localhost", ignoreCase = true)) return true
        // IPv4 literal
        val octets = host.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) return true
        // Domain name must contain at least one dot and valid TLD letters
        if (!host.contains('.')) return false
        val tld = octets.last()
        return tld.length >= 2 && tld.all { it.isLetter() }
    }

    private val ISO_TIMESTAMP_REGEX = Regex("""\b\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?Z?\b""")
    private val ISO_DATE_PREFIX_REGEX = Regex("""^\d{4}-\d{2}-\d{2}T\d{1,2}$""")
    private val DEST_HOST_PORT_REGEX = Regex("""\bdest=([a-zA-Z0-9._-]+):(\d{1,5})\b""")
    private val HOST_PORT_REGEX = Regex("""\b([a-zA-Z0-9](?:[a-zA-Z0-9._-]{0,251}[a-zA-Z0-9])?):(\d{1,5})\b""")
}

data class DestinationFailure(
    val destination: String,
    val port: Int,
    val reason: String
) {
    val key: String get() = "${destination.lowercase()}:$port"
}

/** Rate-limits destination failure logs to once per destination per [windowMs] (default 60s). */
class FirefoxFailureLogLimiter(
    private val windowMs: Long = 60_000L,
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lastLoggedAt = ConcurrentHashMap<String, Long>()

    fun shouldLog(key: String): Boolean {
        val now = nowMs()
        val prev = lastLoggedAt[key]
        if (prev != null && now - prev < windowMs) return false
        lastLoggedAt[key] = now
        if (lastLoggedAt.size > 256) {
            lastLoggedAt.entries.removeIf { now - it.value >= windowMs }
        }
        return true
    }

    fun clear() {
        lastLoggedAt.clear()
    }
}

/** Counts rejected non-web destination ports (e.g. 853/5222/5228, code=2) from fxcore TUN logs (report only). */
object FxRejectedPortCounter {
    private val WEB_PORTS = setOf(80, 443, 8080, 8443)
    val TRACKED_PORTS = setOf(853, 5222, 5228)
    private val counts = ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()

    fun recordIfNonWebRejected(failure: DestinationFailure) {
        if (failure.reason != "port_rejected") return
        if (failure.port in WEB_PORTS) return
        counts.computeIfAbsent(failure.port) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
    }

    fun snapshot(): Map<Int, Int> =
        counts.entries.associate { (k, v) -> k to v.get() }.filterValues { it > 0 }.toSortedMap()

    fun totalCount(): Int = counts.values.sumOf { it.get() }

    fun formatCompactLine(): String? {
        val snap = snapshot()
        if (snap.isEmpty()) return null
        val breakdown = snap.entries.joinToString(",") { "${it.key}=${it.value}" }
        return "total=${snap.values.sum()} ports=[$breakdown]"
    }

    fun reset() {
        counts.clear()
    }
}
