package app.novavpn.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class VpnState {
    DISCONNECTED,
    CONNECTING,
    VALIDATING,
    CONNECTED,
    DEGRADED,
    PAUSED,
    RECONNECTING,
    RECOVERING,
    DISCONNECTING,
    ERROR
}

@Serializable
enum class VpnMode {
    VPN,
    PROXY_ONLY
}

@Serializable
enum class RouteChain {
    SMART_AUTO,
    AETHER,
    AETHER_PSIPHON,
    PSIPHON_REVERSE,
    AETHER_TOR,
    TOR_REVERSE,
    PSIPHON_ONLY,
    TOR_ONLY,
    FIREFOX,
    AETHER_FIREFOX;

    companion object {
        val SELECTABLE: List<RouteChain> = listOf(
            SMART_AUTO,
            AETHER,
            AETHER_PSIPHON,
            PSIPHON_REVERSE,
            AETHER_TOR,
            TOR_REVERSE,
            PSIPHON_ONLY,
            TOR_ONLY
        )

        fun isFirefoxRoute(route: RouteChain): Boolean =
            route == FIREFOX || route == AETHER_FIREFOX
    }
}

@Serializable
enum class AetherProtocol {
    MASQUE,
    WIREGUARD,
    WARP_IN_MASQUE,
    WARP_IN_WARP,
    MASQUE_IN_MASQUE
}

@Serializable
enum class ObfuscationProfile {
    AUTO,
    NONE,
    QUIC_TLS_CAMO,
    WIREGUARD_NOISE,
    AGGRESSIVE_DPI,
    FIREWALL,
    AGGRESSIVE
}

@Serializable
enum class TunEngineType {
    NONE,
    SING_BOX_LIBBOX,
    HEV_SOCKS5_TUNNEL
}

@Serializable
enum class TunEnginePreference {
    AUTO_SINGBOX_FALLBACK_HEV,
    SINGBOX_ONLY,
    HEV_SOCKS5_ONLY,
    HEV_SOCKS5_TCP_ONLY
}

@Serializable
enum class SplitTunnelMode {
    DISABLED,
    EXCLUDE,
    INCLUDE
}

@Serializable
enum class DnsMode {
    DOH,
    DOT,
    PLAIN
}

@Serializable
enum class AppThemeMode {
    SYSTEM,
    DARK,
    LIGHT,
    AMOLED
}

@Serializable
enum class AppLanguage {
    SYSTEM,
    EN,
    FA
}

@Serializable
enum class DigitMode {
    LOCALE,
    LATIN,
    PERSIAN
}

@Serializable
enum class AutoHealSensitivity {
    NORMAL,
    AGGRESSIVE,
    BATTERY_SAVER
}

@Serializable
enum class OperatorId {
    AUTO,
    MCI,
    IRANCELL,
    RIGHTEL,
    OTHER
}

enum class ReconnectRequirement {
    NONE,
    RESTART_TUN_ONLY,
    RESTART_CORE
}

@Serializable
data class AutoHealDecision(
    val timestampMs: Long,
    val reason: String,
    val stepTaken: String,
    val outcome: String,
    val latencyMs: Int? = null
)

@Serializable
enum class GlassMaterial {
    CLEAR,
    REGULAR,
    TINTED
}

@Serializable
enum class AdvancedGlassMode {
    AUTO,
    ON,
    OFF
}

@Serializable
enum class GlassWallpaper {
    BLACK,
    MIDNIGHT,
    EMERALD,
    VIOLET_NIGHT,
    CRIMSON,
    AURORA,
    SUNSET,
    OCEAN,
    MIST,
    LAGOON,
    DUSK,
    GRAPHITE,
    PLAIN
}

@Serializable
enum class GlassTint {
    TEAL,
    VIOLET,
    BLUE,
    CYAN,
    MINT,
    INDIGO,
    PURPLE,
    PINK,
    RED,
    ORANGE,
    GREEN,
    BROWN,
    GRAPHITE
}

