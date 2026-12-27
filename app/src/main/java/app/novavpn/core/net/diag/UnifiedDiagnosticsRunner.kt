package app.novavpn.core.net.diag

import android.content.Context
import app.novavpn.core.antifilter.Remedy
import app.novavpn.core.net.Finding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

enum class UnifiedDiagStepId(val order: Int, val titleFa: String) {
    CONNECTION_PERMS(1, "اتصال و مجوزها"),
    DNS_TLS_LOSS(2, "DNS و TLS و افت بسته"),
    NETWORK_PROFILE(3, "پروفایل شبکه"),
    GATEWAY_SNI_SCAN(4, "اسکن دروازه و SNI"),
    SERVICE_REACHABILITY(5, "دسترسی سرویس‌ها")
}

enum class UnifiedDiagStepStatus {
    PENDING,
    RUNNING,
    PASS,
    WARN,
    FAIL,
    SKIPPED,
    CANCELLED,
    INCOMPLETE
}

data class UnifiedDiagStepState(
    val id: UnifiedDiagStepId,
    val titleFa: String = id.titleFa,
    val status: UnifiedDiagStepStatus = UnifiedDiagStepStatus.PENDING,
    val detail: String = "",
    val elapsedMs: Long = 0L
)

data class UnifiedDiagFinding(
    val id: String,
    val stepId: UnifiedDiagStepId,
    val titleFa: String,
    val causeFa: String,
    val evidence: String,
    val measuredValue: String,
    val severity: UnifiedDiagStepStatus,
    val suggestedFixFa: String,
    val remedy: Remedy? = null,
    val legacyFinding: Finding? = null
)

data class UnifiedDiagSummary(
    val mainProblemFa: String,
    val suggestedFixFa: String,
    val severity: UnifiedDiagStepStatus
)

data class UnifiedDiagStepOutcome(
    val status: UnifiedDiagStepStatus,
    val detail: String,
    val findings: List<UnifiedDiagFinding> = emptyList(),
    val reportSection: String = ""
)

data class UnifiedDiagState(
    val running: Boolean = false,
    val cancelled: Boolean = false,
    val totalElapsedMs: Long = 0L,
    val lastRunTimestampMs: Long? = null,
    val viaTunnel: Boolean = false,
    val steps: List<UnifiedDiagStepState> = UnifiedDiagStepId.entries.map { UnifiedDiagStepState(it) },
    val findings: List<UnifiedDiagFinding> = emptyList(),
    val summary: UnifiedDiagSummary? = null,
    val technicalReport: String = "",
    val autoFixMessage: String? = null,
    val autoFixRunning: Boolean = false,
    val canRevert: Boolean = false,
    val canSaveForNetwork: Boolean = false,
    val verifiedProfile: VerifiedNetworkProfile? = null,
    val verifiedScopeKey: String = "",
    val verifiedOperatorLabelFa: String = "نامشخص",
    val verifyRunning: Boolean = false,
    val verifyProgressText: String = "",
    val verifyCandidates: List<VerifiedCandidateOutcome> = emptyList(),
    val verifyRecommended: VerifiedCandidateOutcome? = null,
    val verifyMessage: String? = null,
    val threeLineSummaryFa: List<String> = emptyList(),
    val momentaryThrottleDetected: Boolean = false,
    val slowNetworkNoticeFa: String? = null,
    val h3LockOverrideNoticeFa: String? = null,
    val postConnectReachabilityLineFa: String? = null,
    val appliedActionsLines: List<String> = emptyList(),
    val compactReport: String = ""
)

/**
 * Pure summary builder selecting the main problem and recommended fix in plain Persian.
 */
