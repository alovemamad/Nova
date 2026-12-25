package app.novavpn.core.process

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.ObfuscationProfile
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.routing.GeoRulePolicy
import app.novavpn.domain.routing.RuleKind
import app.novavpn.domain.routing.RoutingRuleParser
import app.novavpn.domain.validation.InputValidators
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.ExitCountryCatalog
import app.novavpn.domain.model.MasqueIpVersion
import java.io.File
import java.util.Locale

interface CoreAdapter {
    val id: String
    val requiredBinaryNames: List<String>
    fun isReadinessLine(line: String): Boolean
    fun extractEndpoint(line: String): String? = null
    fun extractExitCountry(line: String): String? = null
}

/**
 * Verified CLI contract for CluvexStudio/Aether v2.5.0 (`libaether.so`), aligned with 8VPN:
 * - `--config <path>` identity config path inside writable app files dir
 * - `--bind <host:port>` SOCKS5 listen address (no auth; loopback by default)
 * - `--http-proxy <host:port>` optional HTTP CONNECT listen address
 * - `--masque` | `--wg` | `--gool` | `--gool --gool-classic` | `--mim`
 * - `--h3` (QUIC/HTTP3) or `--h2` (HTTP/2 over TCP) + `--fragment` (TLS ClientHello fragmentation)
 * - `--masque-sni <host[,host...]>` (auto internal list when omitted; "base" mapped to www.cloudflare.com)
 * - `--handshake-via <CC|socks5://...|http://...>` + `--native-lib-dir <dir>` (H3 exit country)
 * - `--nat64 <spec|off>` (`gool` WARP-in-MASQUE NAT64 exit selector)
 * - `--opener <stun|quic-v2|off>` (H3 UDP handshake opener)
 * - `--noize <off|light|firewall|balanced|gfw|aggressive>` (omitted when obfuscation is AUTO)
 * - `--peer <ip:port>` / `--h2-peer <ip:port>` / `--wg-peer <ip:port>` / `--wiw-outer <ip:port>` / `--mim-outer <ip:port>`
 * - `--turbo` | `--balanced` | `--thorough`
 * - `--quick-reconnect` | `--no-quick-reconnect`
 * - `-4` | `-6` | `--dual`
 * - `--dns <ip[,ip]>` (inside-tunnel plain resolvers when plain IP DNS is configured)
 * - `--upstream <uri>`
 * - `--route-direct <comma-separated>` / `--route-block <comma-separated>`
 * - Built-in Psiphon orchestration: `--psiphon` / `--psiphon-only` / `--psiphon-reverse`
 * - Built-in Arti Tor orchestration: `--tor` / `--tor-only` / `--tor-reverse`
 * - Env: `AETHER_MASQUE_MTU`, `AETHER_LOG_LEVEL`, `AETHER_TOR_PT`
 */
object AetherCoreAdapter : CoreAdapter {
    override val id: String = "aether"
    override val requiredBinaryNames: List<String> = listOf("libaether.so")

