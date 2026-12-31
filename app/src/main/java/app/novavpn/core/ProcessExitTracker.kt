package app.novavpn.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.novavpn.data.log.LogRepository

/**
 * Z3 / M1 / M2 / Round 24 (K1-K3):
 * Tracks previous process exit reasons (API 30+), persists `lastSessionConnected`,
 * logs `PreviousExit`, `ProcessRestart`, and `RestoreAfterKill` lines,
 * and decides unconditional kill-restore (with shared backoff + `PACKAGE_UPDATED` exemption).
 */
object ProcessExitTracker {
    const val PREFS_NAME = "nova_process_exit"
    const val KEY_LAST_EXIT_TS = "last_exit_ts"
    const val KEY_LAST_SESSION_CONNECTED = "last_session_connected"
    const val KEY_LAST_AUTO_RECONNECT_TS = "last_auto_reconnect_ts"

    const val KEY_OEM_CLEANER_DAILY_COUNT = "oem_cleaner_daily_count"
    const val KEY_OEM_CLEANER_DAY_KEY = "oem_cleaner_day_key"
    const val KEY_OEM_CLEANER_TOTAL_COUNT = "oem_cleaner_total_count"
    const val KEY_LAST_KILL_CAUSE = "last_kill_cause"
    const val KEY_OEM_RESTORE_TIMESTAMPS = "oem_restore_timestamps"
    const val KEY_OEM_KILL_TIMESTAMPS = "oem_kill_timestamps"
    const val KEY_RESTORE_TIMESTAMPS = "kill_restore_timestamps"
    const val KEY_KILL_TIMESTAMPS = "kill_event_timestamps"
    const val KEY_PENDING_RESTORE_KILL_TS = "pending_restore_kill_ts"
    const val KEY_PENDING_RESTORE_CAUSE = "pending_restore_cause"
    const val KEY_PENDING_RESTORE_PATH = "pending_restore_path"

    const val AUTO_RECONNECT_COOLDOWN_MS = 10L * 60L * 1_000L // 10 minutes
    const val OEM_CLEANER_WINDOW_MS = 10L * 60L * 1_000L // 10 minutes
    const val OEM_CLEANER_MAX_RESTORES_PER_WINDOW = 3
    const val OEM_CLEANER_RAPID_KILL_WINDOW_MS = 2L * 60L * 1_000L // 2 minutes
    const val MIUI_GUIDANCE_KILL_THRESHOLD = 2

    val SYSTEM_KILL_REASONS: Set<String> = setOf(
        "LOW_MEMORY",
        "SIGNALED",
        "OTHER",
        "EXCESSIVE_RESOURCE_USAGE"
    )

    val NON_RESTORABLE_EXIT_REASONS: Set<String> = setOf(
        "USER_REQUESTED",
        "USER_STOPPED",
        "EXIT_SELF",
        "CRASH",
        "CRASH_NATIVE",
        "ANR",
        "INITIALIZATION_FAILURE",
        "PERMISSION_CHANGE"
    )

    enum class KillCause(val logName: String) {
        OEM_CLEANER("OEM_CLEANER"),
        USER_SWIPE("USER_SWIPE"),
        SYSTEM_EMPTY("SYSTEM_EMPTY"),
        OTHER("OTHER"),
        NONE("NONE")
    }

    enum class RestartAction(val logName: String) {
        NONE("none"),
        NOTICE("notice"),
        AUTO_RECONNECT("autoreconnect")
    }

    enum class KillRestoreDecision(val logName: String) {
        START("start"),
        BLOCKED_BACKOFF("blocked_backoff"),
        NONE("none")
    }

    data class KillRestoreEvaluation(
        val decision: KillRestoreDecision,
        val causeTag: String,
        val killTimestampMs: Long = 0L,
        val targetFirefox: Boolean = false
    )

    data class ProcessExitSnapshot(
        val reasonCode: Int,
        val reasonName: String,
        val status: Int,
        val importance: Int,
        val timestampMs: Long,
        val pssKb: Long,
        val description: String
    )

    @Volatile
    private var pendingRestoreStartedAtMs: Long = 0L

    @Volatile
    private var pendingRestoreCauseTag: String = ""

    @Volatile
    private var pendingRestorePathTag: String = ""