@Serializable
enum class GlassConnectControl {
    ORB,
    ZED_GLASS,
    BUTTON,
    SWITCH,
    SLIDER
}

@Serializable
data class GlassPrefs(
    val material: GlassMaterial = GlassMaterial.REGULAR,
    val clarity: Float = 0.75f,
    val glassOutlines: Boolean = true,
    val fullLiquidGlass: Boolean = true,
    val animationSpeed: Float = 1.0f,
    val heroAnimations: Boolean = true,
    val performanceMode: Boolean = false,
    val alwaysBlur: Boolean = false,
    val useSystemFont: Boolean = false,
    val customFontPath: String = "",
    val customFontName: String = "",
    val interfaceScale: Float = 1.0f,
    val hideStatusBar: Boolean = false,
    val appIconId: String = "default",
    val matchAppIconColor: Boolean = false,
    val wallpaper: GlassWallpaper = GlassWallpaper.LAGOON,
    val wallpaperImage: String = "",
    val wallpaperSyncTheme: Boolean = true,
    val tint: GlassTint = GlassTint.BLUE,
    val connectControl: GlassConnectControl = GlassConnectControl.ZED_GLASS,
    val glassLists: Boolean = true,
    val shrinkTabBar: Boolean = true,
    val motionHighlights: Boolean = false,
    val reduceTransparency: Boolean = false,
    val advancedGlassMode: AdvancedGlassMode = AdvancedGlassMode.AUTO,
    val homeSpeed: Boolean = true,
    val homeTimer: Boolean = true,
    val homeCard: Boolean = true
) {
    val normalizedClarity: Float
        get() = clarity.coerceIn(0f, 1f)

    val effectiveMaterial: GlassMaterial
        get() = when {
            clarity >= 0.85f -> GlassMaterial.CLEAR
            clarity >= 0.50f -> GlassMaterial.REGULAR
            else -> GlassMaterial.TINTED
        }
}

@Serializable
enum class DropReason {
    NONE,
    USER_DISCONNECTED,
    CORE_EXITED,
    CONNECT_TIMEOUT,
    PING_TIMEOUT,
    NETWORK_LOST,
    NETWORK_SWITCHED,
    VPN_REVOKED,
    PORT_CONFLICT,
    TUN_START_FAILED,
    MISSING_BINARY,
    INVALID_CONFIG
}

@Serializable
enum class SuggestedFixAction {
    NONE,
    GRANT_VPN_PERMISSION,
    GRANT_NOTIFICATION_PERMISSION,
    OPEN_BATTERY_SETTINGS,
    OPEN_VPN_SETTINGS,
    RUN_DIAGNOSTICS,
    APPLY_SAFE_FIX,
    SWITCH_TO_HEV_TUN,
    RESET_PORTS,
    FRESH_SCAN,
    TRY_SMART_AUTO
}

@Serializable
data class CarrierHint(
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false
)

@Serializable
enum class MasqueIpVersion(val cliFlag: String, val logTag: String) {
    V4("-4", "4"),
    DUAL("--dual", "dual"),
    V6("-6", "6")
}

@Serializable
data class LearnedMasqueCombo(
    val sni: String,
    val masqueOverH2: Boolean,
    val ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
    val consecutiveFailures: Int = 0,
    val lastWorkedAtMs: Long = 0L,
    val unstableComboStats: Map<String, UnstableComboEntry> = emptyMap(),
    val usesPsiphon: Boolean = false,
    val h3BlockedUntilMs: Long = 0L,
    val plainH3BlockedUntilMs: Long = 0L,
    val h3ViaBlockedUntilMs: Long = 0L,
    val handshakeViaBlockedUntilMs: Long = 0L,
    val lastHandshakeVia: String = "",
    val lastH3SuccessAtMs: Long = 0L,
    val lastH3ViaSuccessAtMs: Long = 0L,
    val lastH3PlainFailAtMs: Long = 0L,
    val lastH3SimSubId: Int? = null,
    val lastH3Transport: String = "",
    val lastH3NetworkOperatorKey: String = ""
)

