package app.novavpn.domain.model

import kotlinx.serialization.Serializable

/**
 * Shared base connection settings read by every route (only one route is active at a time).
 * Existing [VpnProfile] records are never deleted; [migrateProfilesToRouteOverrides] projects
 * them into a shared base plus optional per-route overrides in a rollback-safe way.
 */
@Serializable
data class SharedConnectionSettings(
    val sniList: List<String> = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
    val selectedSni: String = VpnProfile.DEFAULT_MASQUE_SNI,
    val exitCountry: String = "",
    val dnsMode: DnsMode = DnsMode.DOH,
    val dnsPrimary: String = "https://cloudflare-dns.com/dns-query",
    val dnsSecondary: String = "1.1.1.1",
    val mtu: Int = VpnProfile.DEFAULT_MTU,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.DISABLED,
    val splitTunnelPackages: Set<String> = emptySet(),
    val killSwitch: Boolean = false,
    val autoConnect: AutoConnectSettings = AutoConnectSettings(),
    val obfuscation: ObfuscationProfile = ObfuscationProfile.AUTO
)

/**
 * Optional per-route overrides layered on top of [SharedConnectionSettings].
 * Null fields inherit directly from the shared base.
 */
@Serializable
data class RouteOverrides(
    val aetherProtocol: AetherProtocol? = null,
    val masqueOverH2: Boolean? = null,
    val tlsFragment: Boolean? = null,
    val scanLevel: Int? = null,
    val opener: String? = null,
    val goolNat64: String? = null,
    val psiphonRegion: String? = null,
    val firefoxChained: Boolean? = null,
    val firefoxFastRejectPorts: Boolean? = null,
    val torUseBridges: Boolean? = null,
    val torBridges: List<String>? = null,
    val customEndpoint: String? = null,
    val ipv4Enabled: Boolean? = null,
    val ipv6Enabled: Boolean? = null
)

enum class RouteOptionKey {
    PROTOCOL,
    SNI,
    SCAN_LEVEL,
    EXIT_COUNTRY,
    FIREFOX_MODE,
    FIREFOX_FAST_REJECT_PORTS,
    TOR_BRIDGES,
    DNS,
    MTU,
    OBFUSCATION,
    AUTO_CONNECT
}

data class RouteOptionRow(
    val key: RouteOptionKey,
    val isShared: Boolean,
    val advancedOnly: Boolean = false
)

/**
 * Returns ONLY the configuration rows actually supported by [route]'s core.
 * Unsupported options must never appear on a route's settings sheet.
 */
fun RouteConfig(route: RouteChain, advancedMode: Boolean = false): List<RouteOptionRow> {
    val rows = when (route) {
        RouteChain.SMART_AUTO -> listOf(
            RouteOptionRow(RouteOptionKey.SNI, isShared = true),
            RouteOptionRow(RouteOptionKey.EXIT_COUNTRY, isShared = true),
            RouteOptionRow(RouteOptionKey.AUTO_CONNECT, isShared = true),
            RouteOptionRow(RouteOptionKey.DNS, isShared = true, advancedOnly = true),
            RouteOptionRow(RouteOptionKey.MTU, isShared = true, advancedOnly = true),
            RouteOptionRow(RouteOptionKey.OBFUSCATION, isShared = true, advancedOnly = true)
        )
        RouteChain.AETHER -> listOf(
            RouteOptionRow(RouteOptionKey.PROTOCOL, isShared = false),
            RouteOptionRow(RouteOptionKey.SNI, isShared = true),
            RouteOptionRow(RouteOptionKey.SCAN_LEVEL, isShared = false),
            RouteOptionRow(RouteOptionKey.EXIT_COUNTRY, isShared = true, advancedOnly = true),
            RouteOptionRow(RouteOptionKey.DNS, isShared = true, advancedOnly = true),
            RouteOptionRow(RouteOptionKey.MTU, isShared = true, advancedOnly = true),
            RouteOptionRow(RouteOptionKey.OBFUSCATION, isShared = true, advancedOnly = true)
        )
        RouteChain.AETHER_PSIPHON,
        RouteChain.PSIPHON_ONLY,
        RouteChain.PSIPHON_REVERSE -> listOf(
            RouteOptionRow(RouteOptionKey.EXIT_COUNTRY, isShared = true),
            RouteOptionRow(RouteOptionKey.MTU, isShared = true, advancedOnly = true)
        )
        RouteChain.FIREFOX,
        RouteChain.AETHER_FIREFOX -> listOf(
            RouteOptionRow(RouteOptionKey.EXIT_COUNTRY, isShared = true),
            RouteOptionRow(RouteOptionKey.FIREFOX_MODE, isShared = false),
            RouteOptionRow(RouteOptionKey.FIREFOX_FAST_REJECT_PORTS, isShared = false)
        )
        RouteChain.TOR_ONLY,
        RouteChain.AETHER_TOR,
        RouteChain.TOR_REVERSE -> listOf(
            RouteOptionRow(RouteOptionKey.TOR_BRIDGES, isShared = false),
            RouteOptionRow(RouteOptionKey.AUTO_CONNECT, isShared = true)
        )
    }
    return if (advancedMode) rows else rows.filterNot { it.advancedOnly }
}

/**
 * Projects a saved [VpnProfile] plus [SharedConnectionSettings] and [RouteOverrides] into
 * a single transient attempt profile without mutating any stored profile.
 */
