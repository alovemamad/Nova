package app.novavpn.core.net.diag

import app.novavpn.core.net.H3MultiSampleReport
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.validation.InputValidators
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * D1 + D3: Lightweight in-memory history of recent connection attempts and compact
 * redacted diagnostics report builder (20–30 lines).
 *
 * Strictly redacts IPs, tokens, and private identity fields. Never stores raw Wi-Fi SSIDs.
 */
object DiagnosticReportBuilder {
    private const val MAX_ATTEMPTS = 10
    private const val MAX_SUCCESS_DURATIONS_PER_KEY = 5

    data class AttemptEntry(
        val networkKey: String,
        val route: String,
        val carrier: String,
        val durationMs: Long,
        val ok: Boolean,
        val failReason: String = "",
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val recentAttempts = ConcurrentLinkedDeque<AttemptEntry>()
    private val recentSuccessDurationsByKey = ConcurrentHashMap<String, ArrayDeque<Long>>()
    @Volatile
    private var latestProbeReport: H3MultiSampleReport? = null
    @Volatile
    private var lastSelectionEvidence: String = ""

    fun recordAttempt(
        networkKey: String,
        route: String,
        carrier: String,
        durationMs: Long,
        ok: Boolean,
        failReason: String = "",
        timestampMs: Long = System.currentTimeMillis()
    ) {
        val cleanReason = InputValidators.redactSensitiveForLog(sanitizeNoIp(failReason)).take(60)
        val entry = AttemptEntry(
            networkKey = networkKey.ifBlank { "unknown" },
            route = route.ifBlank { "UNKNOWN" },
            carrier = carrier.ifBlank { "unknown" },
            durationMs = durationMs.coerceAtLeast(0L),
            ok = ok,
            failReason = if (ok) "" else cleanReason,
            timestampMs = timestampMs
        )
        recentAttempts.addFirst(entry)
        while (recentAttempts.size > MAX_ATTEMPTS) {
            recentAttempts.pollLast()
        }
        if (ok && durationMs > 0L && networkKey.isNotBlank()) {
            synchronized(recentSuccessDurationsByKey) {
                val deque = recentSuccessDurationsByKey.getOrPut(networkKey) { ArrayDeque() }
                deque.addLast(durationMs)
                while (deque.size > MAX_SUCCESS_DURATIONS_PER_KEY) {
                    deque.removeFirst()
                }
            }
        }
    }

    fun recordProbeReport(report: H3MultiSampleReport?) {
        latestProbeReport = report
    }

    /** E5: Stores one-line redacted selection evidence for the copied diagnostics report. */
    fun recordSelectionEvidence(evidence: String) {
        lastSelectionEvidence = InputValidators.redactSensitiveForLog(sanitizeNoIp(evidence)).take(120)
    }

    /**
     * D3: Computes median connect ETA from the last 5 successful connections on [networkKey].
     */
    fun medianEtaMs(networkKey: String): Long? {
        if (networkKey.isBlank()) return null
        val samples = synchronized(recentSuccessDurationsByKey) {
            recentSuccessDurationsByKey[networkKey]?.toList().orEmpty()
        }
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
    }

    /**
     * D1: Builds a compact 20–30 line redacted report containing:
     * - Operator / network key (no raw SSID)
     * - Last 10 attempts (route, carrier, ms, result, fail cause)
     * - Active marks with source & expiry
     * - Latest H3 probe samples
     * - LastGood state (without gateway IP)
     * - App / core versions
     */
    fun buildCompactReport(
        operatorKey: String,
        lastGood: LastGoodConnection?,
        appVersion: String = "",
        aetherVersion: String = "",
        nowMs: Long = System.currentTimeMillis(),
        attemptsOverride: List<AttemptEntry>? = null,
        probeOverride: H3MultiSampleReport? = null,
        marksOverride: List<NetworkKnowledgeStore.KnowledgeMarkRecord>? = null,
        processKillSummary: String = ""
    ): String {
        val lines = mutableListOf<String>()
        lines += "[nova_report]"
        lines += "net=${operatorKey.ifBlank { "unknown" }}"
        lines += "versions=app:${appVersion.ifBlank { "?" }} aether:${aetherVersion.ifBlank { "?" }}"

        val lgLine = if (lastGood == null) {
            "last_good=none"
        } else {
            val ageMin = ((nowMs - lastGood.savedAtMs) / 60_000L).coerceAtLeast(0L)
            val carrier = if (lastGood.masqueOverH2) "h2" else "h3"
            val via = lastGood.handshakeVia.ifBlank { "none" }
            val cdLeftMin = if (lastGood.cooldownUntilMs > nowMs) {
                ((lastGood.cooldownUntilMs - nowMs) / 60_000L).coerceAtLeast(1L)
            } else {
                0L
            }
            "last_good=${lastGood.route.name}/$carrier via=$via age=${ageMin}m fails=${lastGood.consecutiveFailures} cd=${cdLeftMin}m"
        }
        lines += lgLine

        val probe = probeOverride ?: latestProbeReport
        lines += if (probe == null) {
            "probe_h3=none"
        } else {
            "probe_h3=${probe.okCount}/${probe.totalCount} state=${probe.state.name} h2_fb=${probe.h2FallbackCount} to=${probe.timeoutCount}"
        }

        val marks = marksOverride ?: NetworkKnowledgeStore.snapshotActiveMarks(nowMs = nowMs)
        if (marks.isEmpty()) {
            lines += "marks=none"
        } else {
            lines += "marks=${marks.size}"
            marks.take(4).forEach { m ->
                val remMin = ((m.expiresAtMs - nowMs) / 60_000L).coerceAtLeast(1L)
                lines += "  mark=${m.kind} key=${m.key} src=${m.source.name.lowercase()} exp=${remMin}m"
            }
        }

        if (processKillSummary.isNotBlank()) {
            lines += "process_kills=${processKillSummary.trim()}"
        }

        val ev = lastSelectionEvidence
        if (ev.isNotBlank()) {
            lines += "evidence=$ev"
        }

        val attempts = (attemptsOverride ?: recentAttempts.toList()).take(MAX_ATTEMPTS)
        lines += "attempts=${attempts.size}"
        attempts.forEach { a ->
            val st = if (a.ok) "ok" else "fail"
            val reasonPart = if (!a.ok && a.failReason.isNotBlank()) " reason=${a.failReason}" else ""
            lines += "  ${a.route}/${a.carrier} ${a.durationMs}ms $st$reasonPart"
        }

        return lines.take(30).joinToString("\n")
    }

    private val ipv4Regex = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?\b""")
    private val ipv6Regex = Regex("""\[?[0-9a-fA-F:]{3,}:[0-9a-fA-F:]*\]?(?::\d+)?""")

    internal fun sanitizeNoIp(raw: String): String =
        raw.replace(ipv4Regex, "<ip>")
            .replace(ipv6Regex) { match ->
                // Preserve short time stamps like 12:34 by requiring at least 2 colons
                if (match.value.count { it == ':' } >= 2) "<ip>" else match.value
            }

    internal fun clearForTests() {
        recentAttempts.clear()
        recentSuccessDurationsByKey.clear()
        latestProbeReport = null
        lastSelectionEvidence = ""
    }
}
