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
import java.io.File

interface CoreAdapter {
    val id: String
    val requiredBinaryNames: List<String>
    fun isReadinessLine(line: String): Boolean
    fun extractEndpoint(line: String): String? = null
}

/**
 * Verified CLI contract for CluvexStudio/Aether v2.4.0 (`libaether.so`), aligned with 8VPN:
 * - `--config <path>` identity config path inside writable app files dir
 * - `--bind <host:port>` SOCKS5 listen address (no auth; loopback by default)
 * - `--http-proxy <host:port>` optional HTTP CONNECT listen address
 * - `--masque` | `--wg` | `--gool` | `--gool --gool-classic` | `--mim`
 * - `--h3` (QUIC/HTTP3) or `--h2` (HTTP/2 over TCP) + `--fragment` (TLS ClientHello fragmentation)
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

    const val DEFAULT_DISPLAY_VERSION = "Aether 2.4.8"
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
                    extraArgs = extraArgs,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
                appendUpstream(args, profile)
                args.addAll(extraArgs)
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
                args.addAll(extraArgs)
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
                    extraArgs = extraArgs,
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
                    extraArgs = extraArgs,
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
        val hasExplicitCarrierArg = extraArgs.any { it == "--h2" || it == "--h3" }
        val useH2 = if (isReverseRoute) true else (profile.masqueOverH2 || extraArgs.contains("--h2"))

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

        val cleanMasqueSni = profile.masqueSni.trim()
        val cleanMasqueSniList = InputValidators.normalizeMasqueSniList(profile.masqueSniList)
        val hasExplicitSniArg = extraArgs.any { it == "--masque-sni" || it.startsWith("--masque-sni=") }
        val hasExplicitSniListArg = extraArgs.any { it == "--masque-sni-list" || it.startsWith("--masque-sni-list=") }
        if (supportsMasqueSni(routeChain, effectiveProtocol)) {
            val isAutoSni = cleanMasqueSni.isEmpty() || cleanMasqueSni.equals("auto", ignoreCase = true)
            if (!isAutoSni && !hasExplicitSniArg) {
                val flagValue = if (cleanMasqueSni.equals("base", ignoreCase = true)) "base" else cleanMasqueSni
                args.addAll(listOf("--masque-sni", flagValue))
            }
            if (isAutoSni && cleanMasqueSniList.isNotEmpty() && !hasExplicitSniListArg) {
                args.addAll(listOf("--masque-sni-list", cleanMasqueSniList))
            }
        }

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

        args.addAll(extraArgs)
        return args
    }

    private fun appendUpstream(args: MutableList<String>, profile: VpnProfile) {
        val upstream = profile.upstreamProxyUri.trim()
        if (upstream.isNotBlank()) {
            args.addAll(listOf("--upstream", upstream))
        }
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
        val region = profile.psiphonRegion.trim()
        if (region.isNotBlank() && !region.equals("AUTO", ignoreCase = true)) {
            args.addAll(listOf("--psiphon-region", region))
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

    fun isFatalTunnelLine(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("tunnel considered dead") ||
            lower.contains("no valid data from peer") ||
            lower.contains("fatal:") ||
            lower.contains("panic:")
    }

    fun isFastWatchdogSignal(line: String): Boolean {
        val lower = line.lowercase()
        return lower.contains("keepalive timeout") ||
            lower.contains("no ping response") ||
            lower.contains("data-plane validation timed out") ||
            lower.contains("no longer responds; rescanning")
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
        return IPV4_ENDPOINT_REGEX.find(line)?.groupValues?.get(1)
            ?: IPV6_ENDPOINT_REGEX.find(line)?.groupValues?.get(1)
    }
}

/**
 * hev-socks5-tunnel JNI adapter (`app/libs/hev-socks5-tunnel.aar` -> `libhev-socks5-tunnel.so`).
 */
object HevCoreAdapter {
    const val JNI_CLASS_NAME = "hev.htproxy.TProxyService"
}
