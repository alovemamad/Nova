package app.novavpn.core.net

import app.novavpn.domain.model.DiagnosticCheckId
import app.novavpn.domain.model.DiagnosticCheckStatus
import app.novavpn.domain.model.DiagnosticFixAction
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MasqueSniDiagnosticsTest {

    @Test
    fun `evaluateSniCandidates chooses first working fallback in priority order`() = runBlocking {
        val current = "chatgpt.com"
        // Simulate current blocked, discord.com and one.one.one.one reachable,
        // and one.one.one.one responds faster than discord.com.
        val eval = DiagnosticsEngine.evaluateSniCandidates(
            currentSni = current,
            candidates = VpnProfile.DIAGNOSTIC_SNI_CANDIDATES,
            perCandidateTimeoutMs = 1_500L,
            totalBudgetMs = 5_000L,
            maxConcurrency = 3
        ) { candidate ->
            when (candidate) {
                "one.one.one.one" -> {
                    delay(10L)
                    true
                }
                "discord.com" -> {
                    delay(80L)
                    true
                }
                else -> false
            }
        }

        assertFalse(eval.currentReachable)
        // Priority order in DIAGNOSTIC_SNI_CANDIDATES places discord.com before one.one.one.one
        assertEquals("discord.com", eval.workingFallbackSni)

        val rowFa = DiagnosticsEngine.buildSniDiagnosticRow(eval, 100L, isFa = true)
        assertEquals(DiagnosticCheckId.MASQUE_SNI, rowFa.id)
        assertEquals(DiagnosticCheckStatus.FAIL, rowFa.status)
        assertEquals("SNI روی این شبکه مسدود است", rowFa.summary)
        assertEquals(DiagnosticFixAction.REPLACE_BLOCKED_SNI, rowFa.fixAction)
        assertEquals("discord.com", rowFa.fixValue)
    }

    @Test
    fun `evaluateSniCandidates respects max concurrency and returns OK when current works`() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)

        val eval = DiagnosticsEngine.evaluateSniCandidates(
            currentSni = "chatgpt.com",
            candidates = VpnProfile.DIAGNOSTIC_SNI_CANDIDATES,
            perCandidateTimeoutMs = 1_500L,
            totalBudgetMs = 5_000L,
            maxConcurrency = 3
        ) { candidate ->
            val cur = active.incrementAndGet()
            peak.updateAndGet { prev -> maxOf(prev, cur) }
            delay(30L)
            active.decrementAndGet()
            candidate == "chatgpt.com"
        }

        assertTrue(peak.get() <= 3)
        assertTrue(eval.currentReachable)
        assertNull(eval.workingFallbackSni)

        val row = DiagnosticsEngine.buildSniDiagnosticRow(eval, 45L, isFa = true)
        assertEquals(DiagnosticCheckStatus.OK, row.status)
        assertEquals(DiagnosticFixAction.NONE, row.fixAction)
    }

    @Test
    fun `evaluateSniCandidates falls back to manual action and keeps default chatgpt when all fail`() = runBlocking {
        val eval = DiagnosticsEngine.evaluateSniCandidates(
            currentSni = "auto",
            candidates = VpnProfile.DIAGNOSTIC_SNI_CANDIDATES,
            perCandidateTimeoutMs = 250L,
            totalBudgetMs = 3_000L,
            maxConcurrency = 3
        ) {
            false
        }

        assertEquals(VpnProfile.DEFAULT_MASQUE_SNI, eval.currentSni)
        assertFalse(eval.currentReachable)
        assertNull(eval.workingFallbackSni)

        val rowFa = DiagnosticsEngine.buildSniDiagnosticRow(eval, 300L, isFa = true)
        assertEquals(DiagnosticCheckStatus.FAIL, rowFa.status)
        assertEquals("نیاز به اقدام دستی", rowFa.summary)
        assertEquals(DiagnosticFixAction.MANUAL, rowFa.fixAction)
        assertNull(rowFa.fixValue)
    }
}