@Serializable
data class UnstableComboEntry(
    val recentDeadEventsMs: List<Long> = emptyList(),
    val unstableUntilMs: Long = 0L,
    val exitCountry: String = "",
    val carrier: String = "",
    val sni: String = ""
)

@Serializable
data class VpnProfile(
    val id: String = "",
    val name: String,
    val routeChain: RouteChain = RouteChain.SMART_AUTO,
    val aetherProtocol: AetherProtocol = AetherProtocol.MASQUE,
    val masqueOverH2: Boolean = true,
    val masqueSni: String = DEFAULT_MASQUE_SNI,
    val masqueSniList: String = "",
    val tlsFragment: Boolean = false,
    val customEndpoint: String = "",
    val scanLevel: Int = DEFAULT_SCAN_LEVEL, // 1 = Turbo, 2 = Balanced, 3 = Thorough
    val validateSecs: Int = VpnProfile.DEFAULT_VALIDATE_SECS, // Aether data-plane probe wait
    val obfuscation: ObfuscationProfile = ObfuscationProfile.AUTO,
    val ipv4Enabled: Boolean = true,
    val ipv6Enabled: Boolean = false,
    val mtu: Int = DEFAULT_MTU,
    val tcpBufferKb: Int = DEFAULT_TCP_BUFFER_KB,
    val pingIntervalSec: Int = DEFAULT_PING_INTERVAL_SEC,
    val pingFailureLimit: Int = 3,
    val extraCoreArgs: String = "",
    val psiphonRegion: String = "AUTO",
    val requiresCountry: Boolean = true,
    val torUseBridges: Boolean = false,
    val torBridges: List<String> = emptyList(),
    val dnsMode: DnsMode = DnsMode.DOH,
    val customDnsPrimary: String = "https://cloudflare-dns.com/dns-query",
    val customDnsSecondary: String = "1.1.1.1",
    val upstreamProxyUri: String = "",
    val exitCountry: String = "",
    @kotlinx.serialization.SerialName("exitCountryH3")
    val legacyExitCountryH3: String = "",
    val goolNat64: String = "",
    val opener: String = "",
    val directRules: String = "10.0.0.0/8\n172.16.0.0/12\n192.168.0.0/16\n*.ir",
    val blockRules: String = "geosite:category-ads-all",
    val firefoxFastRejectPorts: Boolean = true,
    val lastPingMs: Long? = null,
    val lastConnectMs: Long? = null,
    val lastExitCountry: String = "",
    val lastTestNetworkKey: String = "",
    val lastTestAtEpochMs: Long = 0L,
    val lastTestError: String = "",
    val updatedAtEpochMs: Long = System.currentTimeMillis()
) {
    val effectiveExitCountry: String
        get() = exitCountry.ifBlank { legacyExitCountryH3 }
    val isCountryIndependent: Boolean
        get() = !requiresCountry || id == PRESET_AETHER_ID

    companion object {
        const val CHATGPT_MASQUE_SNI = "chatgpt.com"
        const val DEFAULT_MASQUE_SNI = CHATGPT_MASQUE_SNI
        const val AUTO_MASQUE_SNI = "auto"
        const val BASE_MASQUE_SNI = "base"
        const val LEGACY_DEFAULT_SNI = "www.cloudflare.com"
        const val ALT_MASQUE_SNI = "consumer-masque.cloudflareclient.com"
        // unverified community reports, Dec 2026
        val DIAGNOSTIC_SNI_CANDIDATES = listOf(
            "chatgpt.com",
            "www.cloudflare.com",
            "discord.com",
            "spotify.com",
            "cloudflare.com",
            "cloudflareaccess.com",
            "one.one.one.one",
            "grok.com",
            "www.chatgpt.com",
            "www.google.com",
            "google.com",
            "www.microsoft.com",
            "www.apple.com",
            "chess.com",
            "www.chess.com",
            "www.speedtest.net",
            "www.discord.com",
            "www.amazon.com",
            "www.spotify.com",
            "www.netflix.com"
        )
        val DEFAULT_SNI_FALLBACK_LIST = DIAGNOSTIC_SNI_CANDIDATES
        const val DEFAULT_VALIDATE_SECS = 8
        /** Value shipped in v1.0.5 and persisted for existing users; migrated to [DEFAULT_VALIDATE_SECS]. */
        const val LEGACY_VALIDATE_SECS = 5
        const val DEFAULT_MTU = 1500
        const val LEGACY_MTU = 1280
        const val DEFAULT_TCP_BUFFER_KB = 256
        const val LEGACY_TCP_BUFFER_KB = 64
        const val DEFAULT_PING_INTERVAL_SEC = 5
        const val LEGACY_PING_INTERVAL_SEC = 15
        const val DEFAULT_SCAN_LEVEL = 1
        const val LEGACY_SCAN_LEVEL = 2
        const val PRESET_AETHER_ID = "preset-aether"
    }
}

