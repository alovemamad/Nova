package app.novavpn

import android.app.ApplicationExitInfo
import app.novavpn.core.ProcessExitTracker
import app.novavpn.core.ProcessExitTracker.KillCause
import app.novavpn.core.ProcessExitTracker.RestartAction
import app.novavpn.core.net.diag.DiagnosticReportBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Round19MiuiKillTest {

    @Test
    fun m1_classifierMapsMiuiAndSystemDescriptionsAccurately() {
        assertEquals(
            KillCause.OEM_CLEANER,
            ProcessExitTracker.classifyKillCause("PeriodicCleaner(8|1|time)", "OTHER")
        )
        assertEquals(
            KillCause.USER_SWIPE,
            ProcessExitTracker.classifyKillCause("SwipeUpClean", "OTHER")
        )
        assertEquals(
            KillCause.SYSTEM_EMPTY,
            ProcessExitTracker.classifyKillCause("[TOO MANY EMPTY PROCS]", "OTHER")
        )
        assertEquals(
            KillCause.SYSTEM_EMPTY,
            ProcessExitTracker.classifyKillCause("kill background service", "OTHER")
        )
        assertEquals(
            KillCause.OTHER,
            ProcessExitTracker.classifyKillCause("oom_adj", "LOW_MEMORY")
        )
        assertEquals(
            KillCause.NONE,
            ProcessExitTracker.classifyKillCause("normal stop", "USER_REQUESTED")
        )

        val snap = ProcessExitTracker.ProcessExitSnapshot(
            reasonCode = ApplicationExitInfo.REASON_OTHER,
            reasonName = "OTHER",
            status = 0,
            importance = 125,
            timestampMs = 1_750_000_000_000L,
            pssKb = 45_000L,
            description = "PeriodicCleaner(8|1|time)"
        )
        val line = ProcessExitTracker.formatExitLogLine(snap)
        assertTrue(line.contains("cause=OEM_CLEANER"))
        assertTrue(line.contains("importance=125"))
    }

    @Test
    fun m2_oemCleanerRestoresImmediatelyAndBacksOffOnLoop() {
        val t0 = 1_750_000_000_000L

        // First OEM_CLEANER kill restores immediately even when autoConnectEnabled=false
        assertEquals(
            RestartAction.AUTO_RECONNECT,
            ProcessExitTracker.decideRestartActionWithCause(
                prevExitReasonName = "OTHER",
                killCause = KillCause.OEM_CLEANER,
                vpnWasActive = true,
                autoConnectEnabled = false,
                lastAutoReconnectAtMs = 0L,
                recentOemRestoreTimestampsMs = emptyList(),
                recentOemKillTimestampsMs = listOf(t0),
                nowMs = t0
            )
        )

        // Two consecutive OEM_CLEANER kills within 2 minutes => NOTICE (no loop)
        assertEquals(
            RestartAction.NOTICE,
            ProcessExitTracker.decideRestartActionWithCause(
                prevExitReasonName = "OTHER",
                killCause = KillCause.OEM_CLEANER,
                vpnWasActive = true,
                autoConnectEnabled = true,
                lastAutoReconnectAtMs = 0L,
                recentOemRestoreTimestampsMs = listOf(t0 - 26_000L),
                recentOemKillTimestampsMs = listOf(t0 - 26_000L, t0),
                nowMs = t0
            )
        )

        // 3 restores already within 10 minutes => 4th becomes NOTICE
        assertEquals(
            RestartAction.NOTICE,
            ProcessExitTracker.decideRestartActionWithCause(
                prevExitReasonName = "OTHER",
                killCause = KillCause.OEM_CLEANER,
                vpnWasActive = true,
                autoConnectEnabled = true,
                lastAutoReconnectAtMs = 0L,
                recentOemRestoreTimestampsMs = listOf(
                    t0 - 9L * 60_000L,
                    t0 - 6L * 60_000L,
                    t0 - 3L * 60_000L
                ),
                recentOemKillTimestampsMs = listOf(t0 - 3L * 60_000L, t0),
                nowMs = t0
            )
        )

        // After 10-minute window passes, restore is allowed again
        val afterWindow = t0 + ProcessExitTracker.OEM_CLEANER_WINDOW_MS + 1_000L
        assertEquals(
            RestartAction.AUTO_RECONNECT,
            ProcessExitTracker.decideRestartActionWithCause(
                prevExitReasonName = "OTHER",
                killCause = KillCause.OEM_CLEANER,
                vpnWasActive = true,
                autoConnectEnabled = false,
                lastAutoReconnectAtMs = t0,
                recentOemRestoreTimestampsMs = listOf(t0 - 9L * 60_000L, t0 - 6L * 60_000L, t0),
                recentOemKillTimestampsMs = listOf(t0 - 26_000L, t0),
                nowMs = afterWindow
            )
        )

        // vpnWasActive=false never restores
        assertEquals(
            RestartAction.NONE,
            ProcessExitTracker.decideRestartActionWithCause(
                prevExitReasonName = "OTHER",
                killCause = KillCause.OEM_CLEANER,
                vpnWasActive = false,
                autoConnectEnabled = true,
                lastAutoReconnectAtMs = 0L,
                recentOemRestoreTimestampsMs = emptyList(),
                recentOemKillTimestampsMs = emptyList(),
                nowMs = t0
            )
        )
    }

    @Test
    fun m4_compactReportIncludesProcessKillSummary() {
        val report = DiagnosticReportBuilder.buildCompactReport(
            operatorKey = "mci:43211",
            lastGood = null,
            processKillSummary = "oem_cleaner_today=2 oem_cleaner_total=3 last_cause=OEM_CLEANER"
        )
        assertTrue(report.contains("process_kills=oem_cleaner_today=2 oem_cleaner_total=3 last_cause=OEM_CLEANER"))
    }
}
