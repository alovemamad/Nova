package app.novavpn.core.tun

import app.novavpn.data.log.LogRepository
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import java.util.Locale

/**
 * D4: Single authoritative per-route timeout budget table shared by
 * [LastGoodConnectionPolicy], [TunnelStartOrchestrator], and DiagnosticsPlaybook.
 *
 * Also centralizes C1 (soft `reuse_last_good` handoff progress extension),
 * C2 (`TRANSIENT_EXIT_READ` classification), and D3 (plain-language staged progress).
 */
object RouteTimeoutBudgets {
    /** Plain H3 when direct QUIC probe reports dead/closed. */
    const val PLAIN_H3_QUIC_DEAD_MS = 10_000L

    /** H3 + handshake-via initial budget. */
    const val H3_VIA_INITIAL_MS = 30_000L

    /** H3 + handshake-via extended soft budget when handoff progress is observed (C1). */
    const val H3_VIA_EXTENDED_MS = 50_000L

    /** H2 direct budget. */
    const val H2_MS = 20_000L

    /** H2 + Psiphon budget. */
    const val H2_PSIPHON_MS = 40_000L

    /** WireGuard budget. */
    const val WIREGUARD_MS = 10_000L

    /** Firefox fallback budget. */
    const val FIREFOX_MS = 10_000L

    /** Soft total cap across an automatic connect cycle. */
    const val TOTAL_AUTO_CAP_MS = 60_000L

    /** Dynamic remedy verification base budget without exit country (~35s). */
    const val REMEDY_VERIFY_NO_COUNTRY_MS = 35_000L

    /** Dynamic remedy verification base budget with exit country (~60s). */
    const val REMEDY_VERIFY_COUNTRY_MS = 60_000L

    /** Hard ceiling after one handoff progress extension (~90s). */
    const val REMEDY_VERIFY_MAX_EXTENDED_MS = 90_000L

    /** Separate real-HTTPS TrafficCheck timeout run after connect (~8s). */
    const val REMEDY_TRAFFIC_VERIFY_MS = 8_000L

    /** Max retry count allowed for a transient exit-location read failure (C2). */
    const val MAX_TRANSIENT_EXIT_READ_RETRIES = 1

    const val STAGE_PSIPHON_UP = "psiphon_up"
    const val STAGE_QUIC_HANDSHAKE_HELPER = "quic_handshake_helper"
    const val STAGE_CONNECT_IP_200 = "connect_ip_200"

    const val REASON_TRANSIENT_EXIT_READ = "TRANSIENT_EXIT_READ"

    enum class ConnectStage(val labelFa: String, val labelEn: String) {
        CHECK_NETWORK("بررسی شبکه", "Checking network"),
        FIND_ROUTE("پیدا کردن مسیر", "Finding route"),
        HANDSHAKE("دست‌دادن", "Handshaking"),
        VERIFY_TRAFFIC("تایید ترافیک", "Verifying traffic")
    }

    /** Returns the centralized per-route timeout budget in milliseconds. */
    fun budgetMsFor(
        route: RouteChain,
        protocol: AetherProtocol,
        masqueOverH2: Boolean,
        hasHandshakeVia: Boolean,
        quicDead: Boolean = false
    ): Long = when {
        RouteChain.isFirefoxRoute(route) -> FIREFOX_MS
        route == RouteChain.PSIPHON_ONLY || route == RouteChain.PSIPHON_REVERSE -> H2_PSIPHON_MS
        protocol == AetherProtocol.WIREGUARD || protocol == AetherProtocol.WARP_IN_WARP -> WIREGUARD_MS
        route == RouteChain.AETHER_PSIPHON -> H2_PSIPHON_MS
        !masqueOverH2 && hasHandshakeVia -> H3_VIA_INITIAL_MS
        !masqueOverH2 && quicDead -> PLAIN_H3_QUIC_DEAD_MS
        !masqueOverH2 -> H3_VIA_INITIAL_MS
        else -> H2_MS
    }

    /**
     * B1: Returns dynamic connect timeout budget for temporary remedy verification:
     * ~35s without country, ~60s with a requested exit country.
     */
    fun remedyVerifyBudgetMs(
        hasCountry: Boolean,
        route: RouteChain = RouteChain.AETHER,
        protocol: AetherProtocol = AetherProtocol.MASQUE,
        masqueOverH2: Boolean = false,
        hasHandshakeVia: Boolean = false
    ): Long {
        val base = if (hasCountry) REMEDY_VERIFY_COUNTRY_MS else REMEDY_VERIFY_NO_COUNTRY_MS
        return maxOf(base, budgetMsFor(route, protocol, masqueOverH2, hasHandshakeVia))
    }