@Serializable
data class AutoConnectSettings(
    val startOnBoot: Boolean = false,
    val onCellular: Boolean = false,
    val onWifi: Boolean = false,
    val onUntrustedWifi: Boolean = false,
    val trustedWifiSsids: List<String> = emptyList(),
    val onAppLaunchEnabled: Boolean = false,
    val triggerPackages: List<String> = emptyList(),
    val onAnyNetwork: Boolean = false
)

@Serializable
data class NetworkCacheFailureState(
    val consecutiveFailures: Int = 0,
    val turboFirstUntilMs: Long = 0L,
    val adaptiveValidateSecs: Int = VpnProfile.DEFAULT_VALIDATE_SECS
)

@Serializable
data class AppSettings(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val onboardingCompleted: Boolean = false,
    val activeProfileId: String = DEFAULT_PROFILE_ID,
    val vpnMode: VpnMode = VpnMode.VPN,
    val tunEnginePreference: TunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
    val keepTunOnReconnect: Boolean = true,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.DISABLED,
    val splitTunnelPackages: Set<String> = emptySet(),
    val localSocksPort: Int = 10808,
    val localHttpPort: Int = 10809,
    val portsInitialized: Boolean = false,
    val customPortsFixed: Boolean = true,
    val shareProxyOnLan: Boolean = false,
    val preferLastGoodGateway: Boolean = true,
    val freshAfterDrop: Boolean = true,
    val sniFallbackList: List<String> = VpnProfile.DEFAULT_SNI_FALLBACK_LIST,
    val learnedMasqueCombos: Map<String, LearnedMasqueCombo> = emptyMap(),
    val autoConnect: AutoConnectSettings = AutoConnectSettings(),
    val themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    val dynamicColor: Boolean = false,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val digitMode: DigitMode = DigitMode.LATIN,
    val glass: GlassPrefs = GlassPrefs(),
    val smartAutoScores: Map<String, List<SmartAutoRouteScore>> = emptyMap(),
    val lastSmartAutoDecisionReason: String = "",
    val expandedSettingsSections: Set<String> = setOf("connection"),
    val bestRoutePerNetwork: Map<String, RouteChain> = emptyMap(),
    val bestCarrierPerNetwork: Map<String, CarrierHint> = emptyMap(),
    val networkCacheFailureStates: Map<String, NetworkCacheFailureState> = emptyMap(),
    val lastKnownGoodEndpoint: String = "",
    val lastKnownGoodEndpointProtocol: AetherProtocol? = null,
    val lastKnownGoodEndpointNetworkKey: String = "",
    val lastKnownGoodEndpointSavedAtMs: Long = 0L,
    val lastSuccessfulNetworkKey: String = "",
    val lastConnectFailed: Boolean = false,
    val lastConnectError: String = "",
    val lastCoreReadyMs: Long = 0L,
    val lastAutoUpdateCheckMs: Long = 0L,
    val snoozedUpdateTag: String? = null,
    val snoozedUpdateUntilMs: Long = 0L,
    val tvBuildHintDismissed: Boolean = false,
    val wasVpnActiveBeforeKill: Boolean = false,
    val wasFirefoxActiveBeforeKill: Boolean = false,
    val excludedGeoRules: Set<String> = emptySet(),
    val disableAllGeoDirectRules: Boolean = false,
    val useFullIranDatDirectList: Boolean = true,
    val applyGeoDirectOnChainedRoutes: Boolean = true,
    val debugConnections: Boolean = false,
    val blockIpv6Leak: Boolean = false,
    val singBoxAutoMigrated: Boolean = false,
    val showSingBoxAutoNotice: Boolean = false,
    val pauseAutoStopMinutes: Int = 10,
    val autoHealEnabled: Boolean = true,
    val autoHealSensitivity: AutoHealSensitivity = AutoHealSensitivity.NORMAL,
    val manualOperatorOverride: OperatorId = OperatorId.AUTO,
    val tourCompleted: Boolean = false,
    val xiaomiBatteryConfirmed: Boolean = false,
    val firstRunPermissionsSheetDone: Boolean = false,
    val notificationDenialCount: Int = 0,
    val advancedMode: Boolean = false,
    val antiFilterAutoRun: Boolean = true,
    val h3Opener: String = "",
    val lastGoodConnections: Map<String, LastGoodConnection> = emptyMap(),
    val autoSelect: AutoSelectPrefs = AutoSelectPrefs(),
    val dnsResolverPoolPerNetwork: Map<String, CachedDnsPoolEntry> = emptyMap(),
    val customMtuPerNetwork: Map<String, Int> = emptyMap(),
    val lastSeenWhatsNewVersion: String = "",
    val homeExitMode: HomeExitMode = HomeExitMode.IR_FAST,
    val miuiKillerGuideDismissed: Boolean = false,
    val fixedSocksRelayEnabled: Boolean = false,
    val fixedSocksNoAuthLocal: Boolean = true,
    val fixedSocksUser: String = "",
    val fixedSocksPass: String = ""
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 16
        const val DEFAULT_PROFILE_ID = "default-smart-auto"
    }
}

