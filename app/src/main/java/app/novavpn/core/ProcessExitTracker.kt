package app.novavpn.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Z3: Tracks previous process exit reasons (API 30+), persists `lastSessionConnected`,
 * logs `PreviousExit` and `ProcessRestart` lines, and decides between notice vs cooldown-gated auto-reconnect.
 */
object ProcessExitTracker {
    const val PREFS_NAME = "nova_process_exit"
    const val KEY_LAST_EXIT_TS = "last_exit_ts"
    const val KEY_LAST_SESSION_CONNECTED = "last_session_connected"
    const val KEY_LAST_AUTO_RECONNECT_TS = "last_auto_reconnect_ts"
    const val KEY_PENDING_KILL_NOTICE = "pending_kill_notice"

    const val AUTO_RECONNECT_COOLDOWN_MS = 10L * 60L * 1_000L // 10 minutes

    val SYSTEM_KILL_REASONS: Set<String> = setOf(
        "LOW_MEMORY",
        "SIGNALED",
        "OTHER",
        "EXCESSIVE_RESOURCE_USAGE"
    )

    enum class RestartAction(val logName: String) {
        NONE("none"),
        NOTICE("notice"),
        AUTO_RECONNECT("autoreconnect")
    }

    data class ProcessExitSnapshot(
        val reasonCode: Int,
        val reasonName: String,
        val status: Int,
        val importance: Int,
        val timestampMs: Long,
        val pssKb: Long,
        val description: String
    )

    private val _pendingKillNotice = MutableStateFlow(false)
    val pendingKillNotice: StateFlow<Boolean> = _pendingKillNotice.asStateFlow()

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

    fun formatExitLogLine(info: ProcessExitSnapshot): String {
        val desc = info.description.replace('\n', ' ').replace('\r', ' ').trim().ifBlank { "none" }
        return "PreviousExit reason=${info.reasonName} status=${info.status} importance=${info.importance} ts=${info.timestampMs} pss=${info.pssKb} desc=$desc"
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

    fun formatRestartDecisionLog(
        prevExitReasonName: String?,
        vpnWasActive: Boolean,
        action: RestartAction
    ): String {
        val reason = prevExitReasonName?.ifBlank { "NONE" } ?: "NONE"
        return "ProcessRestart prevExit=$reason vpnWasActive=$vpnWasActive action=${action.logName}"
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun setLastSessionConnected(context: Context, connected: Boolean) {
        runCatching {
            prefs(context).edit().putBoolean(KEY_LAST_SESSION_CONNECTED, connected).apply()
        }
    }

    fun loadPendingKillNotice(context: Context): Boolean {
        val pending = runCatching {
            prefs(context).getBoolean(KEY_PENDING_KILL_NOTICE, false)
        }.getOrDefault(false)
        _pendingKillNotice.value = pending
        return pending
    }

    fun dismissKillNotice(context: Context) {
        runCatching {
            prefs(context).edit().putBoolean(KEY_PENDING_KILL_NOTICE, false).apply()
        }
        _pendingKillNotice.value = false
    }

    fun inspectAndRecord(
        context: Context,
        autoConnectEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): RestartAction {
        val sp = prefs(context)
        val lastSeenTs = sp.getLong(KEY_LAST_EXIT_TS, 0L)
        val vpnWasActive = sp.getBoolean(KEY_LAST_SESSION_CONNECTED, false)
        val lastAutoReconnectTs = sp.getLong(KEY_LAST_AUTO_RECONNECT_TS, 0L)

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

        if (newExits.isNotEmpty()) {
            val newestTs = newExits.maxOf { it.timestampMs }
            sp.edit().putLong(KEY_LAST_EXIT_TS, newestTs).apply()
            for (exit in newExits) {
                LogRepository.i("ProcessExit", formatExitLogLine(exit))
            }
        }

        val latestReason = newExits.lastOrNull()?.reasonName
        val action = decideRestartAction(
            prevExitReasonName = latestReason,
            vpnWasActive = vpnWasActive,
            autoConnectEnabled = autoConnectEnabled,
            lastAutoReconnectAtMs = lastAutoReconnectTs,
            nowMs = nowMs
        )
        LogRepository.i("ProcessExit", formatRestartDecisionLog(latestReason, vpnWasActive, action))

        val editor = sp.edit()
        when (action) {
            RestartAction.AUTO_RECONNECT -> {
                editor.putLong(KEY_LAST_AUTO_RECONNECT_TS, nowMs)
                editor.putBoolean(KEY_PENDING_KILL_NOTICE, false)
                _pendingKillNotice.value = false
            }
            RestartAction.NOTICE -> {
                editor.putBoolean(KEY_PENDING_KILL_NOTICE, true)
                _pendingKillNotice.value = true
            }
            RestartAction.NONE -> {
                _pendingKillNotice.value = sp.getBoolean(KEY_PENDING_KILL_NOTICE, false)
            }
        }
        editor.apply()
        return action
    }
}