    fun mapExitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    /**
     * M1: Classifies process exit description into OEM_CLEANER, USER_SWIPE, SYSTEM_EMPTY, OTHER, or NONE.
     */
    fun classifyKillCause(description: String?, reasonName: String? = null): KillCause {
        val d = description.orEmpty().lowercase()
        return when {
            d.contains("periodiccleaner") -> KillCause.OEM_CLEANER
            d.contains("swipeupclean") -> KillCause.USER_SWIPE
            d.contains("[too many empty procs]") || d.contains("kill background") -> KillCause.SYSTEM_EMPTY
            !reasonName.isNullOrBlank() && reasonName in SYSTEM_KILL_REASONS -> KillCause.OTHER
            else -> KillCause.NONE
        }
    }

    fun formatExitLogLine(info: ProcessExitSnapshot): String {
        val desc = info.description.replace('\n', ' ').replace('\r', ' ').trim().ifBlank { "none" }
        val cause = classifyKillCause(info.description, info.reasonName)
        val causePart = when (cause) {
            KillCause.OEM_CLEANER,
            KillCause.USER_SWIPE,
            KillCause.SYSTEM_EMPTY -> " cause=${cause.logName}"
            else -> ""
        }
        return "PreviousExit reason=${info.reasonName}$causePart status=${info.status} importance=${info.importance} ts=${info.timestampMs} pss=${info.pssKb} desc=$desc"
    }

    fun decideRestartAction(
        prevExitReasonName: String?,
        vpnWasActive: Boolean,
        autoConnectEnabled: Boolean,
        lastAutoReconnectAtMs: Long,
        nowMs: Long
    ): RestartAction {
        if (!vpnWasActive || prevExitReasonName.isNullOrBlank()) return RestartAction.NONE
        if (prevExitReasonName !in SYSTEM_KILL_REASONS) return RestartAction.NONE
        val cooldownElapsed = lastAutoReconnectAtMs <= 0L ||
            (nowMs - lastAutoReconnectAtMs) >= AUTO_RECONNECT_COOLDOWN_MS
        return if (autoConnectEnabled && cooldownElapsed) {
            RestartAction.AUTO_RECONNECT
        } else {
            RestartAction.NOTICE
        }
    }

    /**
     * M2: Legacy helper preserved for backwards compatibility with existing OEM cleaner unit tests.
     */
    fun decideRestartActionWithCause(
        prevExitReasonName: String?,
        killCause: KillCause,
        vpnWasActive: Boolean,
        autoConnectEnabled: Boolean,
        lastAutoReconnectAtMs: Long,
        recentOemRestoreTimestampsMs: List<Long>,
        recentOemKillTimestampsMs: List<Long>,
        nowMs: Long
    ): RestartAction {
        if (!vpnWasActive || prevExitReasonName.isNullOrBlank()) return RestartAction.NONE
        if (killCause == KillCause.OEM_CLEANER) {
            val recentRestores = recentOemRestoreTimestampsMs.filter {
                it > 0L && nowMs >= it && (nowMs - it) < OEM_CLEANER_WINDOW_MS
            }
            if (recentRestores.size >= OEM_CLEANER_MAX_RESTORES_PER_WINDOW) {
                return RestartAction.NOTICE
            }
            val recentKillsSorted = recentOemKillTimestampsMs
                .filter { it > 0L && nowMs >= it && (nowMs - it) <= OEM_CLEANER_WINDOW_MS }
                .sorted()
            if (recentKillsSorted.size >= 2) {
                val last = recentKillsSorted[recentKillsSorted.size - 1]
                val prev = recentKillsSorted[recentKillsSorted.size - 2]
                if ((last - prev) in 0L..OEM_CLEANER_RAPID_KILL_WINDOW_MS) {
                    return RestartAction.NOTICE
                }
            }
            return RestartAction.AUTO_RECONNECT
        }
        return decideRestartAction(
            prevExitReasonName = prevExitReasonName,
            vpnWasActive = vpnWasActive,
            autoConnectEnabled = autoConnectEnabled,
            lastAutoReconnectAtMs = lastAutoReconnectAtMs,
            nowMs = nowMs
        )
    }