@Serializable
data class AutoSelectPrefs(
    val enabled: Boolean = false,
    val groupMode: String = "ALL", // "ALL" or "SELECTED"
    val selectedProfileIds: Set<String> = emptySet(),
    val sweepIntervalMinutes: Int = 10, // 5, 10, or 30
    val switchMarginPercent: Int = 30, // 10..50
    val excludedCountries: Set<String> = emptySet()
)

@Serializable
data class CachedDnsPoolEntry(
    val resolvers: List<String> = emptyList(),
    val savedAtMs: Long = 0L
) {
    fun isFresh(nowMs: Long, ttlMs: Long = 24L * 60L * 60L * 1_000L): Boolean =
        resolvers.isNotEmpty() && savedAtMs > 0L && (nowMs - savedAtMs) in 0L..ttlMs
}

@Serializable
data class SmartAutoRouteScore(
    val route: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false,
    val lastSuccessMs: Long = 0L,
    val connectTimeMs: Long = 0L,
    val probeLatencyMs: Int = 0,
    val dnsLatencyMs: Int = 0,
    val throughputKbps: Int = 0,
    val consecutiveFailures: Int = 0,
    val errorCount: Int = 0,
    val totalSuccessCount: Int = 0,
    val stabilitySeconds: Long = 0L,
    val lastSwitchedAtMs: Long = 0L,
    val demotedUntilMs: Long = 0L,
    val sampleCount: Int = 0
)