    /**
     * C1: Detects core log lines indicating active handoff progress so `reuse_last_good`
     * can extend its soft budget once from 30s to 50s instead of prematurely aborting.
     */
    fun detectHandoffProgressStage(line: String): String? {
        val lower = line.lowercase(Locale.US)
        return when {
            lower.contains("connect-ip status: 200") -> STAGE_CONNECT_IP_200
            lower.contains("quic handshake done through the helper") -> STAGE_QUIC_HANDSHAKE_HELPER
            lower.contains("psiphon") && lower.contains("is up") -> STAGE_PSIPHON_UP
            else -> null
        }
    }

    /**
     * C1: Computes the new soft budget when handoff progress is observed.
     * Extends at most once and never exceeds [H3_VIA_EXTENDED_MS].
     */
    fun extendBudgetIfEligible(
        currentBudgetMs: Long,
        alreadyExtended: Boolean,
        progressStage: String,
        logTag: String = "TunnelStart"
    ): Pair<Long, Boolean> {
        if (alreadyExtended || progressStage.isBlank() || currentBudgetMs >= H3_VIA_EXTENDED_MS) {
            return currentBudgetMs to alreadyExtended
        }
        val extended = H3_VIA_EXTENDED_MS
        LogRepository.i(
            logTag,
            "Budget extended reason=handoff_progress stage=$progressStage newBudgetMs=$extended"
        )
        return extended to true
    }

    /**
     * B1: Extends a temporary remedy verification budget ONCE up to [REMEDY_VERIFY_MAX_EXTENDED_MS]
     * (90s) when a fresh handoff/tunnel progress stage is observed in logs.
     */
    fun extendRemedyBudgetIfEligible(
        currentBudgetMs: Long,
        extendedCount: Int,
        progressStage: String,
        logTag: String = "AntiFilter"
    ): Pair<Long, Int> {
        if (extendedCount > 0 || progressStage.isBlank() || currentBudgetMs >= REMEDY_VERIFY_MAX_EXTENDED_MS) {
            return currentBudgetMs to extendedCount
        }
        val nextBudget = REMEDY_VERIFY_MAX_EXTENDED_MS
        val nextCount = extendedCount + 1
        LogRepository.i(
            logTag,
            "Remedy budget extended reason=handoff_progress stage=$progressStage newBudgetMs=$nextBudget extended=$nextCount"
        )
        return nextBudget to nextCount
    }

    /** B3: Structured RemedyVerify diagnostic log line. */
    fun formatRemedyVerifyLog(
        cause: String,
        remedy: String,
        budgetMs: Long,
        extended: Int,
        failedAt: String,
        elapsedMs: Long
    ): String = "RemedyVerify cause=$cause remedy=$remedy budgetMs=$budgetMs extended=$extended failedAt=$failedAt elapsedMs=${elapsedMs.coerceAtLeast(0L)}"

    /**
     * C2: Classifies "the exit location could not be read" as a transient error
     * that must NOT create a mark, record a full failure, or discard last_good.
     */
    fun isTransientExitReadError(reason: String?): Boolean {
        if (reason.isNullOrBlank()) return false
        return reason.contains("exit location could not be read", ignoreCase = true)
    }

    /**
     * D3: Plain-language staged progress string with optional ETA from median of last 5 successes.
     * Intentionally avoids H3/SNI/Psiphon jargon for regular users.
     */
    fun formatStageMessageFa(stage: ConnectStage, etaMs: Long? = null): String {
        val etaSuffix = etaMs?.takeIf { it > 0L }?.let {
            val sec = ((it + 500L) / 1000L).coerceAtLeast(1L)
            " (حدود ${sec}s)"
        }.orEmpty()
        return "${stage.labelFa}$etaSuffix"
    }

    /**
     * D3: Plain-language message when moving to a fallback attempt — no technical jargon.
     */
    fun formatRetryMessageFa(attemptNumber: Int): String = when {
        attemptNumber <= 1 -> "بررسی شبکه"
        attemptNumber == 2 -> "مسیر دوم را امتحان می‌کنم"
        else -> "مسیر دیگری را امتحان می‌کنم"
    }
}