    /**
     * K1 / K2 / K3:
     * Pure kill-restore evaluator across [LOW_MEMORY], [SYSTEM_EMPTY], [OEM_CLEANER], and `PACKAGE_UPDATED`:
     * - Restores whenever [wasVpnActiveBeforeKill] or [wasFirefoxActiveBeforeKill] was true (even if auto-connect is disabled).
     * - Never restores on user stop / swipe (`USER_REQUESTED`, `USER_STOPPED`, `USER_SWIPE`) or crash reasons or when session was inactive.
     * - Applies shared backoff (max 3 restores in 10 min, 2 kills within 2 min) across non-update system/OEM kills.
     * - Exempts `PACKAGE_UPDATED` from backoff.
     */
    fun evaluateKillRestore(
        prevExitReasonName: String?,
        killCause: KillCause,
        wasVpnActiveBeforeKill: Boolean,
        wasFirefoxActiveBeforeKill: Boolean,
        recentRestoreTimestampsMs: List<Long>,
        recentKillTimestampsMs: List<Long>,
        nowMs: Long,
        killTimestampMs: Long = nowMs
    ): KillRestoreEvaluation {
        val wasActive = wasVpnActiveBeforeKill || wasFirefoxActiveBeforeKill
        if (!wasActive || prevExitReasonName.isNullOrBlank()) {
            return KillRestoreEvaluation(KillRestoreDecision.NONE, "NONE")
        }
        if (prevExitReasonName in NON_RESTORABLE_EXIT_REASONS || killCause == KillCause.USER_SWIPE) {
            val tag = if (killCause == KillCause.USER_SWIPE) KillCause.USER_SWIPE.logName else prevExitReasonName
            return KillRestoreEvaluation(KillRestoreDecision.NONE, tag)
        }
        if (prevExitReasonName == "PACKAGE_UPDATED") {
            return KillRestoreEvaluation(
                decision = KillRestoreDecision.START,
                causeTag = "PACKAGE_UPDATED",
                killTimestampMs = killTimestampMs,
                targetFirefox = wasFirefoxActiveBeforeKill
            )
        }
        val isRestorable = killCause == KillCause.OEM_CLEANER ||
            killCause == KillCause.SYSTEM_EMPTY ||
            prevExitReasonName == "LOW_MEMORY" ||
            prevExitReasonName in SYSTEM_KILL_REASONS
        if (!isRestorable) {
            return KillRestoreEvaluation(KillRestoreDecision.NONE, prevExitReasonName)
        }

        val causeTag = when {
            killCause == KillCause.OEM_CLEANER -> KillCause.OEM_CLEANER.logName
            killCause == KillCause.SYSTEM_EMPTY -> KillCause.SYSTEM_EMPTY.logName
            prevExitReasonName == "LOW_MEMORY" -> "LOW_MEMORY"
            else -> prevExitReasonName
        }

        val recentRestores = recentRestoreTimestampsMs.filter {
            it > 0L && nowMs >= it && (nowMs - it) < OEM_CLEANER_WINDOW_MS
        }
        if (recentRestores.size >= OEM_CLEANER_MAX_RESTORES_PER_WINDOW) {
            return KillRestoreEvaluation(
                decision = KillRestoreDecision.BLOCKED_BACKOFF,
                causeTag = causeTag,
                killTimestampMs = killTimestampMs,
                targetFirefox = wasFirefoxActiveBeforeKill
            )
        }
        val recentKillsSorted = recentKillTimestampsMs
            .filter { it > 0L && nowMs >= it && (nowMs - it) <= OEM_CLEANER_WINDOW_MS }
            .sorted()
        if (recentKillsSorted.size >= 2) {
            val last = recentKillsSorted[recentKillsSorted.size - 1]
            val prev = recentKillsSorted[recentKillsSorted.size - 2]
            if ((last - prev) in 0L..OEM_CLEANER_RAPID_KILL_WINDOW_MS) {
                return KillRestoreEvaluation(
                    decision = KillRestoreDecision.BLOCKED_BACKOFF,
                    causeTag = causeTag,
                    killTimestampMs = killTimestampMs,
                    targetFirefox = wasFirefoxActiveBeforeKill
                )
            }
        }
        return KillRestoreEvaluation(
            decision = KillRestoreDecision.START,
            causeTag = causeTag,
            killTimestampMs = killTimestampMs,
            targetFirefox = wasFirefoxActiveBeforeKill
        )
    }

    fun isBackoffTrackedKill(reasonName: String?, killCause: KillCause): Boolean {
        if (reasonName.isNullOrBlank()) return false
        if (reasonName == "PACKAGE_UPDATED") return false
        if (reasonName in NON_RESTORABLE_EXIT_REASONS || killCause == KillCause.USER_SWIPE) return false
        return killCause == KillCause.OEM_CLEANER ||
            killCause == KillCause.SYSTEM_EMPTY ||
            reasonName == "LOW_MEMORY" ||
            reasonName in SYSTEM_KILL_REASONS
    }