@Serializable
data class LastGoodConnection(
    val route: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false,
    val sni: String = "",
    val handshakeVia: String = "",
    val exitCountry: String = "",
    val opener: String = "",
    val ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
    val gatewayEndpoint: String = "",
    val mtu: Int = VpnProfile.DEFAULT_MTU,
    val savedAtMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    val successCount: Int = 1,
    val consecutiveFailures: Int = 0,
    val cooldownUntilMs: Long = 0L
)

data class VpnRuntimeStatus(
    val state: VpnState = VpnState.DISCONNECTED,
    val activeProfileName: String = "Nova Smart",
    val activeRoute: RouteChain = RouteChain.AETHER,
    val activeProtocol: AetherProtocol = AetherProtocol.MASQUE,
    val activeSni: String? = null,
    val activeTunEngine: TunEngineType = TunEngineType.NONE,
    val uptimeSeconds: Long = 0L,
    val pingMs: Int? = null,
    val downSpeedBps: Long = 0L,
    val upSpeedBps: Long = 0L,
    val sessionDownBytes: Long = 0L,
    val sessionUpBytes: Long = 0L,
    val trafficStatsAvailable: Boolean = true,
    val trafficStatsSource: String = "",
    val exitIp: String? = null,
    val exitCountryCode: String? = null,
    val exitCity: String? = null,
    val exitCountryVerified: Boolean = false,
    val activeOperator: OperatorId = OperatorId.AUTO,
    val activeOperatorName: String = "",
    val tunnelValidationNote: String? = null,
    val lastDropReason: DropReason = DropReason.NONE,
    val errorMessage: String? = null,
    val suggestedFix: SuggestedFixAction = SuggestedFixAction.NONE,
    val reconnectAttempt: Int = 0,
    val smartProbeStatus: String? = null,
    val smartAutoDecisionReason: String? = null,
    val socksPort: Int = 24808,
    val httpPort: Int? = null,
    val lanShareActive: Boolean = false,
    val sessionProxyUser: String? = null,
    val sessionProxyPass: String? = null,
    val tunnelSocksHost: String = "127.0.0.1",
    val tunnelSocksPort: Int = 0,
    val tunnelSocksUsesAuth: Boolean = false,
    val fixedRelayActive: Boolean = false,
    val fixedRelayRequestedPort: Int = 0,
    val fixedRelayPort: Int = 0,
    val fixedRelayAuthRequired: Boolean = false,
    val fixedRelayUser: String? = null,
    val fixedRelayPass: String? = null,
    val fixedRelayPortFallbackUsed: Boolean = false,
    val waitingForNetwork: Boolean = false,
    val optimizingConnection: Boolean = false,
    val applyingChanges: Boolean = false,
    val autoHealDecisions: List<AutoHealDecision> = emptyList(),
    val lastClassifiedExitReason: String? = null,
    val isFirefoxSession: Boolean = false,
    val exitCountryEnforced: Boolean = false,
    val exitCountryNotice: String? = null,
    val exitCountryRequested: String? = null,
    val deadTunnelRepairing: Boolean = false,
    val unstableRouteNotice: String? = null,
    val unstableRouteNetworkOpKey: String? = null,
    val canRetryPreferredRoute: Boolean = false,
    val activeMasqueOverH2: Boolean? = null,
    val autoSwitchedCarrier: Boolean = false,
    val connectionExit: ConnectionExit? = null,
    val psiphonSlow: Boolean = false
)

@Serializable
enum class HomeExitMode {
    IR_FAST,
    COUNTRY_H3,
    COUNTRY_PSIPHON
}

@Serializable
data class ConnectionExit(
    val actualCountry: String = "",
    val requestedCountry: String = "",
    val verified: Boolean = false
)

@Serializable
data class DataUsageDay(
    val dayEpoch: Long, // epochDay
    val downloadBytes: Long,
    val uploadBytes: Long
)