object UnifiedDiagnosticsSummaryBuilder {
    fun build(
        steps: List<UnifiedDiagStepState>,
        findings: List<UnifiedDiagFinding>
    ): UnifiedDiagSummary {
        val rankedFindings = findings.sortedByDescending { severityRank(it.severity) }
        val topFailFinding = rankedFindings.firstOrNull {
            it.severity == UnifiedDiagStepStatus.FAIL
        }
        if (topFailFinding != null) {
            return UnifiedDiagSummary(
                mainProblemFa = topFailFinding.causeFa.ifBlank { topFailFinding.titleFa },
                suggestedFixFa = topFailFinding.suggestedFixFa.ifBlank { "دکمه «رفع خودکار» را بزنید تا تنظیمات مناسب روی این شبکه بررسی شود." },
                severity = UnifiedDiagStepStatus.FAIL
            )
        }
        val failedStep = steps.firstOrNull { it.status == UnifiedDiagStepStatus.FAIL }
        if (failedStep != null) {
            return UnifiedDiagSummary(
                mainProblemFa = "مرحله «${failedStep.titleFa}» ناموفق بود${if (failedStep.detail.isNotBlank()) " (${failedStep.detail})" else ""}",
                suggestedFixFa = "جزئیات فنی را بررسی کنید یا «رفع خودکار» را بزنید.",
                severity = UnifiedDiagStepStatus.FAIL
            )
        }
        val topWarnFinding = rankedFindings.firstOrNull {
            it.severity == UnifiedDiagStepStatus.WARN
        }
        if (topWarnFinding != null) {
            return UnifiedDiagSummary(
                mainProblemFa = topWarnFinding.causeFa.ifBlank { topWarnFinding.titleFa },
                suggestedFixFa = topWarnFinding.suggestedFixFa.ifBlank { "دکمه «رفع خودکار» را بزنید تا تنظیمات مناسب روی این شبکه بررسی شود." },
                severity = UnifiedDiagStepStatus.WARN
            )
        }
        val warnStep = steps.firstOrNull { it.status == UnifiedDiagStepStatus.WARN }
        if (warnStep != null) {
            return UnifiedDiagSummary(
                mainProblemFa = "اختلال جزئی در «${warnStep.titleFa}» دیده شد",
                suggestedFixFa = "اگر اتصال کند یا ناپایدار است، «رفع خودکار» یا تنظیمات پیشنهادی را امتحان کنید.",
                severity = UnifiedDiagStepStatus.WARN
            )
        }
        val anyCancelled = steps.any { it.status == UnifiedDiagStepStatus.CANCELLED }
        if (anyCancelled) {
            return UnifiedDiagSummary(
                mainProblemFa = "عیب‌یابی توسط کاربر متوقف شد",
                suggestedFixFa = "برای بررسی کامل شبکه دوباره «شروع عیب‌یابی» را بزنید.",
                severity = UnifiedDiagStepStatus.CANCELLED
            )
        }
        val anyIncomplete = steps.any { it.status == UnifiedDiagStepStatus.INCOMPLETE }
        if (anyIncomplete) {
            return UnifiedDiagSummary(
                mainProblemFa = "برخی مراحل عیب‌یابی ناتمام ماندند",
                suggestedFixFa = "در صورت کندی شبکه دوباره تلاش کنید.",
                severity = UnifiedDiagStepStatus.INCOMPLETE
            )
        }
        return UnifiedDiagSummary(
            mainProblemFa = "مشکل جدی در شبکه پیدا نشد",
            suggestedFixFa = "اتصال و دسترسی سرویس‌ها در وضعیت عادی است.",
            severity = UnifiedDiagStepStatus.PASS
        )
    }

    private fun severityRank(status: UnifiedDiagStepStatus): Int = when (status) {
        UnifiedDiagStepStatus.FAIL -> 4
        UnifiedDiagStepStatus.WARN -> 3
        UnifiedDiagStepStatus.INCOMPLETE -> 2
        UnifiedDiagStepStatus.SKIPPED -> 2
        UnifiedDiagStepStatus.CANCELLED -> 1
        else -> 0
    }
}

/**
 * Bounded, cancellable 5-step unified diagnostics runner.
 * Independent network steps run concurrently with per-step timeout capped at [stepTimeoutMs] (≤ 8 s).
 * One failing step never stops the others; cancellation is neutral.
 */