    const val DEFAULT_DISPLAY_VERSION = "Aether 2.5.0"
    private val IPV4_ENDPOINT_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3}:\d{2,5})""")
    private val IPV6_ENDPOINT_REGEX = Regex("""(\[[0-9a-fA-F:]+]:\d{2,5})""")
    private val AETHER_VERSION_REGEX = Regex("""\bAether\s+v?(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)""", RegexOption.IGNORE_CASE)

    @Volatile
    var detectedVersion: String? = null
        private set

    fun displayVersion(): String = detectedVersion ?: DEFAULT_DISPLAY_VERSION

    fun captureVersionFromLine(line: String): String? {
        if (detectedVersion != null) return detectedVersion
        val match = AETHER_VERSION_REGEX.find(line.trim()) ?: return null
        val formatted = "Aether ${match.groupValues[1]}"
        detectedVersion = formatted
        return formatted
    }

    internal fun resetDetectedVersionForTest() {
        detectedVersion = null
    }

    fun supportsMasqueSni(routeChain: RouteChain, protocol: AetherProtocol): Boolean {
        if (routeChain == RouteChain.PSIPHON_ONLY ||
            routeChain == RouteChain.TOR_ONLY ||
            routeChain == RouteChain.FIREFOX
        ) return false
        if (routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE) return true
        return protocol == AetherProtocol.MASQUE ||
            protocol == AetherProtocol.WARP_IN_MASQUE ||
            protocol == AetherProtocol.MASQUE_IN_MASQUE
    }

    internal fun sanitizeExtraArgsFor250(extraArgs: List<String>): Pair<List<String>, String?> {
        val cleaned = mutableListOf<String>()
        var migratedList: String? = null
        var i = 0
        while (i < extraArgs.size) {
            val token = extraArgs[i]
            when {
                token == "--masque-sni-list" -> {
                    val value = extraArgs.getOrNull(i + 1)
                    if (value != null && !value.startsWith("-")) {
                        migratedList = value
                        i += 2
                        continue
                    }
                    i += 1
                    continue
                }
                token.startsWith("--masque-sni-list=") -> {
                    migratedList = token.substringAfter('=')
                    i += 1
                    continue
                }
                else -> {
                    cleaned.add(token)
                    i += 1
                }
            }
        }
        return cleaned to migratedList
    }

    fun buildMasqueSniArgs(
        profileSni: String,
        profileList: String,
        extraArgs: List<String>,
        onMigratedLegacyFlag: ((String) -> Unit)? = null
    ): List<String> {
        val hasExplicitSniArg = extraArgs.any { it == "--masque-sni" || it.startsWith("--masque-sni=") }
        val (_, legacyListValue) = sanitizeExtraArgsFor250(extraArgs)
        if (hasExplicitSniArg) {
            if (legacyListValue != null) {
                val msg = "Ignored deprecated --masque-sni-list because explicit --masque-sni is set"
                onMigratedLegacyFlag?.invoke(msg)
                LogRepository.i("CoreAdapter", msg)
            }
            return emptyList()
        }
        if (legacyListValue != null) {
            val cleanMigrated = InputValidators.normalizeMasqueSniList(
                legacyListValue.split(',').joinToString(",") { tok ->
                    if (tok.trim().equals(VpnProfile.BASE_MASQUE_SNI, ignoreCase = true)) {
                        VpnProfile.LEGACY_DEFAULT_SNI
                    } else {
                        tok
                    }
                }
            )
            val msg = "Migrated deprecated --masque-sni-list to --masque-sni"
            onMigratedLegacyFlag?.invoke(msg)
            LogRepository.i("CoreAdapter", msg)
            return if (cleanMigrated.isNotEmpty()) listOf("--masque-sni", cleanMigrated) else emptyList()
        }

        val cleanSni = profileSni.trim()
        val cleanList = InputValidators.normalizeMasqueSniList(profileList)
        val isAutoSni = cleanSni.isEmpty() || cleanSni.equals(VpnProfile.AUTO_MASQUE_SNI, ignoreCase = true)
        if (isAutoSni) {
            return if (cleanList.isNotEmpty()) listOf("--masque-sni", cleanList) else emptyList()
        }
        if (cleanSni.equals(VpnProfile.BASE_MASQUE_SNI, ignoreCase = true)) {
            return listOf("--masque-sni", VpnProfile.LEGACY_DEFAULT_SNI)
        }
        if (cleanSni.contains(',')) {
            val sanitizedTokens = cleanSni.split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.equals(VpnProfile.AUTO_MASQUE_SNI, ignoreCase = true) }
                .map {
                    if (it.equals(VpnProfile.BASE_MASQUE_SNI, ignoreCase = true)) {
                        VpnProfile.LEGACY_DEFAULT_SNI
                    } else {
                        it
                    }
                }
                .distinct()
            return when {
                sanitizedTokens.isNotEmpty() -> listOf("--masque-sni", sanitizedTokens.joinToString(","))
                cleanList.isNotEmpty() -> listOf("--masque-sni", cleanList)
                else -> emptyList()
            }
        }
        return listOf("--masque-sni", cleanSni)
    }

    /**
     * D11 single-core exit argument builder driven by shared base settings plus optional per-route overrides.
     * Emits arguments for strictly one core (never two TUN owners).
     */
    fun buildExitArgs(
        route: RouteChain,
        shared: app.novavpn.domain.model.SharedConnectionSettings,
        overrides: app.novavpn.domain.model.RouteOverrides = app.novavpn.domain.model.RouteOverrides(),
        nativeDir: File,
        extraArgs: List<String> = emptyList(),
        onExitCountryIgnored: ((String) -> Unit)? = null
    ): List<String> {
        val projected = app.novavpn.domain.model.applySharedAndOverrides(
            route = route,
            shared = shared,
            overrides = overrides
        )
        val effectiveRoute = projected.routeChain
        val effectiveProtocol = projected.aetherProtocol
        val useH2 = projected.masqueOverH2
        val ipMode = when {
            projected.ipv4Enabled && projected.ipv6Enabled -> MasqueIpVersion.DUAL
            !projected.ipv4Enabled && projected.ipv6Enabled -> MasqueIpVersion.V6
            else -> MasqueIpVersion.V4
        }
        val args = mutableListOf<String>()
        when (effectiveRoute) {
            RouteChain.SMART_AUTO, RouteChain.AETHER -> {
                when (effectiveProtocol) {
                    AetherProtocol.MASQUE -> args.add(if (useH2) "--h2" else "--h3")
                    AetherProtocol.WIREGUARD -> args.add("--wg")
                    AetherProtocol.WARP_IN_MASQUE -> {
                        args.add("--gool")
                        args.add(if (useH2) "--h2" else "--h3")
                    }
                    AetherProtocol.WARP_IN_WARP -> {
                        args.add("--gool")
                        args.add("--gool-classic")
                    }
                    AetherProtocol.MASQUE_IN_MASQUE -> {
                        args.add("--mim")
                        args.add(if (useH2) "--h2" else "--h3")
                    }
                }
                if (supportsMasqueSni(effectiveRoute, effectiveProtocol)) {
                    args.addAll(
                        buildMasqueSniArgs(
                            profileSni = projected.masqueSni,
                            profileList = projected.masqueSniList,
                            extraArgs = extraArgs
                        )
                    )
                }
            }
            RouteChain.AETHER_PSIPHON -> {
                args.add("--psiphon")
                val region = resolvePsiphonRegion(projected)
                if (!region.isNullOrBlank()) {
                    args.addAll(listOf("--psiphon-region", region))
                }
            }
            RouteChain.PSIPHON_ONLY -> {
                args.add("--psiphon-only")
                val region = resolvePsiphonRegion(projected)
                if (!region.isNullOrBlank()) {
                    args.addAll(listOf("--psiphon-region", region))
                }
            }
            RouteChain.PSIPHON_REVERSE -> {
                args.add("--h2")
                args.add("--psiphon")
            }
            RouteChain.TOR_ONLY -> {
                args.add("--tor-only")
                if (projected.torUseBridges && projected.torBridges.isNotEmpty()) {
                    args.add("--tor-bridges")
                }
            }
            RouteChain.AETHER_TOR -> {
                args.add("--tor")
                if (projected.torUseBridges && projected.torBridges.isNotEmpty()) {
                    args.add("--tor-bridges")
                }
            }
            RouteChain.TOR_REVERSE -> {
                args.add("--h2")
                args.add("--tor")
            }
            RouteChain.FIREFOX -> {
                args.add("--firefox-only")
                val cc = InputValidators.normalizeExitCountry(projected.effectiveExitCountry)
                if (cc.matches(Regex("^[A-Za-z]{2}$"))) {
                    args.addAll(listOf("--exit-country", cc))
                }
            }
            RouteChain.AETHER_FIREFOX -> {
                args.add("--h2")
                args.add("--firefox-chain")
                val cc = InputValidators.normalizeExitCountry(projected.effectiveExitCountry)
                if (cc.matches(Regex("^[A-Za-z]{2}$"))) {
                    args.addAll(listOf("--exit-country", cc))
                }
            }
        }
        args.addAll(
            buildExitArgs(
                profile = projected,
                routeChain = effectiveRoute,
                effectiveProtocol = effectiveProtocol,
                useH2 = useH2,
                ipMode = ipMode,
                nativeDir = nativeDir,
                extraArgs = extraArgs,
                onExitCountryIgnored = onExitCountryIgnored
            )
        )
        return args
    }

    fun buildExitArgs(
        profile: VpnProfile,
        routeChain: RouteChain,
        effectiveProtocol: AetherProtocol,
        useH2: Boolean,
        ipMode: MasqueIpVersion,
        nativeDir: File,
        extraArgs: List<String>,
        onExitCountryIgnored: ((String) -> Unit)? = null
    ): List<String> {
        val args = mutableListOf<String>()
        val isReverseRoute = routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE
        val isMasqueFamily = effectiveProtocol == AetherProtocol.MASQUE ||
            effectiveProtocol == AetherProtocol.WARP_IN_MASQUE ||
            effectiveProtocol == AetherProtocol.MASQUE_IN_MASQUE
        val isAetherRoute = routeChain != RouteChain.PSIPHON_ONLY &&
            routeChain != RouteChain.TOR_ONLY &&
            routeChain != RouteChain.FIREFOX &&
            !isReverseRoute

        val cleanExitCountry = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        val carrierTag = if (useH2) "h2" else "h3"
        val hasExplicitHandshakeVia = extraArgs.any { it == "--handshake-via" || it.startsWith("--handshake-via=") }
        val hasExplicitNativeLibDir = extraArgs.any { it == "--native-lib-dir" || it.startsWith("--native-lib-dir=") }
        val isTwoLetterCountry = cleanExitCountry.matches(Regex("^[A-Za-z]{2}$"))

        if (cleanExitCountry.isEmpty()) {
            LogRepository.i(
                "ExitCountry",
                "ExitCountry: requested=NONE route=${routeChain.name} reason=none"
            )
        } else if (hasExplicitHandshakeVia) {
            LogRepository.i(
                "ExitCountry",
                "ExitCountry: requested=$cleanExitCountry route=H3_VIA reason=explicit_handshake_via"
            )
        } else if (routeChain == RouteChain.AETHER_PSIPHON && isTwoLetterCountry) {
            val resolvedRegion = resolvePsiphonRegion(profile)
            LogRepository.i(
                "ExitCountry",
                "ExitCountry: requested=$cleanExitCountry route=H2_PSIPHON reason=psiphon_region_${resolvedRegion ?: "unsupported"}"
            )
        } else if ((routeChain == RouteChain.FIREFOX || routeChain == RouteChain.AETHER_FIREFOX) && isTwoLetterCountry) {
            LogRepository.i(
                "ExitCountry",
                "ExitCountry: requested=$cleanExitCountry route=FIREFOX reason=firefox_exit_country"
            )
        } else {
            val ignoreReason = when {
                routeChain == RouteChain.PSIPHON_ONLY ||
                    routeChain == RouteChain.TOR_ONLY -> "route=${routeChain.name}"
                isReverseRoute -> "reverse_route_h2"
                !isMasqueFamily -> "protocol=${effectiveProtocol.name}"
                useH2 -> "carrier=h2"
                ipMode == MasqueIpVersion.V6 -> "ip=ipv6-only"
                else -> null
            }
            val isApplied = ignoreReason == null
            if (isApplied) {
                LogRepository.i("ExitCountry", "ExitCountry: requested=$cleanExitCountry route=H3_VIA reason=applied")
                args.addAll(listOf("--handshake-via", cleanExitCountry))
                if (isTwoLetterCountry && !hasExplicitNativeLibDir) {
                    args.addAll(listOf("--native-lib-dir", nativeDir.absolutePath))
                }
            } else {
                LogRepository.w(
                    "ExitCountry",
                    "ExitCountry: requested=$cleanExitCountry route=${routeChain.name} reason=unavailable_$ignoreReason"
                )
                onExitCountryIgnored?.invoke("exit country unavailable: $ignoreReason")
            }
        }

        val cleanNat64 = InputValidators.normalizeNat64(profile.goolNat64)
        val hasExplicitNat64 = extraArgs.any { it == "--nat64" || it.startsWith("--nat64=") }
        if (effectiveProtocol == AetherProtocol.WARP_IN_MASQUE &&
            !isReverseRoute &&
            cleanNat64.isNotEmpty() &&
            !hasExplicitNat64
        ) {
            args.addAll(listOf("--nat64", cleanNat64))
        }

        val cleanOpener = InputValidators.normalizeOpener(profile.opener)
        val hasExplicitOpener = extraArgs.any { it == "--opener" || it.startsWith("--opener=") }
        if (!useH2 && isAetherRoute && isMasqueFamily && cleanOpener.isNotEmpty() && !hasExplicitOpener) {
            args.addAll(listOf("--opener", cleanOpener))
        }
        return args
    }

    fun buildTunnelArgs(
        nativeDir: File,
        workDir: File,
        socksBindAddress: String,
        httpBindAddress: String?,
        profile: VpnProfile,
        settings: AppSettings,
        useFreshScan: Boolean,
        extraArgs: List<String>,
        routeChain: RouteChain,
        chainExitSocksBind: String? = null,
        chainExitHttpBind: String? = null,
        nonVpnDnsServers: List<String> = emptyList(),
        psiphonSlot: Int = 0,
        extraCompiledDirectRules: List<String> = emptyList(),
        extraCompiledBlockRules: List<String> = emptyList(),
        forceQuickReconnect: Boolean? = null,
        endpointOverride: String? = null,
        scanLevelOverride: Int? = null
    ): List<String> {
        workDir.mkdirs()
        val bin = File(nativeDir, "libaether.so").absolutePath
        val configPath = File(workDir, "aether.toml").absolutePath
        val args = mutableListOf(bin, "--config", configPath)

        val (sanitizedExtraArgs, _) = sanitizeExtraArgsFor250(extraArgs)

        when (routeChain) {
            RouteChain.PSIPHON_ONLY -> {
                args.add("--psiphon-only")
                args.addAll(listOf("--bind", socksBindAddress))
                appendPsiphonArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = null,
                    httpBind = httpBindAddress,
                    extraArgs = sanitizedExtraArgs,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
                appendUpstream(args, profile)
                args.addAll(sanitizedExtraArgs)
                return args
            }

            RouteChain.TOR_ONLY -> {
                args.add("--tor-only")
                args.addAll(listOf("--bind", socksBindAddress))
                appendTorArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = null,
                    httpBind = httpBindAddress
                )
                appendUpstream(args, profile)
                args.addAll(sanitizedExtraArgs)
                return args
            }

            RouteChain.AETHER, RouteChain.SMART_AUTO, RouteChain.AETHER_FIREFOX -> {
                args.addAll(listOf("--bind", socksBindAddress))
                if (httpBindAddress != null) {
                    args.addAll(listOf("--http-proxy", httpBindAddress))
                }
            }

            RouteChain.FIREFOX -> {
                args.addAll(listOf("--bind", socksBindAddress))
            }

            RouteChain.AETHER_PSIPHON -> {
                args.addAll(listOf("--bind", socksBindAddress))
                args.add("--psiphon")
                appendPsiphonArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = chainExitSocksBind,
                    httpBind = chainExitHttpBind,
                    extraArgs = sanitizedExtraArgs,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
            }

            RouteChain.PSIPHON_REVERSE -> {
                args.addAll(listOf("--bind", socksBindAddress))
                if (httpBindAddress != null) {
                    args.addAll(listOf("--http-proxy", httpBindAddress))
                }
                args.add("--psiphon-reverse")
                appendPsiphonArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = chainExitSocksBind,
                    httpBind = chainExitHttpBind,
                    extraArgs = sanitizedExtraArgs,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
            }

            RouteChain.AETHER_TOR -> {
                args.addAll(listOf("--bind", socksBindAddress))
                args.add("--tor")
                appendTorArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = chainExitSocksBind,
                    httpBind = chainExitHttpBind
                )
            }

            RouteChain.TOR_REVERSE -> {
                args.addAll(listOf("--bind", socksBindAddress))
                if (httpBindAddress != null) {
                    args.addAll(listOf("--http-proxy", httpBindAddress))
                }
                args.add("--tor-reverse")
                appendTorArgs(
                    args = args,
                    nativeDir = nativeDir,
                    workDir = workDir,
                    profile = profile,
                    bindOverride = chainExitSocksBind,
                    httpBind = chainExitHttpBind
                )
            }
        }

        val isReverseRoute = routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE
        val effectiveProtocol = if (isReverseRoute) AetherProtocol.MASQUE else profile.aetherProtocol
        val hasExplicitCarrierArg = sanitizedExtraArgs.any { it == "--h2" || it == "--h3" }
        val useH2 = when {
            isReverseRoute -> true
            hasExplicitCarrierArg -> sanitizedExtraArgs.contains("--h2")
            else -> profile.masqueOverH2
        }

        // Core WARP/MASQUE transport selection (reverse routes force MASQUE over H2 per 8VPN)
        when (effectiveProtocol) {
            AetherProtocol.MASQUE -> {
                args.add("--masque")
                if (isReverseRoute) {
                    args.add("--h2")
                } else if (!hasExplicitCarrierArg) {
                    args.add(if (useH2) "--h2" else "--h3")
                }
            }
            AetherProtocol.WIREGUARD -> args.add("--wg")
            AetherProtocol.WARP_IN_MASQUE -> {
                args.add("--gool")
                if (!hasExplicitCarrierArg) args.add(if (useH2) "--h2" else "--h3")
            }
            AetherProtocol.WARP_IN_WARP -> {
                args.add("--gool")
                args.add("--gool-classic")
            }
            AetherProtocol.MASQUE_IN_MASQUE -> {
                args.add("--mim")
                if (!hasExplicitCarrierArg) args.add(if (useH2) "--h2" else "--h3")
            }
        }

        val ipMode = when {
            profile.ipv4Enabled && profile.ipv6Enabled -> MasqueIpVersion.DUAL
            !profile.ipv4Enabled && profile.ipv6Enabled -> MasqueIpVersion.V6
            else -> MasqueIpVersion.V4
        }

        if (supportsMasqueSni(routeChain, effectiveProtocol)) {
            args.addAll(
                buildMasqueSniArgs(
                    profileSni = profile.masqueSni,
                    profileList = profile.masqueSniList,
                    extraArgs = extraArgs
                )
            )
        }

        args.addAll(
            buildExitArgs(
                profile = profile,
                routeChain = routeChain,
                effectiveProtocol = effectiveProtocol,
                useH2 = useH2,
                ipMode = ipMode,
                nativeDir = nativeDir,
                extraArgs = sanitizedExtraArgs
            )
        )

        if (profile.tlsFragment && !extraArgs.contains("--fragment")) {
            args.add("--fragment")
        }

        // Only emit --noize when user explicitly chose a non-AUTO obfuscation profile (matching 8VPN).
        val noizeFlag: String? = when (profile.obfuscation) {
            ObfuscationProfile.AUTO -> null
            ObfuscationProfile.NONE -> "off"
            ObfuscationProfile.QUIC_TLS_CAMO -> "light"
            ObfuscationProfile.WIREGUARD_NOISE -> "balanced"
            ObfuscationProfile.AGGRESSIVE_DPI -> "gfw"
            ObfuscationProfile.FIREWALL -> "firewall"
            ObfuscationProfile.AGGRESSIVE -> "aggressive"
        }
        if (noizeFlag != null) {
            args.addAll(listOf("--noize", noizeFlag))
        }

        val explicitEndpoint = endpointOverride?.trim()?.takeIf { it.isNotBlank() } ?: profile.customEndpoint.trim()
        if (explicitEndpoint.isNotBlank()) {
            when (effectiveProtocol) {
                AetherProtocol.WIREGUARD -> args.addAll(listOf("--wg-peer", explicitEndpoint))
                AetherProtocol.WARP_IN_WARP -> args.addAll(listOf("--wiw-outer", explicitEndpoint))
                AetherProtocol.MASQUE_IN_MASQUE -> args.addAll(listOf("--mim-outer", explicitEndpoint))
                AetherProtocol.MASQUE -> {
                    args.addAll(listOf("--peer", explicitEndpoint))
                    if (useH2) args.addAll(listOf("--h2-peer", explicitEndpoint))
                }
                AetherProtocol.WARP_IN_MASQUE -> args.addAll(listOf("--peer", explicitEndpoint))
            }
        } else {
            val useQuickReconnect = forceQuickReconnect ?: (!useFreshScan && settings.preferLastGoodGateway)
            if (useQuickReconnect) {
                args.add("--quick-reconnect")
            } else {
                args.add("--no-quick-reconnect")
            }
        }

        val scanFlag = when ((scanLevelOverride ?: profile.scanLevel).coerceIn(1, 3)) {
            1 -> "--turbo"
            3 -> "--thorough"
            else -> "--balanced"
        }
        args.add(scanFlag)

        when {
            profile.ipv4Enabled && profile.ipv6Enabled -> args.add("--dual")
            !profile.ipv4Enabled && profile.ipv6Enabled -> args.add("-6")
            else -> args.add("-4")
        }

        if (profile.dnsMode == DnsMode.PLAIN) {
            val dnsIps = listOf(profile.customDnsPrimary.trim(), profile.customDnsSecondary.trim())
                .filter { it.isNotBlank() && InputValidators.isValidIp(it) }
                .distinct()
            if (dnsIps.isNotEmpty()) {
                args.addAll(listOf("--dns", dnsIps.joinToString(",")))
            }
        }

        appendUpstream(args, profile)

        val skipGeoDirectForChain = GeoRulePolicy.shouldSkipGeoDirectForChain(routeChain, settings)
        val effectiveExtraDirect = if (skipGeoDirectForChain || settings.disableAllGeoDirectRules) {
            emptyList()
        } else {
            extraCompiledDirectRules
        }
        val directCsv = formatRoutingRulesCsv(
            rawRules = profile.directRules,
            extraCompiledRules = effectiveExtraDirect,
            excludedRules = settings.excludedGeoRules,
            safeDefaultsOnly = skipGeoDirectForChain
        )
        if (directCsv.isNotEmpty()) {
            args.addAll(listOf("--route-direct", directCsv))
        }
        val blockCsv = formatRoutingRulesCsv(
            rawRules = profile.blockRules,
            extraCompiledRules = extraCompiledBlockRules,
            excludedRules = settings.excludedGeoRules
        )
        if (blockCsv.isNotEmpty()) {
            args.addAll(listOf("--route-block", blockCsv))
        }

        args.addAll(sanitizedExtraArgs)
        return args
    }

    private fun appendUpstream(args: MutableList<String>, profile: VpnProfile) {
        val upstream = profile.upstreamProxyUri.trim()
        if (upstream.isNotBlank()) {
            args.addAll(listOf("--upstream", upstream))
        }
    }

    fun resolvePsiphonRegion(profile: VpnProfile): String? {
        val unified = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        if (unified.matches(Regex("^[A-Za-z]{2}$")) && ExitCountryCatalog.isCountrySupported(unified)) {
            return unified.uppercase(Locale.US)
        }
        return null
    }

    private fun appendPsiphonArgs(
        args: MutableList<String>,
        nativeDir: File,
        workDir: File,
        profile: VpnProfile,
        bindOverride: String?,
        httpBind: String?,
        extraArgs: List<String>,
        nonVpnDnsServers: List<String>,
        psiphonSlot: Int
    ) {
        val psiphonBin = File(nativeDir, "libpsiphon.so").absolutePath
        val dirName = if (psiphonSlot <= 0) "psiphon_state" else "psiphon_state-$psiphonSlot"
        cleanStalePsiphonDirs(workDir, keepName = dirName)
        val psiphonDir = File(workDir, dirName).apply { mkdirs() }.absolutePath
        args.addAll(listOf("--psiphon-bin", psiphonBin))
        args.addAll(listOf("--psiphon-dir", psiphonDir))
        if (bindOverride != null) {
            args.addAll(listOf("--psiphon-bind", bindOverride))
        }
        if (httpBind != null) {
            args.addAll(listOf("--psiphon-http", httpBind))
        }
        args.addAll(listOf("--psiphon-mode", "auto"))
        val resolvedRegion = resolvePsiphonRegion(profile)
        if (resolvedRegion != null &&
            extraArgs.none { it == "--psiphon-region" || it.startsWith("--psiphon-region=") }
        ) {
            args.addAll(listOf("--psiphon-region", resolvedRegion))
        }
        if (extraArgs.none { it == "--psiphon-config" || it.startsWith("--psiphon-config=") }) {
            writePsiphonDnsConfig(workDir, profile, nonVpnDnsServers)?.let { cfg ->
                args.addAll(listOf("--psiphon-config", cfg.absolutePath))
            }
        }
    }

    private fun cleanStalePsiphonDirs(workDir: File, keepName: String) {
        runCatching {
            workDir.listFiles()?.forEach { f ->
                if (f.isDirectory && (f.name == "psiphon_state" || f.name.startsWith("psiphon_state-")) && f.name != keepName) {
                    f.deleteRecursively()
                }
            }
        }
    }

    /**
     * Psiphon (Go) has no /etc/resolv.conf on Android and defaults to 127.0.0.1:53 (connection refused).
     * Provide the real non-VPN DNS servers + public fallbacks via `--psiphon-config`.
     */
    internal fun writePsiphonDnsConfig(
        workDir: File,
        profile: VpnProfile,
        nonVpnDnsServers: List<String>
    ): File? = runCatching {
        val servers = LinkedHashSet<String>()
        nonVpnDnsServers
            .map { it.trim() }
            .filter { InputValidators.isValidIpv4(it) }
            .forEach { servers.add(it) }
        listOf(profile.customDnsPrimary, profile.customDnsSecondary)
            .map { it.trim().removeSuffix(":53") }
            .filter { InputValidators.isValidIpv4(it) }
            .forEach { servers.add(it) }
        listOf("1.1.1.1", "8.8.8.8", "9.9.9.9", "1.0.0.1", "8.8.4.4").forEach { servers.add(it) }

        val valid = servers
            .filter { it != "0.0.0.0" && !it.startsWith("127.") }
            .take(8)
        workDir.mkdirs()
        val f = File(workDir, "psiphon-config.json")
        val jsonBody = "{\"DNSResolverAlternateServers\":[" + valid.joinToString(",") { "\"$it\"" } + "]}\n"
        f.writeText(jsonBody)
        f
    }.getOrNull()

    private fun appendTorArgs(
        args: MutableList<String>,
        nativeDir: File,
        workDir: File,
        profile: VpnProfile,
        bindOverride: String?,
        httpBind: String?
    ) {
        val lyrebirdBin = File(nativeDir, "liblyrebird.so").absolutePath
        val torDir = File(workDir, "tor_state").apply { mkdirs() }.absolutePath
        args.addAll(listOf("--tor-dir", torDir))
        if (bindOverride != null) {
            args.addAll(listOf("--tor-bind", bindOverride))
        }
        if (httpBind != null) {
            args.addAll(listOf("--tor-http", httpBind))
        }
        listOf("obfs4", "webtunnel", "snowflake", "meek_lite").forEach { ptProto ->
            args.addAll(listOf("--tor-pt", "$ptProto=$lyrebirdBin"))
        }
        if (profile.torUseBridges) {
            val validBridges = profile.torBridges
                .filter { InputValidators.validateTorBridgeLine(it).isValid }
                .map { it.trim().removePrefix("Bridge ").removePrefix("bridge ").trim() }
            if (validBridges.isNotEmpty()) {
                val bridgeFile = File(workDir, "tor-bridges.txt")
                bridgeFile.writeText(validBridges.joinToString("\n") + "\n")
                args.addAll(listOf("--tor-bridge-file", bridgeFile.absolutePath))
            } else {
                args.add("--tor-bridges")
            }
        }
    }

    data class CsvRuleCount(
        val applied: Int,
        val total: Int,
        val clipped: Boolean
    )

    internal fun measureRoutingRulesCsv(
        rawRules: String,
        extraCompiledRules: List<String> = emptyList(),
        maxCsvChars: Int = 96_000,
        excludedRules: Set<String> = emptySet(),
        safeDefaultsOnly: Boolean = false
    ): CsvRuleCount {
        val combined = collectRoutingRulesForCsv(
            rawRules = rawRules,
            extraCompiledRules = extraCompiledRules,
            excludedRules = excludedRules,
            safeDefaultsOnly = safeDefaultsOnly
        )
        if (combined.isEmpty()) return CsvRuleCount(applied = 0, total = 0, clipped = false)
        var len = 0
        var applied = 0
        for (rule in combined) {
            val needed = if (applied == 0) rule.length else rule.length + 1
            if (len + needed > maxCsvChars) {
                return CsvRuleCount(applied = applied, total = combined.size, clipped = true)
            }
            len += needed
            applied++
        }
        return CsvRuleCount(applied = applied, total = combined.size, clipped = false)
    }

    private fun collectRoutingRulesForCsv(
        rawRules: String,
        extraCompiledRules: List<String>,
        excludedRules: Set<String>,
        safeDefaultsOnly: Boolean
    ): LinkedHashSet<String> {
        val combined = LinkedHashSet<String>()
        if (safeDefaultsOnly) {
            GeoRulePolicy.BUILTIN_SAFE_DIRECT_RULES.forEach { safe ->
                if (!GeoRulePolicy.isRuleExcluded(safe, excludedRules)) {
                    combined.add(safe)
                }
            }
        } else {
            val parsed = RoutingRuleParser.parse(rawRules)
            parsed.validRules.forEach { rule ->
                val token = when (rule.kind) {
                    RuleKind.IP_CIDR, RuleKind.DOMAIN, RuleKind.DOMAIN_SUFFIX -> rule.rawLine
                    RuleKind.PORT -> "port:${rule.value}"
                    RuleKind.GEOIP, RuleKind.GEOSITE -> if (rule.value == "private") "private" else null
                }
                if (token != null && !GeoRulePolicy.isRuleExcluded(token, excludedRules)) {
                    combined.add(token)
                }
            }
            extraCompiledRules.forEach { entry ->
                val clean = entry.trim()
                if (clean.isNotEmpty() && !clean.contains(',') && !GeoRulePolicy.isRuleExcluded(clean, excludedRules)) {
                    combined.add(clean)
                }
            }
        }
        return combined
    }

    internal fun formatRoutingRulesCsv(
        rawRules: String,
        extraCompiledRules: List<String> = emptyList(),
        maxCsvChars: Int = 96_000,
        excludedRules: Set<String> = emptySet(),
        safeDefaultsOnly: Boolean = false
    ): String {
        val combined = collectRoutingRulesForCsv(
            rawRules = rawRules,
            extraCompiledRules = extraCompiledRules,
            excludedRules = excludedRules,
            safeDefaultsOnly = safeDefaultsOnly
        )
        if (combined.isEmpty()) return ""
        val sb = StringBuilder()
        for (rule in combined) {
            val needed = if (sb.isEmpty()) rule.length else rule.length + 1
            if (sb.length + needed > maxCsvChars) break
            if (sb.isNotEmpty()) sb.append(',')
            sb.append(rule)
        }
        return sb.toString()
    }

    override fun isReadinessLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("socks5 server listening on") ||
            lower.contains("socks5 listening") ||
            lower.contains("tunnel ready") ||
            lower.contains("tunnel validated")
    }

    fun isValidationProgressLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("passed handshake + data-plane") ||
            lower.contains("validating wireguard tunnel") ||
            lower.contains("validating data-plane") ||
            lower.contains("connect-ip status: 200")
    }

    fun isFailFastLine(line: String): Boolean = failFastReason(line) != null

    fun failFastReason(line: String): String? {
        val lower = line.lowercase()
        return when {
            lower.contains("connect-ip status: 400") -> "connect-ip_400"
            lower.contains("tunnel failed before validation") -> "failed_before_validation"
            else -> null
        }
    }

    fun isPsiphonReadinessLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("psiphon is ready") ||
            lower.contains("socks proxy listening")
    }

    fun isPsiphonDatastoreError(line: String): Boolean {
        return line.contains("tryDatastoreOpenDB", ignoreCase = true) ||
            line.contains("openDataStore", ignoreCase = true)
    }

    fun isTorReadinessLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("tor is ready") ||
            lower.contains("bootstrapped 100%")
    }

    fun isSingleFlowResetLine(line: String): Boolean {
        val lower = line.lowercase()
        if (lower.contains("tunnel considered dead") || lower.contains("no valid data from peer")) {
            return false
        }
        return lower.contains("software caused connection abort") ||
            lower.contains("econnaborted") ||
            lower.contains("connection aborted") ||
            lower.contains("connection reset by peer") ||
            lower.contains("econnreset") ||
            lower.contains("broken pipe") ||
            lower.contains("unexpected eof")
    }

    fun isFatalTunnelLine(line: String): Boolean {
        if (isSingleFlowResetLine(line)) return false
        val lower = line.lowercase()
        return lower.contains("tunnel considered dead") ||
            lower.contains("no valid data from peer") ||
            lower.contains("fatal:") ||
            lower.contains("panic:")
    }

    fun isFastWatchdogSignal(line: String): Boolean {
        if (isSingleFlowResetLine(line)) return false
        val lower = line.lowercase()
        return lower.contains("keepalive timeout") ||
            lower.contains("no ping response") ||
            lower.contains("data-plane validation timed out") ||
            lower.contains("no longer responds; rescanning")
    }

    fun isMasqueTunnelEndedLine(line: String): Boolean =
        line.contains("masque tunnel ended", ignoreCase = true)

    fun isCoreSelfReconnectLine(line: String): Boolean =
        line.contains("moved to this line", ignoreCase = true) ||
            line.contains("socks5 server listening", ignoreCase = true)

    fun isNoUsableMasqueGatewayLine(line: String): Boolean =
        line.contains("no usable masque gateway found", ignoreCase = true)

    fun isExitCountryMismatchLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("exit country mismatch") ||
            (lower.contains("exit-loc") && (lower.contains("mismatch") || lower.contains("did not match") || lower.contains("failed") || lower.contains("rejected") || lower.contains("refused"))) ||
            (lower.contains("exit country") && (lower.contains("mismatch") || lower.contains("did not match"))) ||
            (lower.contains("exit_loc") && (lower.contains("mismatch") || lower.contains("did not match")))
    }

    /**
     * Deletes Aether 2.5.0 sibling cache files (e.g., lastconn / chosen SNI files written
     * beside `aether.toml`) while keeping core identity config (`aether.toml`) and other engines intact.
     */
    fun clearAetherStateCacheFiles(workDir: File) {
        runCatching {
            if (!workDir.exists() || !workDir.isDirectory) return
            workDir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val lower = f.name.lowercase()
                val isAetherCacheSibling = lower != "aether.toml" && (
                    lower.startsWith("aether.toml.") ||
                        lower == "lastconn" ||
                        lower.startsWith("lastconn") ||
                        lower.endsWith(".lastconn") ||
                        lower.contains("last_sni") ||
                        lower.contains("last-sni") ||
                        lower.contains("masque_sni") ||
                        lower.contains("sni_cache")
                    )
                if (isAetherCacheSibling) {
                    f.delete()
                }
            }
        }
    }

    enum class ExitLogSource {
        PSIPHON_TUNNEL,
        GOOL,
        WIREGUARD,
        MASQUE,
        FIREFOX
    }

    private val AETHER_PSIPHON_EXIT_REGEX = Regex(
        """psiphon\s+through\s+(?:the\s+)?tunnel\s+exit\s*:\s*.*?\b([A-Z]{2})\s+via\s+[A-Z0-9]{2,5}\b""",
        RegexOption.IGNORE_CASE
    )
    private val AETHER_GOOL_EXIT_REGEX = Regex(
        """gool\s+exit\s*:\s*.*?\b([A-Z]{2})\s+via\s+[A-Z0-9]{2,5}\b""",
        RegexOption.IGNORE_CASE
    )
    private val AETHER_WG_EXIT_REGEX = Regex(
        """wireguard\s+exit\s*:\s*.*?\b([A-Z]{2})\s+via\s+[A-Z0-9]{2,5}\b""",
        RegexOption.IGNORE_CASE
    )
    private val AETHER_MASQUE_EXIT_REGEX = Regex(
        """masque\s+exit\s*:\s*.*?\b([A-Z]{2})\s+via\s+[A-Z0-9]{2,5}\b""",
        RegexOption.IGNORE_CASE
    )
    private val FX_PLACE_EXIT_REGEX = Regex("""place\s*=\s*"([A-Z]{2})(?:[,\s"]|$)""", RegexOption.IGNORE_CASE)

    fun extractExitCountryWithSource(line: String): Pair<ExitLogSource, String>? {
        AETHER_PSIPHON_EXIT_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
            return ExitLogSource.PSIPHON_TUNNEL to it.uppercase(Locale.US)
        }
        AETHER_GOOL_EXIT_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
            return ExitLogSource.GOOL to it.uppercase(Locale.US)
        }
        AETHER_WG_EXIT_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
            return ExitLogSource.WIREGUARD to it.uppercase(Locale.US)
        }
        AETHER_MASQUE_EXIT_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
            return ExitLogSource.MASQUE to it.uppercase(Locale.US)
        }
        FX_PLACE_EXIT_REGEX.find(line)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
            return ExitLogSource.FIREFOX to it.uppercase(Locale.US)
        }
        return null
    }

    override fun extractEndpoint(line: String): String? {
        val lower = line.lowercase()
        val hasMarker = lower.contains("selected masque gateway") ||
            lower.contains("selected wireguard endpoint") ||
            lower.contains("using cloudflare edge") ||
            lower.contains("using saved endpoint") ||
            lower.contains("endpoint=") ||
            lower.contains("connected to ")
        if (!hasMarker) return null
        return IPV4_ENDPOINT_REGEX.find(line)?.groupValues?.getOrNull(1)
            ?: IPV6_ENDPOINT_REGEX.find(line)?.groupValues?.getOrNull(1)
    }

    override fun extractExitCountry(line: String): String? =
        extractExitCountryWithSource(line)?.second
}

/**
 * hev-socks5-tunnel JNI adapter (`app/libs/hev-socks5-tunnel.aar` -> `libhev-socks5-tunnel.so`).
 */
object HevCoreAdapter {
    const val JNI_CLASS_NAME = "hev.htproxy.TProxyService"
}