@Serializable
data class SessionRecord(
    val id: String,
    val profileName: String,
    val routeChain: RouteChain,
    val startedAtMs: Long,
    val durationSec: Long,
    val downloadBytes: Long,
    val uploadBytes: Long,
    val exitCountryCode: String? = null,
    val dropReason: DropReason = DropReason.USER_DISCONNECTED,
    val tunEngine: TunEngineType = TunEngineType.NONE
)

data class EndpointLatencyResult(
    val label: String,
    val host: String,
    val latencyMs: Int?,
    val reachable: Boolean
)

enum class DiagnosticCheckStatus {
    OK,
    WARNING,
    FAIL,
    RUNNING
}

enum class DiagnosticGroup {
    CONNECTION,
    ROUTING_GEO,
    LEAKS_DNS,
    DEVICE,
    SPEED
}

enum class DiagnosticFixAction {
    NONE,
    APPLY_IRAN_DAT_PRESET,
    ENFORCE_IPV6_DROP,
    SWITCH_DNS_DOH,
    REQUEST_BATTERY_EXEMPT,
    REQUEST_NOTIFICATIONS,
    OPEN_VPN_SETTINGS,
    OPEN_DATE_SETTINGS,
    EXPLAIN_MISSING_BINARY,
    APPLY_PROBED_MTU,
    CLEAR_STALE_GATEWAY_RECONNECT,
    REPLACE_BLOCKED_SNI,
    MANUAL
}

enum class BufferbloatGrade {
    GOOD,
    MODERATE,
    BAD
}

enum class DiagnosticCheckId {
    ENVIRONMENT,
    CORE_HEALTH,
    MASQUE_SNI,
    ROUTING_GEO,
    EXIT_IP,
    DNS_LEAK,
    CAPTIVE_PORTAL,
    TIME_SYNC,
    IPV6_LEAK,
    DEVICE_VPN_PERMISSION,
    DEVICE_NOTIFICATIONS,
    DEVICE_BATTERY,
    DEVICE_ALWAYS_ON,
    LATENCY,
    MTU_PROBE,
    SPEED_TEST
}

data class DiagnosticCheckRow(
    val id: DiagnosticCheckId,
    val title: String,
    val status: DiagnosticCheckStatus,
    val summary: String,
    val explanation: String = "",
    val suggestedFix: String? = null,
    val durationMs: Long? = null,
    val details: String? = null,
    val group: DiagnosticGroup = DiagnosticGroup.CONNECTION,
    val fixAction: DiagnosticFixAction = DiagnosticFixAction.NONE,
    val fixValue: String? = null,
    val fixApplied: Boolean = false,
    val beforeSummary: String? = null,
    val afterSummary: String? = null,
    val fixTimestampMs: Long? = null,
    val fixEvidence: String? = null,
    val fixError: String? = null
)

data class SpeedTestResult(
    val downloadMbps: Double,
    val bytesDownloaded: Long,
    val durationMs: Long,
    val baselineLatencyMs: Int? = null,
    val loadedLatencyMs: Int? = null,
    val bufferbloatDeltaMs: Int? = null,
    val loadedLatencyP90Ms: Int? = null,
    val bufferbloatGrade: BufferbloatGrade? = null,
    val uploadMbps: Double = 0.0,
    val bytesUploaded: Long = 0L,
    val uploadDurationMs: Long = 0L,
    val uploadLoadedLatencyMs: Int? = null,
    val uploadLoadedLatencyP90Ms: Int? = null,
    val uploadBufferbloatDeltaMs: Int? = null,
    val uploadBufferbloatGrade: BufferbloatGrade? = null,
    val viaTunnel: Boolean = false,
    val errorMessage: String? = null,
    val downloadHost: String = "",
    val uploadHost: String = "",
    val route: String = "",
    val timestampMs: Long = 0L
)