class UnifiedDiagnosticsRunner(
    private val totalBudgetMs: Long = DEFAULT_TOTAL_BUDGET_MS,
    private val stepTimeoutMs: Long = DEFAULT_STEP_TIMEOUT_MS,
    private val stepTimeoutMsById: Map<UnifiedDiagStepId, Long> = emptyMap(),
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    suspend fun run(
        stepExecutors: Map<UnifiedDiagStepId, suspend (remainingBudgetMs: Long) -> UnifiedDiagStepOutcome>,
        viaTunnel: Boolean,
        previousLastRunMs: Long? = null,
        headerLines: List<String> = emptyList(),
        footerLines: List<String> = emptyList(),
        timeoutFallbackExecutors: Map<UnifiedDiagStepId, () -> UnifiedDiagStepOutcome?> = emptyMap(),
        onProgress: (UnifiedDiagState) -> Unit
    ): UnifiedDiagState {
        val startedAt = nowMs()
        val orderedIds = UnifiedDiagStepId.entries.sortedBy { it.order }
        val indexById = orderedIds.withIndex().associate { (idx, id) -> id to idx }
        val lock = Any()
        val steps = orderedIds.map { UnifiedDiagStepState(id = it, status = UnifiedDiagStepStatus.PENDING) }.toMutableList()
        val allFindings = mutableListOf<UnifiedDiagFinding>()
        val reportSections = linkedMapOf<UnifiedDiagStepId, String>()
        var cancelled = false

        fun snapshot(running: Boolean, doneTimestamp: Long? = previousLastRunMs): UnifiedDiagState =
            synchronized(lock) {
                val elapsed = (nowMs() - startedAt).coerceAtLeast(0L)
                val report = buildString {
                    if (headerLines.isNotEmpty()) {
                        headerLines.forEach(::appendLine)
                        appendLine()
                    }
                    appendLine("[unified_diagnostics]")
                    appendLine("via=${if (viaTunnel) "tunnel" else "direct"} (${if (viaTunnel) "با VPN اندازه‌گیری شد" else "بدون VPN اندازه‌گیری شد"})")
                    appendLine("vpn=${if (viaTunnel) "on" else "off"}")
                    appendLine("elapsed_ms=$elapsed")
                    appendLine("cancelled=$cancelled")
                    steps.forEach { s ->
                        appendLine("step_${s.id.order}_${s.id.name.lowercase()}=${s.status.name} (${s.elapsedMs}ms) ${s.detail}".trimEnd())
                    }
                    val orderedSections = orderedIds.mapNotNull { reportSections[it]?.takeIf(String::isNotBlank) }
                    if (orderedSections.isNotEmpty()) {
                        appendLine()
                        orderedSections.forEach(::appendLine)
                    }
                    if (footerLines.isNotEmpty()) {
                        appendLine()
                        footerLines.forEach(::appendLine)
                    }
                }.trimEnd()
                UnifiedDiagState(
                    running = running,
                    cancelled = cancelled,
                    totalElapsedMs = elapsed,
                    lastRunTimestampMs = doneTimestamp,
                    viaTunnel = viaTunnel,
                    steps = steps.toList(),
                    findings = allFindings.toList(),
                    summary = if (running) null else UnifiedDiagnosticsSummaryBuilder.build(steps, allFindings),
                    technicalReport = report
                )
            }

        suspend fun runStep(id: UnifiedDiagStepId) {
            val idx = indexById[id] ?: return
            val remaining = (totalBudgetMs - (nowMs() - startedAt)).coerceAtLeast(0L)
            if (remaining <= 0L) {
                synchronized(lock) {
                    steps[idx] = steps[idx].copy(
                        status = UnifiedDiagStepStatus.SKIPPED,
                        detail = "سقف زمانی تمام شد"
                    )
                }
                return
            }
            val executor = stepExecutors[id]
            if (executor == null) {
                synchronized(lock) {
                    steps[idx] = steps[idx].copy(
                        status = UnifiedDiagStepStatus.SKIPPED,
                        detail = "در دسترس نیست"
                    )
                }
                return
            }

            val stepCap = stepTimeoutMsById[id] ?: stepTimeoutMs
            val capMs = minOf(remaining, stepCap).coerceAtLeast(1L)
            val stepStart = nowMs()
            synchronized(lock) {
                steps[idx] = steps[idx].copy(status = UnifiedDiagStepStatus.RUNNING, detail = "در حال بررسی…")
            }
            onProgress(snapshot(running = true))

            try {
                var outcome = withTimeoutOrNull(capMs) {
                    executor(capMs)
                }
                // W2: On timeout, perform ONE shorter retry before marking INCOMPLETE (never WARN without result).
                if (outcome == null) {
                    val remainingAfterFirst = (totalBudgetMs - (nowMs() - startedAt)).coerceAtLeast(0L)
                    val retryCapMs = minOf(remainingAfterFirst, (capMs / 2L).coerceAtLeast(1L))
                    if (retryCapMs >= 100L) {
                        outcome = withTimeoutOrNull(retryCapMs) {
                            executor(retryCapMs)
                        }
                    }
                }
                val stepElapsed = (nowMs() - stepStart).coerceAtLeast(0L)
                synchronized(lock) {
                    if (outcome == null) {
                        val partial = runCatching { timeoutFallbackExecutors[id]?.invoke() }.getOrNull()
                        if (partial != null) {
                            steps[idx] = steps[idx].copy(
                                status = UnifiedDiagStepStatus.INCOMPLETE,
                                detail = partial.detail.ifBlank { "ناتمام (داده جزئی)" },
                                elapsedMs = stepElapsed
                            )
                            allFindings += partial.findings
                            if (partial.reportSection.isNotBlank()) {
                                reportSections[id] = partial.reportSection
                            }
                        } else {
                            steps[idx] = steps[idx].copy(
                                status = UnifiedDiagStepStatus.INCOMPLETE,
                                detail = "ناتمام",
                                elapsedMs = stepElapsed
                            )
                        }
                    } else {
                        steps[idx] = steps[idx].copy(
                            status = outcome.status,
                            detail = outcome.detail,
                            elapsedMs = stepElapsed
                        )
                        allFindings += outcome.findings
                        if (outcome.reportSection.isNotBlank()) {
                            reportSections[id] = outcome.reportSection
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val stepElapsed = (nowMs() - stepStart).coerceAtLeast(0L)
                synchronized(lock) {
                    cancelled = true
                    steps[idx] = steps[idx].copy(
                        status = UnifiedDiagStepStatus.CANCELLED,
                        detail = "متوقف شد",
                        elapsedMs = stepElapsed
                    )
                }
                throw ce
            } catch (e: Throwable) {
                val stepElapsed = (nowMs() - stepStart).coerceAtLeast(0L)
                synchronized(lock) {
                    steps[idx] = steps[idx].copy(
                        status = UnifiedDiagStepStatus.FAIL,
                        detail = e.message?.take(100) ?: "خطا در اجرای مرحله",
                        elapsedMs = stepElapsed
                    )
                }
            }
            onProgress(snapshot(running = true))
        }

        fun markUnfinishedCancelled() {
            synchronized(lock) {
                cancelled = true
                for (i in steps.indices) {
                    val st = steps[i].status
                    if (st == UnifiedDiagStepStatus.PENDING || st == UnifiedDiagStepStatus.RUNNING) {
                        steps[i] = steps[i].copy(
                            status = UnifiedDiagStepStatus.CANCELLED,
                            detail = "متوقف شد"
                        )
                    }
                }
            }
        }

        onProgress(snapshot(running = true))

        try {
            // Wave 1: local checks & permissions
            runStep(UnifiedDiagStepId.CONNECTION_PERMS)

            // Wave 2: independent network probes executed in parallel
            val parallelBatch = listOf(
                UnifiedDiagStepId.DNS_TLS_LOSS,
                UnifiedDiagStepId.NETWORK_PROFILE,
                UnifiedDiagStepId.GATEWAY_SNI_SCAN
            )
            coroutineScope {
                parallelBatch.map { id ->
                    async { runStep(id) }
                }.awaitAll()
            }

            // Wave 3: reachability summary (consumes GATEWAY_SNI_SCAN result)
            runStep(UnifiedDiagStepId.SERVICE_REACHABILITY)
        } catch (_: CancellationException) {
            markUnfinishedCancelled()
            val finalState = snapshot(running = false, doneTimestamp = previousLastRunMs)
            onProgress(finalState)
            return finalState
        }

        val completedAt = nowMs()
        val finalState = snapshot(running = false, doneTimestamp = completedAt)
        onProgress(finalState)
        return finalState
    }

    companion object {
        const val DEFAULT_TOTAL_BUDGET_MS = 30_000L
        const val DEFAULT_STEP_TIMEOUT_MS = 8_000L
    }
}

/** Persists the latest unified diagnostics timestamp and summary (also updated by SMART_AUTO auto-trigger). */
object UnifiedDiagnosticsStore {
    private const val PREFS_NAME = "unified_diagnostics_prefs"
    private const val KEY_LAST_RUN_MS = "last_run_ms"
    private const val KEY_LAST_SUMMARY = "last_summary"
    private const val KEY_LAST_SOURCE = "last_source"

    fun recordRun(context: Context, timestampMs: Long, summaryText: String, source: String) {
        runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_RUN_MS, timestampMs)
                .putString(KEY_LAST_SUMMARY, summaryText.take(300))
                .putString(KEY_LAST_SOURCE, source.take(40))
                .apply()
        }
    }

    fun lastRunTimestampMs(context: Context): Long? {
        val v = runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_RUN_MS, 0L)
        }.getOrDefault(0L)
        return v.takeIf { it > 0L }
    }

    fun lastSummary(context: Context): String? {
        return runCatching {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_LAST_SUMMARY, null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
