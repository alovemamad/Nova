package app.novavpn.core.tun

import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SplitTunnelMode
import app.novavpn.domain.model.TunEnginePreference
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile

data class VpnInterfacePlan(
    val allowedPackages: List<String>,
    val disallowedPackages: List<String>,
    val primaryDnsServer: String,
    val secondaryDnsServer: String?
)

object SplitTunnelPlanner {

    /**
     * In VPN mode, Nova's own process is always excluded from TUN (added to `disallowedPackages`
     * or omitted from `allowedPackages`) so core sockets can connect outside the TUN loop.
     */
    fun isSelfExcluded(selfPackage: String, settings: AppSettings): Boolean {
        if (settings.vpnMode != VpnMode.VPN) return true
        return when (settings.splitTunnelMode) {
            SplitTunnelMode.INCLUDE -> selfPackage !in settings.splitTunnelPackages
            SplitTunnelMode.EXCLUDE, SplitTunnelMode.DISABLED -> true
        }
    }

    /**
     * Computes non-conflicting allowed vs disallowed package lists for VpnService.Builder:
     * - INCLUDE: uses ONLY allowedPackages (never mixes disallowedPackages; self is excluded so core sockets stay outside TUN)
     * - EXCLUDE: disallows self + selected packages
     * - DISABLED: disallows self
     */
    fun plan(
        selfPackage: String,
        mode: SplitTunnelMode,
        selectedPackages: Set<String>,
        profile: VpnProfile,
        tunPreference: TunEnginePreference,
        singBoxAvailable: Boolean = SingBoxTunEngine.isAvailable()
    ): Result<VpnInterfacePlan> {
        val cleanedSelected = selectedPackages.map { it.trim() }.filter { it.isNotEmpty() && it != selfPackage }.distinct()

        val (allowed, disallowed) = when (mode) {
            SplitTunnelMode.INCLUDE -> {
                if (cleanedSelected.isEmpty()) {
                    return Result.failure(
                        IllegalArgumentException("Split tunneling INCLUDE mode requires at least one app selected")
                    )
                }
                cleanedSelected to emptyList()
            }
            SplitTunnelMode.EXCLUDE -> emptyList<String>() to (listOf(selfPackage) + cleanedSelected)
            SplitTunnelMode.DISABLED -> emptyList<String>() to listOf(selfPackage)
        }

        val isTorRoute = profile.routeChain == RouteChain.TOR_ONLY || profile.routeChain == RouteChain.AETHER_TOR
        val useSingBox = tunPreference == TunEnginePreference.SINGBOX_ONLY ||
            (tunPreference == TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV && singBoxAvailable)

        // Virtual DNS 198.18.0.2 is intercepted by sing-box `hijack-dns` AND by hev `mapdns`.
        // When sing-box is active, it handles all DNS over TCP/proxy directly without raw DNS server bypass.
        val primaryDns = when {
            useSingBox -> VIRTUAL_TUN_DNS
            isTorRoute -> VIRTUAL_TUN_DNS
            profile.dnsMode == DnsMode.PLAIN &&
                profile.customDnsPrimary.count { it == '.' } == 3 -> profile.customDnsPrimary.trim()
            else -> VIRTUAL_TUN_DNS
        }

        val secondaryDns = if (useSingBox || isTorRoute) {
            null
        } else {
            profile.customDnsSecondary.trim()
                .takeIf { it.isNotBlank() && it.count { c -> c == '.' } == 3 && it != primaryDns }
        }

        return Result.success(
            VpnInterfacePlan(
                allowedPackages = allowed,
                disallowedPackages = disallowed,
                primaryDnsServer = primaryDns,
                secondaryDnsServer = secondaryDns
            )
        )
    }

    const val VIRTUAL_TUN_DNS = "198.18.0.2"
}