fun applySharedAndOverrides(
    route: RouteChain,
    shared: SharedConnectionSettings,
    overrides: RouteOverrides = RouteOverrides(),
    baseProfile: VpnProfile = VpnProfile(id = "transient-${route.name.lowercase()}", name = route.name)
): VpnProfile {
    val cleanExit = shared.exitCountry.trim().uppercase()
    val effectivePsiphonRegion = overrides.psiphonRegion?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        ?: cleanExit.takeIf { it.length == 2 }
        ?: baseProfile.psiphonRegion
    val effectiveRoute = when {
        route == RouteChain.FIREFOX && overrides.firefoxChained == true -> RouteChain.AETHER_FIREFOX
        route == RouteChain.AETHER_FIREFOX && overrides.firefoxChained == false -> RouteChain.FIREFOX
        else -> route
    }
    return baseProfile.copy(
        routeChain = effectiveRoute,
        aetherProtocol = overrides.aetherProtocol ?: baseProfile.aetherProtocol,
        masqueOverH2 = overrides.masqueOverH2 ?: baseProfile.masqueOverH2,
        masqueSni = shared.selectedSni.ifBlank { baseProfile.masqueSni },
        masqueSniList = shared.sniList.joinToString(","),
        tlsFragment = overrides.tlsFragment ?: baseProfile.tlsFragment,
        scanLevel = overrides.scanLevel ?: baseProfile.scanLevel,
        opener = overrides.opener ?: baseProfile.opener,
        goolNat64 = overrides.goolNat64 ?: baseProfile.goolNat64,
        customEndpoint = overrides.customEndpoint ?: baseProfile.customEndpoint,
        ipv4Enabled = overrides.ipv4Enabled ?: baseProfile.ipv4Enabled,
        ipv6Enabled = overrides.ipv6Enabled ?: baseProfile.ipv6Enabled,
        mtu = shared.mtu,
        dnsMode = shared.dnsMode,
        customDnsPrimary = shared.dnsPrimary,
        customDnsSecondary = shared.dnsSecondary,
        obfuscation = shared.obfuscation,
        exitCountry = cleanExit,
        psiphonRegion = cleanExit.ifBlank { effectivePsiphonRegion },
        firefoxFastRejectPorts = overrides.firefoxFastRejectPorts ?: baseProfile.firefoxFastRejectPorts,
        torUseBridges = overrides.torUseBridges ?: baseProfile.torUseBridges,
        torBridges = overrides.torBridges ?: baseProfile.torBridges
    )
}

/**
 * Rollback-safe projection from legacy [VpnProfile] list + [AppSettings] into one
 * [SharedConnectionSettings] base and a map of per-route [RouteOverrides].
 * Never mutates or deletes any [VpnProfile].
 */
fun migrateProfilesToRouteOverrides(
    profiles: List<VpnProfile>,
    settings: AppSettings = AppSettings(),
    activeProfileId: String = settings.activeProfileId
): Pair<SharedConnectionSettings, Map<RouteChain, RouteOverrides>> {
    val active = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull()
    val shared = SharedConnectionSettings(
        sniList = settings.sniFallbackList.ifEmpty { VpnProfile.DEFAULT_SNI_FALLBACK_LIST },
        selectedSni = active?.masqueSni?.takeIf { it.isNotBlank() } ?: VpnProfile.DEFAULT_MASQUE_SNI,
        exitCountry = active?.effectiveExitCountry?.trim()?.uppercase().orEmpty(),
        dnsMode = active?.dnsMode ?: DnsMode.DOH,
        dnsPrimary = active?.customDnsPrimary ?: "https://cloudflare-dns.com/dns-query",
        dnsSecondary = active?.customDnsSecondary ?: "1.1.1.1",
        mtu = active?.mtu ?: VpnProfile.DEFAULT_MTU,
        splitTunnelMode = settings.splitTunnelMode,
        splitTunnelPackages = settings.splitTunnelPackages,
        autoConnect = settings.autoConnect,
        obfuscation = active?.obfuscation ?: ObfuscationProfile.AUTO
    )
    val overrides = linkedMapOf<RouteChain, RouteOverrides>()
    for (profile in profiles) {
        if (!overrides.containsKey(profile.routeChain)) {
            overrides[profile.routeChain] = RouteOverrides(
                aetherProtocol = profile.aetherProtocol,
                masqueOverH2 = profile.masqueOverH2,
                tlsFragment = profile.tlsFragment,
                scanLevel = profile.scanLevel,
                opener = profile.opener.takeIf { it.isNotBlank() },
                goolNat64 = profile.goolNat64.takeIf { it.isNotBlank() },
                psiphonRegion = profile.psiphonRegion.takeIf { it.isNotBlank() && it != "AUTO" },
                firefoxChained = when (profile.routeChain) {
                    RouteChain.AETHER_FIREFOX -> true
                    RouteChain.FIREFOX -> false
                    else -> null
                },
                firefoxFastRejectPorts = profile.firefoxFastRejectPorts,
                torUseBridges = profile.torUseBridges,
                torBridges = profile.torBridges.takeIf { it.isNotEmpty() },
                customEndpoint = profile.customEndpoint.takeIf { it.isNotBlank() },
                ipv4Enabled = profile.ipv4Enabled,
                ipv6Enabled = profile.ipv6Enabled
            )
        }
    }
    return shared to overrides
}
