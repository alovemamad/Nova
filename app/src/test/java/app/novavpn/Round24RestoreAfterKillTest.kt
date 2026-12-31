package app.novavpn

import android.app.ApplicationExitInfo
import app.novavpn.core.ProcessExitTracker
import app.novavpn.core.ProcessExitTracker.KillCause
import app.novavpn.core.ProcessExitTracker.KillRestoreDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Round24RestoreAfterKillTest {

    @Test
    fun k1_k3_restorableAndNonRestorableKillMatrix() {
        val now = 1_760_000_000_000L

        // Restorable exit causes always START when either VPN or Firefox session was active
        val restorableCases = listOf(
            "LOW_MEMORY" to KillCause.OTHER,
            "OTHER" to KillCause.SYSTEM_EMPTY,
            "OTHER" to KillCause.OEM_CLEANER,
            "PACKAGE_UPDATED" to KillCause.NONE,
            "SIGNALED" to KillCause.OTHER,
            "EXCESSIVE_RESOURCE_USAGE" to KillCause.OTHER
        )
        for ((reason, cause) in restorableCases) {
            val vpnEval = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = true,
                wasFirefoxActiveBeforeKill = false,
                recentRestoreTimestampsMs = emptyList(),
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals("Expected START for VPN $reason/$cause", KillRestoreDecision.START, vpnEval.decision)
            assertFalse(vpnEval.targetFirefox)

            val fxEval = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = false,
                wasFirefoxActiveBeforeKill = true,
                recentRestoreTimestampsMs = emptyList(),
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals("Expected START for Firefox $reason/$cause", KillRestoreDecision.START, fxEval.decision)
            assertTrue(fxEval.targetFirefox)

            // Inactive session must NEVER restore
            val idleEval = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = false,
                wasFirefoxActiveBeforeKill = false,
                recentRestoreTimestampsMs = emptyList(),
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals("Expected NONE when inactive for $reason/$cause", KillRestoreDecision.NONE, idleEval.decision)
        }

        // Non-restorable causes must NEVER restore even when VPN/Firefox was active
        val nonRestorableCases = listOf(
            "USER_REQUESTED" to KillCause.NONE,
            "USER_STOPPED" to KillCause.NONE,
            "OTHER" to KillCause.USER_SWIPE,
            "CRASH" to KillCause.NONE,
            "CRASH_NATIVE" to KillCause.NONE,
            "ANR" to KillCause.NONE,
            "EXIT_SELF" to KillCause.NONE
        )
        for ((reason, cause) in nonRestorableCases) {
            val vpnDenied = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = true,
                wasFirefoxActiveBeforeKill = false,
                recentRestoreTimestampsMs = emptyList(),
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals("Expected NONE for $reason/$cause", KillRestoreDecision.NONE, vpnDenied.decision)

            val fxDenied = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = false,
                wasFirefoxActiveBeforeKill = true,
                recentRestoreTimestampsMs = emptyList(),
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals("Expected NONE for FX $reason/$cause", KillRestoreDecision.NONE, fxDenied.decision)
        }
    }

    @Test
    fun k2_sharedBackoffAcrossSystemAndOemKillsWithPackageUpdatedExemption() {
        val now = 1_760_000_000_000L

        // 3 restores within 10 minutes blocks LOW_MEMORY, SYSTEM_EMPTY, and OEM_CLEANER
        val threeRestores = listOf(now - 9L * 60_000L, now - 5L * 60_000L, now - 90_000L)
        for ((reason, cause) in listOf(
            "LOW_MEMORY" to KillCause.OTHER,
            "OTHER" to KillCause.SYSTEM_EMPTY,
            "OTHER" to KillCause.OEM_CLEANER
        )) {
            val blocked = ProcessExitTracker.evaluateKillRestore(
                prevExitReasonName = reason,
                killCause = cause,
                wasVpnActiveBeforeKill = true,
                wasFirefoxActiveBeforeKill = false,
                recentRestoreTimestampsMs = threeRestores,
                recentKillTimestampsMs = emptyList(),
                nowMs = now
            )
            assertEquals(KillRestoreDecision.BLOCKED_BACKOFF, blocked.decision)
        }

        // 2 consecutive kills within 2 minutes also triggers BLOCKED_BACKOFF
        val rapidKills = listOf(now - 40_000L, now - 5_000L)
        val rapidBlocked = ProcessExitTracker.evaluateKillRestore(
            prevExitReasonName = "LOW_MEMORY",
            killCause = KillCause.OTHER,
            wasVpnActiveBeforeKill = true,
            wasFirefoxActiveBeforeKill = false,
            recentRestoreTimestampsMs = listOf(now - 40_000L),
            recentKillTimestampsMs = rapidKills,
            nowMs = now
        )
        assertEquals(KillRestoreDecision.BLOCKED_BACKOFF, rapidBlocked.decision)

        // PACKAGE_UPDATED is exempt from both 3-in-10m and rapid-kill backoffs
        val pkgUpdatedEval = ProcessExitTracker.evaluateKillRestore(
            prevExitReasonName = "PACKAGE_UPDATED",
            killCause = KillCause.NONE,
            wasVpnActiveBeforeKill = true,
            wasFirefoxActiveBeforeKill = false,
            recentRestoreTimestampsMs = threeRestores,
            recentKillTimestampsMs = rapidKills,
            nowMs = now
        )
        assertEquals(KillRestoreDecision.START, pkgUpdatedEval.decision)
        assertEquals("PACKAGE_UPDATED", pkgUpdatedEval.causeTag)

        // Backoff tracking classification helper matches spec
        assertTrue(ProcessExitTracker.isBackoffTrackedKill("LOW_MEMORY", KillCause.OTHER))
        assertTrue(ProcessExitTracker.isBackoffTrackedKill("OTHER", KillCause.SYSTEM_EMPTY))
        assertTrue(ProcessExitTracker.isBackoffTrackedKill("OTHER", KillCause.OEM_CLEANER))
        assertFalse(ProcessExitTracker.isBackoffTrackedKill("PACKAGE_UPDATED", KillCause.NONE))
        assertFalse(ProcessExitTracker.isBackoffTrackedKill("USER_REQUESTED", KillCause.NONE))
        assertFalse(ProcessExitTracker.isBackoffTrackedKill("OTHER", KillCause.USER_SWIPE))
    }

    @Test
    fun k1_k3_reasonMappingAndRestoreAfterKillLogFormat() {
        assertEquals("LOW_MEMORY", ProcessExitTracker.mapExitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("USER_REQUESTED", ProcessExitTracker.mapExitReasonName(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals("USER_STOPPED", ProcessExitTracker.mapExitReasonName(ApplicationExitInfo.REASON_USER_STOPPED))
        assertEquals("PACKAGE_UPDATED", ProcessExitTracker.mapExitReasonName(16))

        assertEquals(
            "RestoreAfterKill cause=OEM_CLEANER path=app_start result=started ms=342",
            ProcessExitTracker.formatRestoreAfterKillLog("OEM_CLEANER", "app_start", "started", 342L)
        )
        assertEquals(
            "RestoreAfterKill cause=LOW_MEMORY path=notification result=blocked ms=0",
            ProcessExitTracker.formatRestoreAfterKillLog("LOW_MEMORY", "notification", "blocked", 0L)
        )
    }
}
