package app.novavpn.domain.model

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class FirefoxSettings(
    val mode: String = DEFAULT_MODE,
    val country: String = "",
    val transport: String = DEFAULT_TRANSPORT,
    val ipVersion: String = DEFAULT_IP_VERSION,
    val viaAether: Boolean = false,
    val fxFallback: Boolean = true,
    val alertPercent: Int = DEFAULT_ALERT_PERCENT,
    val migratedFromProfile: Boolean = false,
    val firefoxFastRejectPorts: Boolean = true
) {
    fun normalized(): FirefoxSettings {
        val cleanMode = normalizeMode(mode)
        val cleanCountry = country.trim().uppercase(Locale.ROOT)
        val cleanTransport = transport.trim().lowercase(Locale.ROOT).let {
            if (it in SUPPORTED_TRANSPORTS) it else DEFAULT_TRANSPORT
        }
        val cleanIp = ipVersion.trim().lowercase(Locale.ROOT).let {
            if (it in SUPPORTED_IP_VERSIONS) it else DEFAULT_IP_VERSION
        }
        return copy(
            mode = cleanMode,
            country = cleanCountry,
            transport = cleanTransport,
            ipVersion = cleanIp,
            alertPercent = alertPercent.coerceIn(0, 100)
        )
    }

    /**
     * Builds an internal, in-memory-only [VpnProfile] representing the active Firefox session.
     * Never persisted to the profile list and never treated as an ordinary user profile.
     */
    fun toTransientProfile(): VpnProfile {
        val norm = normalized()
        val useV6 = norm.ipVersion == "dual" || norm.ipVersion == "ipv6_first" || norm.ipVersion == "ipv6"
        return VpnProfile(
            id = TRANSIENT_PROFILE_ID,
            name = TRANSIENT_PROFILE_NAME,
            routeChain = if (norm.viaAether) RouteChain.AETHER_FIREFOX else RouteChain.FIREFOX,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            ipv4Enabled = norm.ipVersion != "ipv6",
            ipv6Enabled = useV6,
            requiresCountry = false,
            psiphonRegion = "",
            dnsMode = DnsMode.DOH,
            customDnsPrimary = "https://cloudflare-dns.com/dns-query",
            customDnsSecondary = "1.1.1.1",
            firefoxFastRejectPorts = norm.firefoxFastRejectPorts
        )
    }

    companion object {
        const val MODE_RECOMMENDED = "recommended"
        const val MODE_FAST = "fast"
        const val MODE_PICK = "pick"

        const val DEFAULT_MODE = MODE_RECOMMENDED
        const val DEFAULT_TRANSPORT = "h2"
        const val DEFAULT_IP_VERSION = "auto"
        const val DEFAULT_ALERT_PERCENT = 90

        const val TRANSIENT_PROFILE_ID = "__firefox__"
        const val TRANSIENT_PROFILE_NAME = "Firefox VPN"

        val SUPPORTED_TRANSPORTS = setOf("h2", "h3", "h1")
        val SUPPORTED_IP_VERSIONS = setOf("auto", "dual", "ipv6_first", "ipv4", "ipv6")

        fun normalizeMode(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "fast" -> MODE_FAST
            "pick" -> MODE_PICK
            "auto", "recommended", "", null -> MODE_RECOMMENDED
            else -> MODE_RECOMMENDED
        }
    }
}
