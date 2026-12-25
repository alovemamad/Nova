package app.novavpn.domain.model

/**
 * Pure Kotlin naming & summary builder for [VpnProfile] (NOVA-ROUND6 R5 & R8).
 * Never guesses values: only includes fields actually populated on the profile.
 */
object ProfileNaming {

    private val GENERIC_LABELS_LOWER: Set<String> = setOf(
        "پایدار",
        "سریع",
        "هوشمند",
        "خودکار",
        "اتوماتیک",
        "هوشمند (توصیه‌شده)",
        "فایرفاکس",
        "تور",
        "شبکه سخت",
        "شبکه‌ی سخت",
        "stable",
        "fast",
        "smart",
        "auto",
        "firefox",
        "tor",
        "hard net",
        "hard network",
        "default",
        "profile"
    )

    fun isGenericLabel(rawName: String?): Boolean {
        val trimmed = rawName?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        return trimmed.lowercase() in GENERIC_LABELS_LOWER
    }

    fun routeLabel(routeChain: RouteChain): String = when (routeChain) {
        RouteChain.SMART_AUTO -> "Smart Auto"
        RouteChain.AETHER -> "Aether"
        RouteChain.AETHER_PSIPHON -> "Aether+Psiphon"
        RouteChain.PSIPHON_REVERSE -> "Psiphon+Aether"
        RouteChain.AETHER_TOR -> "Aether+Tor"
        RouteChain.TOR_REVERSE -> "Tor+Aether"
        RouteChain.PSIPHON_ONLY -> "Psiphon"
        RouteChain.TOR_ONLY -> "Tor"
        RouteChain.FIREFOX -> "Firefox"
        RouteChain.AETHER_FIREFOX -> "Aether+Firefox"
    }

    fun carrierLabel(profile: VpnProfile): String? = when (profile.routeChain) {
        RouteChain.SMART_AUTO,
        RouteChain.PSIPHON_ONLY,
        RouteChain.TOR_ONLY -> null
        RouteChain.FIREFOX,
        RouteChain.AETHER_FIREFOX -> "H2"
        else -> when (profile.aetherProtocol) {
            AetherProtocol.WIREGUARD,
            AetherProtocol.WARP_IN_WARP -> "WG"
            AetherProtocol.MASQUE,
            AetherProtocol.WARP_IN_MASQUE,
            AetherProtocol.MASQUE_IN_MASQUE -> if (profile.masqueOverH2) "H2" else "H3"
        }
    }

    /**
     * Builds a concise deterministic name: `ROUTE · protocol · via CC · SNI`.
     * Omits any field that is empty or not applicable to the route.
     */
    fun autoName(profile: VpnProfile): String {
        if (profile.routeChain == RouteChain.SMART_AUTO) {
            return "Smart Auto"
        }
        val parts = mutableListOf<String>()
        parts += routeLabel(profile.routeChain)

        carrierLabel(profile)?.let { parts += it }

        val via = profile.effectiveExitCountry.trim().uppercase()
        if (via.isNotEmpty() && via != "AUTO") {
            parts += "via $via"
        } else {
            val psiphonCc = profile.psiphonRegion.trim().uppercase()
            val usesPsiphon = profile.routeChain == RouteChain.AETHER_PSIPHON ||
                profile.routeChain == RouteChain.PSIPHON_ONLY ||
                profile.routeChain == RouteChain.PSIPHON_REVERSE
            if (usesPsiphon && psiphonCc.isNotEmpty() && psiphonCc != "AUTO") {
                parts += psiphonCc
            }
        }

        val usesMasqueSni = profile.routeChain != RouteChain.PSIPHON_ONLY &&
            profile.routeChain != RouteChain.TOR_ONLY &&
            (profile.aetherProtocol == AetherProtocol.MASQUE ||
                profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE)
        val sni = profile.masqueSni.trim()
        if (usesMasqueSni && sni.isNotEmpty() && !sni.equals(VpnProfile.AUTO_MASQUE_SNI, ignoreCase = true) && !sni.equals(VpnProfile.BASE_MASQUE_SNI, ignoreCase = true)) {
            parts += sni
        }
        return parts.joinToString(" · ")
    }

    /**
     * Returns [profile.name] when user-authored or non-generic; otherwise falls back to [autoName].
     */
    fun displayTitle(profile: VpnProfile): String {
        val trimmed = profile.name.trim()
        return if (!isGenericLabel(trimmed)) trimmed else autoName(profile)
    }

    /**
     * One-line technical summary containing only real fields configured on [profile].
     */
    fun summaryLine(profile: VpnProfile): String {
        val parts = mutableListOf<String>()
        parts += routeLabel(profile.routeChain)
        carrierLabel(profile)?.let { parts += it }

        val usesMasque = profile.routeChain != RouteChain.PSIPHON_ONLY &&
            profile.routeChain != RouteChain.TOR_ONLY &&
            (profile.aetherProtocol == AetherProtocol.MASQUE ||
                profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
                profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE)
        if (usesMasque) {
            val sni = profile.masqueSni.trim()
            if (sni.isNotEmpty()) {
                parts += "SNI: $sni"
            }
        }

        val via = profile.effectiveExitCountry.trim().uppercase()
        if (via.isNotEmpty() && via != "AUTO") {
            parts += "via $via"
        }

        val psiphonCc = profile.psiphonRegion.trim().uppercase()
        val usesPsiphon = profile.routeChain == RouteChain.AETHER_PSIPHON ||
            profile.routeChain == RouteChain.PSIPHON_ONLY ||
            profile.routeChain == RouteChain.PSIPHON_REVERSE
        if (usesPsiphon && psiphonCc.isNotEmpty() && psiphonCc != "AUTO") {
            parts += "exit $psiphonCc"
        }

        val endpoint = profile.customEndpoint.trim()
        if (endpoint.isNotEmpty()) {
            parts += endpoint
        }

        if (profile.mtu != VpnProfile.DEFAULT_MTU) {
            parts += "MTU ${profile.mtu}"
        }
        if (profile.dnsMode != DnsMode.DOH) {
            parts += "DNS ${profile.dnsMode.name}"
        }
        return parts.joinToString(" • ")
    }

    /**
     * Appends `" (2)"`, `" (3)"`, ... to duplicate display titles while preserving order.
     */
    fun deduplicateTitles(profiles: List<VpnProfile>): Map<String, String> {
        val seenCounts = mutableMapOf<String, Int>()
        val result = mutableMapOf<String, String>()
        for (profile in profiles) {
            val base = displayTitle(profile)
            val count = (seenCounts[base] ?: 0) + 1
            seenCounts[base] = count
            result[profile.id] = if (count == 1) base else "$base ($count)"
        }
        return result
    }

    /**
     * Migrates only profiles whose [VpnProfile.name] is blank or a legacy generic label.
     * Custom user-authored names are never altered.
     */
    fun migrateLegacyGenericNames(profiles: List<VpnProfile>): List<VpnProfile> =
        profiles.map { profile ->
            if (isGenericLabel(profile.name)) {
                profile.copy(name = autoName(profile))
            } else {
                profile
            }
        }
}
