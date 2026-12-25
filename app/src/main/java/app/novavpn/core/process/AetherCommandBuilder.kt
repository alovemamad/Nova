package app.novavpn.core.process

import app.novavpn.core.SessionProxyAuth
import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.AppSettings
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnMode
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators
import app.novavpn.domain.validation.ValidationResult
import java.io.File

enum class ReadinessStrategy {
    AETHER,
    PSIPHON_ONLY,
    AETHER_PSIPHON_CHAIN,
    TOR,
    FIREFOX
}

data class LaunchStage(
    val adapter: CoreAdapter,
    val args: List<String>,
    val preflightBinaries: List<File>,
    val envVars: Map<String, String> = emptyMap(),
    val readinessTimeoutMs: Long = AetherCommandBuilder.AETHER_READINESS_TIMEOUT_MS,
    val readinessStrategy: ReadinessStrategy = ReadinessStrategy.AETHER,
    val readinessMatcher: ((String) -> Boolean)? = null
)

data class BuiltLaunchPlan(
    val effectiveRoute: RouteChain,
    val stages: List<LaunchStage>,
    val finalSocksPort: Int,
    val finalHttpPort: Int?,
    val internalChainPort: Int? = null,
    val sessionAuth: SessionProxyAuth?,
    val generatedConfigFiles: List<File>,
    val workDir: File? = null,
    val externalHevConfigPath: String? = null,
    val externalHevMtu: Int = 1500,
    val firefoxDirectApps: List<String> = emptyList()
) {
    val aetherArgs: List<String>? get() = stages.firstOrNull { it.adapter == AetherCoreAdapter }?.args
}

object AetherCommandBuilder {

    /** 8VPN readiness budgets per route family. */
    const val AETHER_READINESS_TIMEOUT_MS = 300_000L
    const val PSIPHON_READINESS_TIMEOUT_MS = 420_000L
    const val TOR_READINESS_TIMEOUT_MS = 720_000L
    const val FIREFOX_READINESS_TIMEOUT_MS = 150_000L
    const val PSIPHON_WAIT_FALLBACK_MS = 20_000L
    const val H2_MCI_READINESS_TIMEOUT_MS = 15_000L
    const val EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS = 20_000L

    private val ENV_TOKEN_REGEX = Regex("""^[A-Z][A-Z0-9_]*=.*""")

    fun readinessTimeoutForRoute(route: RouteChain): Long = when (route) {
        RouteChain.AETHER, RouteChain.SMART_AUTO -> AETHER_READINESS_TIMEOUT_MS
        RouteChain.PSIPHON_ONLY, RouteChain.AETHER_PSIPHON, RouteChain.PSIPHON_REVERSE -> PSIPHON_READINESS_TIMEOUT_MS
        RouteChain.TOR_ONLY, RouteChain.AETHER_TOR, RouteChain.TOR_REVERSE -> TOR_READINESS_TIMEOUT_MS
        RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX -> FIREFOX_READINESS_TIMEOUT_MS
    }

    fun usesH3ExitCountryHelper(route: RouteChain, profile: VpnProfile): Boolean {
        if (route == RouteChain.PSIPHON_ONLY ||
            route == RouteChain.TOR_ONLY ||
            route == RouteChain.PSIPHON_REVERSE ||
            route == RouteChain.TOR_REVERSE ||
            route == RouteChain.FIREFOX ||
            route == RouteChain.AETHER_FIREFOX
        ) {
            return false
        }
        val supportsH3 = profile.aetherProtocol == AetherProtocol.MASQUE ||
            profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
            profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
        val ipv6Only = !profile.ipv4Enabled && profile.ipv6Enabled
        val cleanExit = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        return supportsH3 && !profile.masqueOverH2 && !ipv6Only && cleanExit.isNotEmpty()
    }

    fun effectiveReadinessTimeoutMs(
        route: RouteChain,
        profile: VpnProfile,
        readinessTimeoutOverrideMs: Long? = null
    ): Long {
        val base = readinessTimeoutOverrideMs ?: readinessTimeoutForRoute(route)
        val extra = if (usesH3ExitCountryHelper(route, profile)) EXIT_COUNTRY_PSIPHON_EXTRA_WAIT_MS else 0L
        return base + extra
    }