    fun formatRestartDecisionLog(
        prevExitReasonName: String?,
        vpnWasActive: Boolean,
        action: RestartAction,
        killCause: KillCause? = null
    ): String {
        val reason = prevExitReasonName?.ifBlank { "NONE" } ?: "NONE"
        val causePart = if (killCause != null) " cause=${killCause.logName}" else ""
        return "ProcessRestart prevExit=$reason$causePart vpnWasActive=$vpnWasActive action=${action.logName}"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun dayKey(nowMs: Long): Long = nowMs / (24L * 60L * 60L * 1_000L)

    private fun parseTimestampList(raw: String?): List<Long> =
        raw.orEmpty()
            .split(',')
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { it > 0L }

    private fun formatTimestampList(list: List<Long>): String =
        list.takeLast(12).joinToString(",")

    fun setLastSessionConnected(context: Context, connected: Boolean) {
        runCatching {
            prefs(context).edit().putBoolean(KEY_LAST_SESSION_CONNECTED, connected).apply()
        }
    }

    fun getDailyOemCleanerCount(context: Context, nowMs: Long = System.currentTimeMillis()): Int =
        runCatching {
            val sp = prefs(context)
            val savedDay = sp.getLong(KEY_OEM_CLEANER_DAY_KEY, -1L)
            if (savedDay == dayKey(nowMs)) sp.getInt(KEY_OEM_CLEANER_DAILY_COUNT, 0) else 0
        }.getOrDefault(0)

    fun getTotalOemCleanerCount(context: Context): Int =
        runCatching {
            prefs(context).getInt(KEY_OEM_CLEANER_TOTAL_COUNT, 0)
        }.getOrDefault(0)

    fun getLastKillCause(context: Context): String =
        runCatching {
            prefs(context).getString(KEY_LAST_KILL_CAUSE, KillCause.NONE.logName) ?: KillCause.NONE.logName
        }.getOrDefault(KillCause.NONE.logName)

    fun formatReportSummary(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val today = getDailyOemCleanerCount(context, nowMs)
        val total = getTotalOemCleanerCount(context)
        val lastCause = getLastKillCause(context)
        return "oem_cleaner_today=$today oem_cleaner_total=$total last_cause=$lastCause"
    }

    fun markRestoreStarted(
        context: Context,
        killTimestampMs: Long = System.currentTimeMillis(),
        causeTag: String = "SYSTEM_KILL",
        path: String = "sticky"
    ) {
        val ts = if (killTimestampMs > 0L) killTimestampMs else System.currentTimeMillis()
        pendingRestoreStartedAtMs = ts
        pendingRestoreCauseTag = causeTag.ifBlank { "SYSTEM_KILL" }
        pendingRestorePathTag = path.ifBlank { "sticky" }
        runCatching {
            prefs(context).edit()
                .putLong(KEY_PENDING_RESTORE_KILL_TS, ts)
                .putString(KEY_PENDING_RESTORE_CAUSE, pendingRestoreCauseTag)
                .putString(KEY_PENDING_RESTORE_PATH, pendingRestorePathTag)
                .apply()
        }
    }

    fun formatRestoreAfterKillLog(
        causeTag: String,
        path: String,
        result: String,
        elapsedMs: Long = 0L
    ): String = "RestoreAfterKill cause=$causeTag path=$path result=$result ms=${elapsedMs.coerceAtLeast(0L)}"

    fun logRestoreAttempt(causeTag: String, path: String, result: String, elapsedMs: Long = 0L) {
        LogRepository.i("ProcessExit", formatRestoreAfterKillLog(causeTag, path, result, elapsedMs))
    }

    /**
     * K1 / M2: Logs `RestoreAfterKill cause=.. path=.. result=started ms=..` once tunnel transitions back to CONNECTED after a kill restore.
     */
    fun onTunnelConnectedAfterKill(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val sp = runCatching { prefs(context) }.getOrNull()
        val startMs = pendingRestoreStartedAtMs.takeIf { it > 0L }
            ?: sp?.getLong(KEY_PENDING_RESTORE_KILL_TS, 0L)
            ?: 0L
        if (startMs <= 0L) return
        val cause = pendingRestoreCauseTag.ifBlank {
            sp?.getString(KEY_PENDING_RESTORE_CAUSE, "")?.takeIf { it.isNotBlank() } ?: "SYSTEM_KILL"
        }
        val path = pendingRestorePathTag.ifBlank {
            sp?.getString(KEY_PENDING_RESTORE_PATH, "")?.takeIf { it.isNotBlank() } ?: "sticky"
        }
        pendingRestoreStartedAtMs = 0L
        pendingRestoreCauseTag = ""
        pendingRestorePathTag = ""
        runCatching {
            sp?.edit()
                ?.putLong(KEY_PENDING_RESTORE_KILL_TS, 0L)
                ?.remove(KEY_PENDING_RESTORE_CAUSE)
                ?.remove(KEY_PENDING_RESTORE_PATH)
                ?.apply()
        }
        val elapsedMs = (nowMs - startMs).coerceAtLeast(0L)
        if (elapsedMs <= 30L * 60L * 1_000L) {
            logRestoreAttempt(causeTag = cause, path = path, result = "started", elapsedMs = elapsedMs)
        }
    }

    fun shouldAllowStickyRestore(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val sp = prefs(context)
        val recentRestores = (parseTimestampList(sp.getString(KEY_RESTORE_TIMESTAMPS, "")) +
            parseTimestampList(sp.getString(KEY_OEM_RESTORE_TIMESTAMPS, "")))
            .distinct()
            .filter { nowMs >= it && (nowMs - it) < OEM_CLEANER_WINDOW_MS }
        val recentKills = (parseTimestampList(sp.getString(KEY_KILL_TIMESTAMPS, "")) +
            parseTimestampList(sp.getString(KEY_OEM_KILL_TIMESTAMPS, "")))
            .distinct()
            .filter { nowMs >= it && (nowMs - it) <= OEM_CLEANER_WINDOW_MS }
            .sorted()
        if (recentRestores.size >= OEM_CLEANER_MAX_RESTORES_PER_WINDOW) {
            return false
        }
        if (recentKills.size >= 2) {
            val last = recentKills[recentKills.size - 1]
            val prev = recentKills[recentKills.size - 2]
            if ((last - prev) in 0L..OEM_CLEANER_RAPID_KILL_WINDOW_MS) {
                return false
            }
        }
        return true
    }

    /**
     * K1-K3: Inspects recent historical exits and evaluates unconditional kill-restore.
     */
    fun inspectAndEvaluateKillRestore(
        context: Context,
        wasVpnActiveBeforeKill: Boolean,
        wasFirefoxActiveBeforeKill: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): KillRestoreEvaluation {
        val sp = prefs(context)
        val lastSeenTs = sp.getLong(KEY_LAST_EXIT_TS, 0L)
        val wasActiveFlag = wasVpnActiveBeforeKill ||
            wasFirefoxActiveBeforeKill ||
            sp.getBoolean(KEY_LAST_SESSION_CONNECTED, false)

        val newExits = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching emptyList()
                am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                    .filter { it.timestamp > lastSeenTs }
                    .sortedBy { it.timestamp }
                    .map { info ->
                        ProcessExitSnapshot(
                            reasonCode = info.reason,
                            reasonName = mapExitReasonName(info.reason),
                            status = info.status,
                            importance = info.importance,
                            timestampMs = info.timestamp,
                            pssKb = info.pss,
                            description = info.description.orEmpty()
                        )
                    }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val editor = sp.edit()
        val recentKills = (parseTimestampList(sp.getString(KEY_KILL_TIMESTAMPS, "")) +
            parseTimestampList(sp.getString(KEY_OEM_KILL_TIMESTAMPS, "")))
            .distinct()
            .filter { nowMs >= it && (nowMs - it) <= OEM_CLEANER_WINDOW_MS }
            .toMutableList()
        val recentOemKills = parseTimestampList(sp.getString(KEY_OEM_KILL_TIMESTAMPS, ""))
            .filter { nowMs >= it && (nowMs - it) <= OEM_CLEANER_WINDOW_MS }
            .toMutableList()
        val recentRestores = (parseTimestampList(sp.getString(KEY_RESTORE_TIMESTAMPS, "")) +
            parseTimestampList(sp.getString(KEY_OEM_RESTORE_TIMESTAMPS, "")))
            .distinct()
            .filter { nowMs >= it && (nowMs - it) < OEM_CLEANER_WINDOW_MS }
            .toMutableList()
        val recentOemRestores = parseTimestampList(sp.getString(KEY_OEM_RESTORE_TIMESTAMPS, ""))
            .filter { nowMs >= it && (nowMs - it) < OEM_CLEANER_WINDOW_MS }
            .toMutableList()

        val todayKey = dayKey(nowMs)
        var dailyOemCount = if (sp.getLong(KEY_OEM_CLEANER_DAY_KEY, -1L) == todayKey) {
            sp.getInt(KEY_OEM_CLEANER_DAILY_COUNT, 0)
        } else {
            0
        }
        var totalOemCount = sp.getInt(KEY_OEM_CLEANER_TOTAL_COUNT, 0)

        if (newExits.isNotEmpty()) {
            val newestTs = newExits.maxOf { it.timestampMs }
            editor.putLong(KEY_LAST_EXIT_TS, newestTs)
            for (exit in newExits) {
                LogRepository.i("ProcessExit", formatExitLogLine(exit))
                val cause = classifyKillCause(exit.description, exit.reasonName)
                val ts = exit.timestampMs.takeIf { it > 0L } ?: nowMs
                if (cause == KillCause.OEM_CLEANER && wasActiveFlag) {
                    dailyOemCount++
                    totalOemCount++
                    recentOemKills.add(ts)
                }
                if (wasActiveFlag && isBackoffTrackedKill(exit.reasonName, cause)) {
                    recentKills.add(ts)
                }
            }
            val latestCause = classifyKillCause(newExits.last().description, newExits.last().reasonName)
            editor.putString(KEY_LAST_KILL_CAUSE, latestCause.logName)
            editor.putLong(KEY_OEM_CLEANER_DAY_KEY, todayKey)
            editor.putInt(KEY_OEM_CLEANER_DAILY_COUNT, dailyOemCount)
            editor.putInt(KEY_OEM_CLEANER_TOTAL_COUNT, totalOemCount)
            editor.putString(KEY_OEM_KILL_TIMESTAMPS, formatTimestampList(recentOemKills))
            editor.putString(KEY_KILL_TIMESTAMPS, formatTimestampList(recentKills))
        }

        val latestExit = newExits.lastOrNull()
        val latestReason = latestExit?.reasonName
        val latestCause = if (latestExit != null) {
            classifyKillCause(latestExit.description, latestExit.reasonName)
        } else {
            KillCause.NONE
        }
        val killTs = latestExit?.timestampMs?.takeIf { it > 0L } ?: nowMs

        val eval = evaluateKillRestore(
            prevExitReasonName = latestReason,
            killCause = latestCause,
            wasVpnActiveBeforeKill = wasVpnActiveBeforeKill || (!wasFirefoxActiveBeforeKill && wasActiveFlag),
            wasFirefoxActiveBeforeKill = wasFirefoxActiveBeforeKill,
            recentRestoreTimestampsMs = recentRestores,
            recentKillTimestampsMs = recentKills,
            nowMs = nowMs,
            killTimestampMs = killTs
        )

        val logAction = when (eval.decision) {
            KillRestoreDecision.START -> RestartAction.AUTO_RECONNECT
            KillRestoreDecision.BLOCKED_BACKOFF -> RestartAction.NOTICE
            KillRestoreDecision.NONE -> RestartAction.NONE
        }
        LogRepository.i("ProcessExit", formatRestartDecisionLog(latestReason, wasActiveFlag, logAction, latestCause))

        if (eval.decision == KillRestoreDecision.START && eval.causeTag != "PACKAGE_UPDATED") {
            editor.putLong(KEY_LAST_AUTO_RECONNECT_TS, nowMs)
            recentRestores.add(nowMs)
            editor.putString(KEY_RESTORE_TIMESTAMPS, formatTimestampList(recentRestores))
            if (latestCause == KillCause.OEM_CLEANER) {
                recentOemRestores.add(nowMs)
                editor.putString(KEY_OEM_RESTORE_TIMESTAMPS, formatTimestampList(recentOemRestores))
            }
        }
        editor.apply()
        return eval
    }

    fun inspectAndRecord(
        context: Context,
        autoConnectEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): RestartAction {
        val sp = prefs(context)
        val vpnWasActive = sp.getBoolean(KEY_LAST_SESSION_CONNECTED, false)
        val eval = inspectAndEvaluateKillRestore(
            context = context,
            wasVpnActiveBeforeKill = vpnWasActive,
            wasFirefoxActiveBeforeKill = false,
            nowMs = nowMs
        )
        return when (eval.decision) {
            KillRestoreDecision.START -> RestartAction.AUTO_RECONNECT
            KillRestoreDecision.BLOCKED_BACKOFF -> RestartAction.NOTICE
            KillRestoreDecision.NONE -> RestartAction.NONE
        }
    }
}
