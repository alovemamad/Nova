package app.novavpn.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class VpnState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    PAUSED,
    RECONNECTING,
    RECOVERING,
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
    AETHER_TOR,
    PSIPHON_ONLY,
    TOR_ONLY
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
    LIGHT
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
    TINTED
}

@Serializable
enum class GlassWallpaper {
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
    val material: GlassMaterial = GlassMaterial.CLEAR,
    val wallpaper: GlassWallpaper = GlassWallpaper.LAGOON,
    val tint: GlassTint = GlassTint.TEAL,
    val connectControl: GlassConnectControl = GlassConnectControl.ZED_GLASS,
    val glassLists: Boolean = true,
    val shrinkTabBar: Boolean = true,
    val motionHighlights: Boolean = false,
    val reduceTransparency: Boolean = false,
    val homeSpeed: Boolean = true,
    val homeTimer: Boolean = true,
    val homeCard: Boolean = true
)

@Serializable
enum class EchMode {
    OFF,
    AUTO,
    GREASE
}

@Serializable
enum class ScanModeOverride {
    DEFAULT,
    STEALTH,
    IRONCLAD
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
    FRESH_SCAN
}

@Serializable
data class CarrierHint(
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false
)

@Serializable
data class VpnProfile(
    val id: String,
    val name: String,
    val routeChain: RouteChain = RouteChain.SMART_AUTO,
    val aetherProtocol: AetherProtocol = AetherProtocol.MASQUE,
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false,
    val customEndpoint: String = "",
    val scanLevel: Int = 2, // 1 = Fast, 2 = Balanced, 3 = Deep
    val validateSecs: Int = VpnProfile.DEFAULT_VALIDATE_SECS, // Aether data-plane probe wait; 5s rejected healthy but cold gateways
    val obfuscation: ObfuscationProfile = ObfuscationProfile.AUTO,
    val echMode: EchMode = EchMode.OFF,
    val masqueSni: String = "",
    val fragmentSizeRange: String = "",
    val scanMode: ScanModeOverride = ScanModeOverride.DEFAULT,
    val ipv4Enabled: Boolean = true,
    val ipv6Enabled: Boolean = false,
    val mtu: Int = 1280,
    val tcpBufferKb: Int = 64,
    val pingIntervalSec: Int = 15,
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
    val directRules: String = "10.0.0.0/8\n172.16.0.0/12\n192.168.0.0/16\n*.ir",
    val blockRules: String = "geosite:category-ads-all",
    val updatedAtEpochMs: Long = System.currentTimeMillis()
) {
    val isCountryIndependent: Boolean
        get() = !requiresCountry || id == PRESET_AETHER_ID

    companion object {
        const val DEFAULT_VALIDATE_SECS = 8
        /** Value shipped in v1.0.5 and persisted for existing users; migrated to [DEFAULT_VALIDATE_SECS]. */
        const val LEGACY_VALIDATE_SECS = 5
        const val PRESET_AETHER_ID = "preset-aether"
    }
}

@Serializable
data class AutoConnectSettings(
    val startOnBoot: Boolean = false,
    val onUntrustedWifi: Boolean = false,
    val trustedWifiSsids: List<String> = emptyList(),
    val onAppLaunchEnabled: Boolean = false,
    val triggerPackages: List<String> = emptyList()
)

@Serializable
data class NetworkCacheFailureState(
    val consecutiveFailures: Int = 0,
    val turboFirstUntilMs: Long = 0L,
    val adaptiveValidateSecs: Int = VpnProfile.DEFAULT_VALIDATE_SECS
)

@Serializable
enum class NetworkTransportKind {
    MOBILE,
    WIFI,
    ETHERNET,
    OTHER,
    OFFLINE
}

@Serializable
enum class NetworkFindingSeverity {
    OK,
    WARNING,
    PROBLEM
}

@Serializable
data class NetworkScanFinding(
    val id: String = "",
    val severity: NetworkFindingSeverity,
    val titleEn: String,
    val titleFa: String,
    val detailEn: String = "",
    val detailFa: String = "",
    val fixAction: DiagnosticFixAction = DiagnosticFixAction.NONE,
    val autoAppliedEn: String = "",
    val autoAppliedFa: String = ""
)

@Serializable
data class NetworkSettingDiff(
    val key: String,
    val labelEn: String,
    val labelFa: String,
    val beforeValue: String,
    val afterValue: String
)

@Serializable
data class NetworkTrialResultRecord(
    val name: String,
    val nameFa: String = "",
    val success: Boolean,
    val readyMs: Long = 0L,
    val rttMs: Long? = null,
    val throughputMbps: Float = 0f,
    val run1Mbps: Float? = null,
    val run2Mbps: Float? = null,
    val round: Int = 1,
    val routeChain: RouteChain? = null,
    val selectedGateway: String? = null,
    val errorMessage: String? = null,
    val aetherProtocol: AetherProtocol? = null,
    val obfuscation: ObfuscationProfile? = null,
    val masqueOverH2: Boolean? = null,
    val tlsFragment: Boolean? = null
)

@Serializable
data class NetworkTunedSettings(
    val dnsMode: DnsMode? = null,
    val customDnsPrimary: String? = null,
    val customDnsSecondary: String? = null,
    val masqueOverH2: Boolean? = null,
    val tlsFragment: Boolean? = null,
    val obfuscation: ObfuscationProfile? = null,
    val aetherProtocol: AetherProtocol? = null,
    val echMode: EchMode? = null,
    val masqueSni: String? = null,
    val fragmentSizeRange: String? = null,
    val scanMode: ScanModeOverride? = null,
    val routeChain: RouteChain? = null,
    val ipv6Enabled: Boolean? = null,
    val mtu: Int? = null,
    val validateSecs: Int? = null,
    val pingIntervalSec: Int? = null,
    val pingFailureLimit: Int? = null,
    val scanLevel: Int? = null,
    val winningGateway: String? = null
)

