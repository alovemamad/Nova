package app.novavpn.core.antifilter

import kotlinx.serialization.Serializable

/**
 * Root causes classified by the X1 anti-filtering engine from real probe evidence.
 */
@Serializable
enum class AntiFilterCause {
    H3_BLOCKED,
    GATEWAY_FILTERED,
    SNI_THROTTLED,
    TCP443_CF_BLOCKED,
    DNS_POISONED,
    DOH_BLOCKED,
    MTU_BLACK_HOLE,
    IPV6_BROKEN,
    IPV6_ONLY_WORKS,
    WIREGUARD_DEAD,
    H3_DATAPLANE_BLOCKED
}

/**
 * Actionable temporary remedies that [RemedyApplier] can apply and roll back.
 */
@Serializable
enum class RemedyKind {
    SWITCH_H2_PSIPHON,
    SWITCH_GATEWAY,
    SWITCH_SNI,
    FALLBACK_ROUTE,
    USE_IN_TUNNEL_DNS,
    SET_MTU,
    DISABLE_IPV6,
    PREFER_H2_V6,
    SKIP_WIREGUARD,
    ENABLE_HANDSHAKE_VIA
}

/**
 * Per-SNI rejection reasons emitted by the SNI scan phase (X1.1b).
 */
@Serializable
enum class SniRejectReason {
    TLS_FAIL,
    NO_TRACE,
    THROTTLED,
    TIMEOUT
}

/**
 * Progress phases emitted by [AntiFilterScanner] and consumed by Settings UI.
 */
@Serializable
enum class AntiFilterStage {
    IDLE,
    GATEWAY_RACE,
    SNI_SCAN,
    H3_CHECK,
    DNS_CHECK,
    REACHABILITY,
    MTU_PROBE,
    DIAGNOSING,
    APPLYING_REMEDY,
    COMPLETE,
    CANCELLED
}

/**
 * Scope key separating learned remedies by operator, active data SIM, and transport.
 */
@Serializable
data class AntiFilterScopeKey(
    val operatorKey: String,
    val simId: String,
    val transport: String
) {
    fun storageKey(): String =
        "${operatorKey.trim().lowercase().ifBlank { "unknown" }}|${simId.trim().ifBlank { "none" }}|${transport.trim().lowercase().ifBlank { "unknown" }}"

    companion object {
        fun from(operatorKey: String, simSubId: Int?, transport: String): AntiFilterScopeKey =
            AntiFilterScopeKey(
                operatorKey = operatorKey.trim().lowercase().ifBlank { "unknown" },
                simId = simSubId?.toString() ?: "none",
                transport = transport.trim().lowercase().ifBlank { "unknown" }
            )
    }
}

@Serializable
data class GatewayProbeEntry(
    val host: String,
    val port: Int,
    val rttMs: Long,
    val isIpv6: Boolean = host.contains(':'),
    val probeSni: String = ""
) {
    val endpoint: String
        get() = if (isIpv6) "[$host]:$port" else "$host:$port"
}

@Serializable
data class SniScanEntry(
    val sni: String,
    val gateway: String,
    val ok: Boolean,
    val connected: Boolean = false,
    val isCloudflare: Boolean = false,
    val colo: String? = null,
    val negotiatedProtocol: String? = null,
    val rttMs: Long? = null,
    val uploadKbps: Double = 0.0,
    val uploadedBytes: Int = 0,
    val rejectReason: SniRejectReason? = null,
    val error: String? = null
) {
    /** True when TLS reached Cloudflare/origin but H2 upload fell below threshold. */
    val isThrottled: Boolean
        get() = connected && !ok && rejectReason == SniRejectReason.THROTTLED
}

@Serializable
data class DnsScanSummary(
    val poisoned: Boolean = false,
    val poisonedDetail: String? = null,
    val dohReachable: Boolean = false,
    val dotReachable: Boolean = false,
    val directUdpDnsOk: Boolean = false,
    val inTunnelDnsWorks: Boolean? = null
)

@Serializable
data class ReachabilityEntry(
    val serviceId: String,
    val host: String,
    val reachable: Boolean,
    val viaTunnel: Boolean,
    val rttMs: Long? = null,
    val statusCode: Int? = null,
    val error: String? = null
)

@Serializable
data class AntiFilterScanResult(
    val scope: AntiFilterScopeKey,
    val scannedAtMs: Long,
    val durationMs: Long,
    val viaTunnel: Boolean,
    val gateways: List<GatewayProbeEntry> = emptyList(),
    val sniResults: List<SniScanEntry> = emptyList(),
    val quicReachable: Boolean? = null,
    val h3StunOpenerOk: Boolean? = null,
    val dns: DnsScanSummary = DnsScanSummary(),
    val reachability: List<ReachabilityEntry> = emptyList(),
    val probedMtu: Int? = null,
    val ipv4Works: Boolean = true,
    val ipv6Working: Boolean = false,
    val h2V6Works: Boolean = false,
    val tcp443CfBlocked: Boolean = false,
    val cancelled: Boolean = false,
    val notes: List<String> = emptyList()
) {
    val bestGateway: GatewayProbeEntry?
        get() = gateways.minByOrNull { it.rttMs }

    val bestSni: SniScanEntry?
        get() = sniResults.filter { it.ok }.maxByOrNull { it.uploadKbps }

    val throttledSnis: List<SniScanEntry>
        get() = sniResults.filter { it.isThrottled }

    val blockedServices: List<ReachabilityEntry>
        get() = reachability.filter { !it.reachable }
}

@Serializable
data class Remedy(
    val kind: RemedyKind,
    val cause: AntiFilterCause,
    val params: Map<String, String> = emptyMap(),
    val evidence: String,
    val confidence: Double,
    val ttlMs: Long = DEFAULT_TTL_MS
) {
    companion object {
        const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1000L
        const val H3_BLOCK_TTL_MS = 6L * 60L * 60L * 1000L
    }
}

@Serializable
data class AntiFilterProgress(
    val stage: AntiFilterStage,
    val completed: Int = 0,
    val total: Int = 0,
    val detail: String = "",
    val partialResult: AntiFilterScanResult? = null
)

@Serializable
data class AntiFilterStoredEntry(
    val scopeKey: String,
    val remedy: Remedy,
    val worked: Boolean,
    val lastOkMs: Long,
    val updatedAtMs: Long,
    val expiresAtMs: Long,
    val successCount: Int = 0,
    val failCount: Int = 0,
    val routeConfigKey: String = ""
)

@Serializable
data class AntiFilterAttemptLog(
    val cause: AntiFilterCause,
    val remedy: RemedyKind,
    val result: String,
    val durationMs: Long,
    val detail: String = ""
)

@Serializable
data class RemedyRunSummary(
    val appliedRemedy: Remedy? = null,
    val succeeded: Boolean = false,
    val rolledBack: Boolean = false,
    val cancelled: Boolean = false,
    val totalDurationMs: Long = 0L,
    val attempts: List<AntiFilterAttemptLog> = emptyList(),
    val verifyLatencyMs: Int? = null
)