    fun checkTunMtuCompatibility(
        tunMtu: Int,
        aetherMtuOverride: Int?,
        usesMasque: Boolean
    ): String? {
        if (aetherMtuOverride != null && tunMtu > aetherMtuOverride) {
            return "TUN MTU ($tunMtu) exceeds AETHER_MASQUE_MTU ($aetherMtuOverride); fragmentation likely"
        }
        if (usesMasque && tunMtu > 1360) {
            return "TUN MTU ($tunMtu) may exceed QUIC/MASQUE overhead ceiling (recommended <= 1280)"
        }
        return null
    }

    fun build(
        nativeDir: File,
        workDir: File,
        profile: VpnProfile,
        settings: AppSettings,
        resolvedRoute: RouteChain,
        useFreshScan: Boolean,
        sessionAuth: SessionProxyAuth? = null,
        nonVpnDnsServers: List<String> = emptyList(),
        psiphonSlot: Int = 0,
        extraCompiledDirectRules: List<String> = emptyList(),
        extraCompiledBlockRules: List<String> = emptyList(),
        forceQuickReconnect: Boolean? = null,
        endpointOverride: String? = null,
        scanLevelOverride: Int? = null,
        readinessTimeoutOverrideMs: Long? = null,
        socksPortOverride: Int? = null,
        httpPortOverride: Int? = null,
        internalChainPortOverride: Int? = null,
        workDirOverride: File? = null,
        validateSecsOverride: Int? = null
    ): Result<BuiltLaunchPlan> = runCatching {
        val effectiveWorkDir = (workDirOverride ?: workDir).apply { mkdirs() }
        val socksPort = socksPortOverride ?: settings.localSocksPort
        require(InputValidators.validatePort(socksPort).isValid) { "Invalid local SOCKS5 port: $socksPort" }

        val httpPort = if (settings.vpnMode == VpnMode.PROXY_ONLY) {
            httpPortOverride ?: settings.localHttpPort
        } else {
            null
        }
        if (httpPort != null) {
            require(InputValidators.validatePort(httpPort).isValid) { "Invalid local HTTP port: $httpPort" }
            require(httpPort != socksPort) { "SOCKS5 and HTTP ports must be distinct" }
        }

        val sniCheck = InputValidators.validateMasqueSni(profile.masqueSni, allowEmpty = true)
        require(sniCheck.isValid) { (sniCheck as? ValidationResult.Invalid)?.reason ?: "Invalid MASQUE SNI" }

        val effectiveCustomEndpoint = endpointOverride?.trim()?.takeIf { it.isNotBlank() } ?: profile.customEndpoint
        if (effectiveCustomEndpoint.isNotBlank()) {
            val check = InputValidators.validateEndpoint(effectiveCustomEndpoint, allowEmpty = false)
            require(check.isValid) { (check as? ValidationResult.Invalid)?.reason ?: "Invalid endpoint" }
        }

        if (profile.upstreamProxyUri.isNotBlank()) {
            val check = InputValidators.validateUpstreamProxy(profile.upstreamProxyUri)
            require(check.isValid) { (check as? ValidationResult.Invalid)?.reason ?: "Invalid upstream proxy" }
        }

        val parsedExtra = InputValidators.parseAndValidateExtraArgs(profile.extraCoreArgs).getOrThrow()
        val extraCliArgs = parsedExtra.filterNot { ENV_TOKEN_REGEX.matches(it) }
        val extraEnvVars = parsedExtra
            .filter { ENV_TOKEN_REGEX.matches(it) }
            .associate { it.substringBefore('=') to it.substringAfter('=') }

        val bindHost = if (settings.shareProxyOnLan) "0.0.0.0" else "127.0.0.1"
        val defaultInternalPort = if (socksPort + 20 <= 65535) socksPort + 20 else socksPort - 20
        val aetherInternalPort = internalChainPortOverride ?: defaultInternalPort
        require(InputValidators.validatePort(aetherInternalPort).isValid) { "Invalid internal chain port: $aetherInternalPort" }
        require(aetherInternalPort != socksPort && aetherInternalPort != httpPort) {
            "Internal chain port must be distinct from SOCKS5 and HTTP ports"
        }
        val mtuValue = profile.mtu.coerceIn(576, 1500)
        val validateSecsValue = (validateSecsOverride ?: profile.validateSecs).coerceIn(2, 30)

        val aetherBin = File(nativeDir, "libaether.so")
        val psiphonBin = File(nativeDir, "libpsiphon.so")
        val lyrebirdBin = File(nativeDir, "liblyrebird.so")

        val baseEnv = buildMap {
            put("AETHER_LOG_LEVEL", "info")
            put("AETHER_TOR_PT", "obfs4=${lyrebirdBin.absolutePath};webtunnel=${lyrebirdBin.absolutePath}")
            putAll(extraEnvVars)
        }
        // Only emit MTU / VALIDATE_SECS env vars when the user changed them from 8VPN defaults.
        val aetherEnv = buildMap {
            putAll(baseEnv)
            if (mtuValue != VpnProfile.DEFAULT_MTU && !extraEnvVars.containsKey("AETHER_MASQUE_MTU")) {
                put("AETHER_MASQUE_MTU", mtuValue.toString())
            }
            if (validateSecsValue != VpnProfile.DEFAULT_VALIDATE_SECS) {
                if (!extraEnvVars.containsKey("AETHER_MASQUE_VALIDATE_SECS")) {
                    put("AETHER_MASQUE_VALIDATE_SECS", validateSecsValue.toString())
                }
                if (!extraEnvVars.containsKey("AETHER_WG_VALIDATE_SECS")) {
                    put("AETHER_WG_VALIDATE_SECS", validateSecsValue.toString())
                }
            }
        }
        val usesMasqueProtocol = profile.aetherProtocol == AetherProtocol.MASQUE ||
            profile.aetherProtocol == AetherProtocol.WARP_IN_MASQUE ||
            profile.aetherProtocol == AetherProtocol.MASQUE_IN_MASQUE
        val isH3Attempt = usesMasqueProtocol && !profile.masqueOverH2
        val effectiveProfile = if (isH3Attempt && profile.opener.isBlank()) {
            val globalOpener = InputValidators.normalizeOpener(settings.h3Opener)
            if (globalOpener.isNotEmpty()) profile.copy(opener = globalOpener) else profile
        } else {
            profile
        }
        val aetherMtuOverride = extraEnvVars["AETHER_MASQUE_MTU"]?.toIntOrNull()
        if (isH3Attempt && settings.vpnMode == VpnMode.VPN) {
            checkTunMtuCompatibility(mtuValue, aetherMtuOverride, usesMasqueProtocol)?.let { mtuWarn ->
                LogRepository.d("CoreProcess", "MTU compatibility (pre-finalization): $mtuWarn")
            }
        }

        val cleanExitCountry = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        val hasTwoLetterExitCountry = cleanExitCountry.matches(Regex("^[A-Za-z]{2}$"))
        val effectiveRoute = if ((resolvedRoute == RouteChain.AETHER || resolvedRoute == RouteChain.SMART_AUTO) &&
            usesMasqueProtocol &&
            profile.masqueOverH2 &&
            hasTwoLetterExitCountry
        ) {
            LogRepository.i(
                "ExitCountry",
                "Upgrading ${resolvedRoute.name}/H2 with exitCountry=$cleanExitCountry to AETHER_PSIPHON"
            )
            RouteChain.AETHER_PSIPHON
        } else {
            resolvedRoute
        }

        val defaultTimeoutMs = effectiveReadinessTimeoutMs(
            route = effectiveRoute,
            profile = profile,
            readinessTimeoutOverrideMs = readinessTimeoutOverrideMs
        )
        val usesInternalPort = effectiveRoute == RouteChain.AETHER_PSIPHON ||
            effectiveRoute == RouteChain.PSIPHON_REVERSE ||
            effectiveRoute == RouteChain.AETHER_TOR ||
            effectiveRoute == RouteChain.TOR_REVERSE

        val stage: LaunchStage = when (effectiveRoute) {
            RouteChain.AETHER, RouteChain.SMART_AUTO -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "$bindHost:$socksPort",
                    httpBindAddress = httpPort?.let { "$bindHost:$it" },
                    profile = effectiveProfile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = effectiveRoute,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot,
                    extraCompiledDirectRules = extraCompiledDirectRules,
                    extraCompiledBlockRules = extraCompiledBlockRules,
                    forceQuickReconnect = forceQuickReconnect,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin),
                    envVars = aetherEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.AETHER,
                    readinessMatcher = AetherCoreAdapter::isReadinessLine
                )
            }

            RouteChain.PSIPHON_ONLY -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "$bindHost:$socksPort",
                    httpBindAddress = httpPort?.let { "$bindHost:$it" },
                    profile = profile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.PSIPHON_ONLY,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, psiphonBin),
                    envVars = baseEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.PSIPHON_ONLY,
                    readinessMatcher = AetherCoreAdapter::isPsiphonReadinessLine
                )
            }

            RouteChain.AETHER_PSIPHON -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "127.0.0.1:$aetherInternalPort",
                    httpBindAddress = null,
                    profile = effectiveProfile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.AETHER_PSIPHON,
                    chainExitSocksBind = "$bindHost:$socksPort",
                    chainExitHttpBind = httpPort?.let { "$bindHost:$it" },
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot,
                    extraCompiledDirectRules = extraCompiledDirectRules,
                    extraCompiledBlockRules = extraCompiledBlockRules,
                    forceQuickReconnect = forceQuickReconnect,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, psiphonBin),
                    envVars = aetherEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.AETHER_PSIPHON_CHAIN,
                    readinessMatcher = AetherCoreAdapter::isPsiphonReadinessLine
                )
            }

            RouteChain.PSIPHON_REVERSE -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "$bindHost:$socksPort",
                    httpBindAddress = httpPort?.let { "$bindHost:$it" },
                    profile = effectiveProfile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.PSIPHON_REVERSE,
                    chainExitSocksBind = "127.0.0.1:$aetherInternalPort",
                    chainExitHttpBind = null,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot,
                    extraCompiledDirectRules = extraCompiledDirectRules,
                    extraCompiledBlockRules = extraCompiledBlockRules,
                    forceQuickReconnect = forceQuickReconnect,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, psiphonBin),
                    envVars = aetherEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.AETHER_PSIPHON_CHAIN,
                    readinessMatcher = AetherCoreAdapter::isPsiphonReadinessLine
                )
            }

            RouteChain.TOR_ONLY -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "$bindHost:$socksPort",
                    httpBindAddress = httpPort?.let { "$bindHost:$it" },
                    profile = profile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.TOR_ONLY,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, lyrebirdBin),
                    envVars = baseEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.TOR,
                    readinessMatcher = AetherCoreAdapter::isTorReadinessLine
                )
            }

            RouteChain.AETHER_TOR -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "127.0.0.1:$aetherInternalPort",
                    httpBindAddress = null,
                    profile = effectiveProfile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.AETHER_TOR,
                    chainExitSocksBind = "$bindHost:$socksPort",
                    chainExitHttpBind = httpPort?.let { "$bindHost:$it" },
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot,
                    extraCompiledDirectRules = extraCompiledDirectRules,
                    extraCompiledBlockRules = extraCompiledBlockRules,
                    forceQuickReconnect = forceQuickReconnect,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, lyrebirdBin),
                    envVars = aetherEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.TOR,
                    readinessMatcher = AetherCoreAdapter::isTorReadinessLine
                )
            }

            RouteChain.TOR_REVERSE -> {
                val args = AetherCoreAdapter.buildTunnelArgs(
                    nativeDir = nativeDir,
                    workDir = effectiveWorkDir,
                    socksBindAddress = "$bindHost:$socksPort",
                    httpBindAddress = httpPort?.let { "$bindHost:$it" },
                    profile = effectiveProfile,
                    settings = settings,
                    useFreshScan = useFreshScan,
                    extraArgs = extraCliArgs,
                    routeChain = RouteChain.TOR_REVERSE,
                    chainExitSocksBind = "127.0.0.1:$aetherInternalPort",
                    chainExitHttpBind = null,
                    nonVpnDnsServers = nonVpnDnsServers,
                    psiphonSlot = psiphonSlot,
                    extraCompiledDirectRules = extraCompiledDirectRules,
                    extraCompiledBlockRules = extraCompiledBlockRules,
                    forceQuickReconnect = forceQuickReconnect,
                    endpointOverride = endpointOverride,
                    scanLevelOverride = scanLevelOverride
                )
                LaunchStage(
                    adapter = AetherCoreAdapter,
                    args = args,
                    preflightBinaries = listOf(aetherBin, lyrebirdBin),
                    envVars = aetherEnv,
                    readinessTimeoutMs = defaultTimeoutMs,
                    readinessStrategy = ReadinessStrategy.TOR,
                    readinessMatcher = AetherCoreAdapter::isTorReadinessLine
                )
            }

            RouteChain.FIREFOX, RouteChain.AETHER_FIREFOX -> error("Firefox routes are handled directly by TunnelStartOrchestrator")
        }

        BuiltLaunchPlan(
            effectiveRoute = effectiveRoute,
            stages = listOf(stage),
            finalSocksPort = socksPort,
            finalHttpPort = httpPort,
            internalChainPort = if (usesInternalPort) aetherInternalPort else null,
            sessionAuth = sessionAuth,
            generatedConfigFiles = listOfNotNull(
                File(effectiveWorkDir, "psiphon-config.json").takeIf { it.exists() },
                File(effectiveWorkDir, "tor-bridges.txt").takeIf { it.exists() }
            ),
            workDir = effectiveWorkDir
        )
    }
}