@Serializable
data class NetworkScanRecord(
    val fingerprintKey: String,
    val label: String,
    val labelFa: String = label,
    val transport: NetworkTransportKind = NetworkTransportKind.OTHER,
    val scannedAtEpochMs: Long,
    val publicIp: String? = null,
    val isp: String? = null,
    val asn: String? = null,
    val dnsHijackDetected: Boolean? = null,
    val bestDnsMethod: DnsMode? = null,
    val bestDnsPrimary: String? = null,
    val bestDnsSecondary: String? = null,
    val udp443Open: String = "unknown",
    val ipv6Healthy: Boolean? = null,
    val lossPercent: Float? = null,
    val jitterMs: Long? = null,
    val medianRttMs: Long? = null,
    val pathMtu: Int? = null,
    val edgeReachablePercent: Float? = null,
    val tlsResetCount: Int = 0,
    val tlsTamperDetected: Boolean = false,
    val trials: List<NetworkTrialResultRecord> = emptyList(),
    val chosenSettings: NetworkTunedSettings = NetworkTunedSettings(),
    val runnerUpSettings: NetworkTunedSettings? = null,
    val partial: Boolean = false,
    val settingDiffs: List<NetworkSettingDiff> = emptyList(),
    val findings: List<NetworkScanFinding> = emptyList(),
    val profileId: String = "",
    val scanAppVersion: String = "",
    val connectsOk: Int = 0,
    val connectsFail: Int = 0,
    val lastFailAtEpochMs: Long = 0L,
    val avgReadyMs: Long = 0L,
    val consecutiveFailures: Int = 0,
    val usingRunnerUp: Boolean = false,
    val rescanRecommendedReason: String = ""
) {
    fun isValidAt(nowMs: Long): Boolean =
        scannedAtEpochMs > 0L && nowMs >= scannedAtEpochMs && (nowMs - scannedAtEpochMs) <= VALIDITY_MS

    companion object {
        const val VALIDITY_DAYS = 14L
        const val VALIDITY_MS = VALIDITY_DAYS * 24L * 60L * 60L * 1000L
    }
}

@Serializable
data class AppSettings(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val onboardingCompleted: Boolean = false,
    val activeProfileId: String = DEFAULT_PROFILE_ID,
    val baseProfileId: String = DEFAULT_PROFILE_ID,
    val vpnMode: VpnMode = VpnMode.VPN,
    val tunEnginePreference: TunEnginePreference = TunEnginePreference.AUTO_SINGBOX_FALLBACK_HEV,
    val keepTunOnReconnect: Boolean = true,
    val splitTunnelMode: SplitTunnelMode = SplitTunnelMode.DISABLED,
    val splitTunnelPackages: Set<String> = emptySet(),
    val localSocksPort: Int = 24808,
    val localHttpPort: Int = 24809,
    val portsInitialized: Boolean = false,
    val shareProxyOnLan: Boolean = false,
    val preferLastGoodGateway: Boolean = true,
    val autoConnect: AutoConnectSettings = AutoConnectSettings(),
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val dynamicColor: Boolean = false,
    val language: AppLanguage = AppLanguage.SYSTEM,
    val digitMode: DigitMode = DigitMode.LOCALE,
    val glass: GlassPrefs = GlassPrefs(),
    val smartAutoScores: Map<String, List<SmartAutoRouteScore>> = emptyMap(),
    val lastSmartAutoDecisionReason: String = "",
    val expandedSettingsSections: Set<String> = setOf("connection"),
    val bestRoutePerNetwork: Map<String, RouteChain> = emptyMap(),
    val bestCarrierPerNetwork: Map<String, CarrierHint> = emptyMap(),
    val networkCacheFailureStates: Map<String, NetworkCacheFailureState> = emptyMap(),
    val networkProfiles: Map<String, NetworkScanRecord> = emptyMap(),
    val autoApplyNetworkProfile: Boolean = true,
    val autoQuickScanNewNetworks: Boolean = false,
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
    val tourCompleted: Boolean = false
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 12
        const val DEFAULT_PROFILE_ID = "default-smart-auto"
    }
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
    val throughputKbps: Int = 0,
    val consecutiveFailures: Int = 0,
    val demotedUntilMs: Long = 0L,
    val sampleCount: Int = 0
)

data class VpnRuntimeStatus(
    val state: VpnState = VpnState.DISCONNECTED,
    val activeProfileName: String = "Nova Smart",
    val activeRoute: RouteChain = RouteChain.AETHER,
    val activeProtocol: AetherProtocol = AetherProtocol.MASQUE,
    val activeTunEngine: TunEngineType = TunEngineType.NONE,
    val uptimeSeconds: Long = 0L,
    val pingMs: Int? = null,
    val downSpeedBps: Long = 0L,
    val upSpeedBps: Long = 0L,
    val sessionDownBytes: Long = 0L,
    val sessionUpBytes: Long = 0L,
    val exitIp: String? = null,
    val exitCountryCode: String? = null,
    val exitCity: String? = null,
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
    val waitingForNetwork: Boolean = false,
    val optimizingConnection: Boolean = false,
    val applyingChanges: Boolean = false,
    val autoHealDecisions: List<AutoHealDecision> = emptyList(),
    val lastClassifiedExitReason: String? = null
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
    val fixApplied: Boolean = false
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
    val uploadHost: String = ""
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