data class DiagnosticReport(
    val running: Boolean = false,
    val exitIp: String? = null,
    val exitCountry: String? = null,
    val exitCity: String? = null,
    val dnsLeakSafe: Boolean? = null,
    val dnsSummary: String = "",
    val ipv6LeakSafe: Boolean? = null,
    val ipv6Summary: String = "",
    val latencies: List<EndpointLatencyResult> = emptyList(),
    val recommendedMtu: Int? = null,
    val mtuSummary: String = "",
    val timestampMs: Long = 0L,
    val safeFixAppliedNote: String? = null,
    val smartAutoWhy: String? = null,
    val checks: List<DiagnosticCheckRow> = emptyList(),
    val speedTestResult: SpeedTestResult? = null,
    val speedTestRunning: Boolean = false,
    val speedTestProgress: Float = 0f,
    val activeMtu: Int? = null,
    val activeMtuReason: String = "",
    val speedTestError: String? = null,
    val hasFailedChecks: Boolean = false,
    val cancelled: Boolean = false,
    val autoHealDecisions: List<AutoHealDecision> = emptyList(),
    val lastClassifiedExitReason: String? = null
)

data class UpdateInfo(
    val checking: Boolean = false,
    val installedVersion: String = "",
    val latestTag: String? = null,
    val releaseUrl: String? = null,
    val releaseNotes: String? = null,
    val updateAvailable: Boolean = false,
    val error: String? = null,
    val apkDownloadUrl: String? = null,
    val apkAssetName: String? = null,
    val apkSizeBytes: Long? = null,
    val expectedSha256: String? = null,
    val isAutoPrompt: Boolean = false,
    val downloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val downloadedApkPath: String? = null,
    val downloadError: String? = null,
    val needsInstallPermission: Boolean = false
)

data class InstalledAppInfo(
    val packageName: String,
    val label: String,
    val isSystem: Boolean
)

data class LogEntry(
    val timestampMs: Long,
    val level: LogLevel,
    val tag: String,
    val message: String
)

enum class LogLevel {
    DEBUG, INFO, WARN, ERROR
}

@Serializable
data class NovaBackupPayload(
    val version: Int = 1,
    val exportedAtMs: Long = System.currentTimeMillis(),
    val settings: AppSettings,
    val profiles: List<VpnProfile>
)

enum class CompiledRuleDirection {
    DIRECT,
    BLOCK
}

data class CompiledRuleEntry(
    val rule: String,
    val direction: CompiledRuleDirection,
    val sourceTag: String
)

data class TagCompilationStat(
    val tag: String,
    val direction: CompiledRuleDirection,
    val includedCount: Int,
    val totalAvailable: Int,
    val truncated: Boolean
)

enum class DomainRuleAction {
    DIRECT,
    BLOCK,
    PROXY
}

data class DomainRuleMatch(
    val action: DomainRuleAction,
    val matchedRule: String?,
    val sourceLabel: String
)

enum class DomainFetchErrorType {
    NONE,
    RESET,
    TIMEOUT,
    TLS_ERROR,
    HTTP_CODE,
    DNS_BLOCK_PAGE,
    NETWORK_ERROR
}

data class DomainFetchOutcome(
    val reachable: Boolean,
    val httpCode: Int? = null,
    val latencyMs: Long? = null,
    val errorType: DomainFetchErrorType = DomainFetchErrorType.NONE,
    val errorDetail: String? = null
)

data class DomainTestResult(
    val queryDomain: String,
    val ruleMatch: DomainRuleMatch,
    val systemResolvedIps: List<String> = emptyList(),
    val systemDnsIspBlocked: Boolean = false,
    val tunnelResolvedIps: List<String> = emptyList(),
    val tunnelDnsIspBlocked: Boolean = false,
    val tunnelFetch: DomainFetchOutcome? = null,
    val directFetch: DomainFetchOutcome? = null,
    val verdictWarning: Boolean = false,
    val verdictMessage: String = "",
    val canExcludeFromDirect: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

