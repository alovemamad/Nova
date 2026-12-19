// Adapted from mirarr-app/network-checker (GPL-3.0), lib/features/masque_scout/data/masque_sni_presets.dart
// Adapted from mirarr-app/network-checker (GPL-3.0), lib/features/masque_scout/data/masque_ip_ranges.dart
package app.novavpn.core.antifilter

/**
 * Curated Cloudflare MASQUE gateway seeds, ports, and SNI domain presets
 * ported from network-checker for bounded X1 scanning.
 */
object MasquePresets {

    /** Primary IPv4 seeds for X1.1a gateway race. */
    val seedGatewaysV4: List<String> = listOf(
        "162.159.198.1",
        "162.159.198.2",
        "162.159.199.1",
        "162.159.199.2",
        "162.159.196.1"
    )

    /** Extended IPv4 seeds from network-checker MasqueIpRanges.masqueSeedsV4. */
    val extendedSeedsV4: List<String> = listOf(
        "162.159.196.1",
        "162.159.195.1",
        "162.159.192.1",
        "162.159.197.3",
        "162.159.197.1",
        "162.159.198.2",
        "162.159.198.1",
        "162.159.193.1"
    )

    /** IPv6 seeds used when ipv6_working is true (per X1.1a). */
    val seedGatewaysV6: List<String> = listOf(
        "2606:4700:103::1",
        "2606:4700:103::2"
    )

    /** MASQUE ports ordered by preference. */
    val masquePorts: List<Int> = listOf(
        443,
        4443,
        8443,
        500,
        1701,
        4500,
        8095
    )

    /** Aether built-in SNI pool from MasqueSniPresets.aetherPool. */
    val aetherSniPool: List<String> = listOf(
        "www.cloudflare.com",
        "cdnjs.cloudflare.com",
        "imagedelivery.net",
        "static.cloudflareinsights.com",
        "developers.cloudflare.com",
        "blog.cloudflare.com",
        "speed.cloudflare.com",
        "dash.cloudflare.com",
        "cloudflareaccess.com",
        "consumer-masque.cloudflareclient.com"
    )

    /** Popular Cloudflare-proxied SNI domains from MasqueSniPresets.popularCloudflareDomains. */
    val popularCloudflareSnis: List<String> = listOf(
        "chatgpt.com",
        "www.cloudflare.com",
        "discord.com",
        "speed.cloudflare.com",
        "cdnjs.cloudflare.com",
        "cloudflare.com",
        "one.one.one.one",
        "unpkg.com",
        "hcaptcha.com",
        "npmjs.com",
        "medium.com",
        "canva.com",
        "gitlab.com",
        "www.speedtest.net",
        "stackoverflow.com"
    )

    /** Reachability target matrix required by X1.1e and reused by X2.4. */
    data class ReachabilityTarget(
        val id: String,
        val label: String,
        val host: String,
        val url: String
    )

    val reachabilityTargets: List<ReachabilityTarget> = listOf(
        ReachabilityTarget("google", "Google", "www.google.com", "https://www.google.com/generate_204"),
        ReachabilityTarget("youtube", "YouTube", "www.youtube.com", "https://www.youtube.com/generate_204"),
        ReachabilityTarget("instagram", "Instagram", "www.instagram.com", "https://www.instagram.com/"),
        ReachabilityTarget("telegram", "Telegram", "telegram.org", "https://telegram.org/"),
        ReachabilityTarget("whatsapp", "WhatsApp", "www.whatsapp.com", "https://www.whatsapp.com/"),
        ReachabilityTarget("chatgpt", "ChatGPT", "chatgpt.com", "https://chatgpt.com/"),
        ReachabilityTarget("mozilla_vpn", "Mozilla VPN", "vpn.mozilla.org", "https://vpn.mozilla.org/"),
        ReachabilityTarget("github", "GitHub", "github.com", "https://github.com/"),
        ReachabilityTarget("cloudflare", "Cloudflare", "www.cloudflare.com", "https://www.cloudflare.com/cdn-cgi/trace")
    )

    /**
     * Normalizes and validates a candidate SNI domain (strips scheme, path, port, trailing dot;
     * rejects IP literals and invalid labels). Ported from MasqueSniScanner.normalizeDomain.
     */
    fun normalizeDomain(raw: String): String? {
        var s = raw.trim().lowercase()
        if (s.isEmpty() || s.startsWith('#')) return null
        if (s.startsWith("https://")) s = s.substring(8)
        else if (s.startsWith("http://")) s = s.substring(7)
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        if (!s.startsWith('[')) {
            val colon = s.lastIndexOf(':')
            if (colon != -1 && s.substring(colon + 1).toIntOrNull() != null) {
                s = s.substring(0, colon)
            }
        }
        s = s.trimEnd('.')
        if (s.isEmpty() || s.length > 253 || !s.contains('.')) return null
        if (isIpLiteral(s)) return null
        val labels = s.split('.')
        if (labels.size < 2) return null
        val labelRegex = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        if (labels.any { it.isEmpty() || !labelRegex.matches(it) }) return null
        if (labels.last().all { it.isDigit() }) return null
        return s
    }

    /**
     * Builds deduplicated SNI candidates capped at [maxCount] (user SNIs first, then presets).
     */
    fun buildSniCandidates(userSnis: List<String>, maxCount: Int = 12): List<String> {
        val seen = LinkedHashSet<String>()
        for (raw in userSnis) {
            normalizeDomain(raw)?.let { seen.add(it) }
            if (seen.size >= maxCount) return seen.toList()
        }
        for (raw in popularCloudflareSnis + aetherSniPool) {
            normalizeDomain(raw)?.let { seen.add(it) }
            if (seen.size >= maxCount) return seen.toList()
        }
        return seen.toList()
    }

    /**
     * Builds `(host, port)` gateway race targets (IPv6 included only when [ipv6Working]).
     */
    fun buildGatewayCandidates(ipv6Working: Boolean): List<Pair<String, Int>> {
        val hosts = if (ipv6Working) seedGatewaysV4 + seedGatewaysV6 else seedGatewaysV4
        return hosts.flatMap { host ->
            masquePorts.map { port -> host to port }
        }
    }

    /** Parses Cloudflare `/cdn-cgi/trace` response into key-value pairs. */
    fun parseCloudflareTrace(text: String): Map<String, String> {
        if (text.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf('=')
            if (idx <= 0) continue
            val key = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                out[key] = value
            }
        }
        return out
    }

    fun isCloudflareTrace(trace: Map<String, String>): Boolean =
        trace.containsKey("fl") && !trace["colo"].isNullOrBlank()

    private fun isIpLiteral(value: String): Boolean {
        if (value.contains(':')) return true
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            val n = part.toIntOrNull()
            n != null && n in 0..255
        }
    }
}
