package app.novavpn.core.net.diag

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class UnifiedDiagnosticsRunnerTest {

    @Test
    fun `runner executes exact 5 steps and failing step does not stop later steps`() = runTest {
        var fakeTime = 1_000L
        val runner = UnifiedDiagnosticsRunner(totalBudgetMs = 30_000L, stepTimeoutMs = 8_000L, nowMs = { fakeTime })
        val executed = CopyOnWriteArrayList<UnifiedDiagStepId>()

        val executors: Map<UnifiedDiagStepId, suspend (Long) -> UnifiedDiagStepOutcome> = mapOf(
            UnifiedDiagStepId.CONNECTION_PERMS to {
                executed += UnifiedDiagStepId.CONNECTION_PERMS
                fakeTime += 200L
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "ok")
            },
            UnifiedDiagStepId.DNS_TLS_LOSS to {
                executed += UnifiedDiagStepId.DNS_TLS_LOSS
                fakeTime += 300L
                error("dns probe socket error")
            },
            UnifiedDiagStepId.NETWORK_PROFILE to {
                executed += UnifiedDiagStepId.NETWORK_PROFILE
                fakeTime += 200L
                UnifiedDiagStepOutcome(
                    status = UnifiedDiagStepStatus.WARN,
                    detail = "quic blocked",
                    findings = listOf(
                        UnifiedDiagFinding(
                            id = "f_h3",
                            stepId = UnifiedDiagStepId.NETWORK_PROFILE,
                            titleFa = "H3 مسدود",
                            causeFa = "QUIC روی شبکه مسدود است",
                            evidence = "quic=false",
                            measuredValue = "udp=0/4",
                            severity = UnifiedDiagStepStatus.WARN,
                            suggestedFixFa = "از H2 استفاده کنید"
                        )
                    )
                )
            },
            UnifiedDiagStepId.GATEWAY_SNI_SCAN to {
                executed += UnifiedDiagStepId.GATEWAY_SNI_SCAN
                fakeTime += 500L
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "gw ok")
            },
            UnifiedDiagStepId.SERVICE_REACHABILITY to {
                executed += UnifiedDiagStepId.SERVICE_REACHABILITY
                fakeTime += 100L
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "all ok")
            }
        )

        val result = runner.run(
            stepExecutors = executors,
            viaTunnel = true,
            previousLastRunMs = 500L,
            onProgress = {}
        )

        assertEquals(5, result.steps.size)
        assertEquals(UnifiedDiagStepId.CONNECTION_PERMS, executed.first())
        assertEquals(UnifiedDiagStepId.SERVICE_REACHABILITY, executed.last())
        assertTrue(executed.containsAll(UnifiedDiagStepId.entries))
        assertFalse(result.running)
        assertFalse(result.cancelled)
        assertEquals(UnifiedDiagStepStatus.FAIL, result.steps[1].status)
        assertEquals(UnifiedDiagStepStatus.PASS, result.steps[4].status)
        assertNotNull(result.summary)
        assertEquals(UnifiedDiagStepStatus.FAIL, result.summary!!.severity)
        assertEquals(2_300L, result.lastRunTimestampMs)
    }

    @Test
    fun `independent network steps run concurrently with per-step timeout cap`() = runTest {
        val runner = UnifiedDiagnosticsRunner(totalBudgetMs = 30_000L, stepTimeoutMs = 200L)
        val started = CopyOnWriteArrayList<String>()
        val executors: Map<UnifiedDiagStepId, suspend (Long) -> UnifiedDiagStepOutcome> = mapOf(
            UnifiedDiagStepId.CONNECTION_PERMS to {
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "ok")
            },
            UnifiedDiagStepId.DNS_TLS_LOSS to {
                started += "dns"
                delay(150L)
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "dns ok")
            },
            UnifiedDiagStepId.NETWORK_PROFILE to {
                started += "prof"
                delay(500L) // exceeds 200ms step timeout cap
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "late")
            },
            UnifiedDiagStepId.GATEWAY_SNI_SCAN to {
                started += "scan"
                delay(150L)
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "scan ok")
            }
        )
        val result = runner.run(executors, viaTunnel = false, onProgress = {})
        assertEquals(UnifiedDiagStepStatus.PASS, result.steps[1].status)
        assertEquals(UnifiedDiagStepStatus.WARN, result.steps[2].status)
        assertEquals(UnifiedDiagStepStatus.PASS, result.steps[3].status)
    }

    @Test
    fun `runner skips remaining steps once budget expires`() = runTest {
        var fakeTime = 0L
        val runner = UnifiedDiagnosticsRunner(totalBudgetMs = 1_000L, nowMs = { fakeTime })
        val executors: Map<UnifiedDiagStepId, suspend (Long) -> UnifiedDiagStepOutcome> = mapOf(
            UnifiedDiagStepId.CONNECTION_PERMS to {
                fakeTime += 1_200L
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "done")
            },
            UnifiedDiagStepId.DNS_TLS_LOSS to {
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "should skip")
            }
        )
        val result = runner.run(executors, viaTunnel = false, onProgress = {})
        assertEquals(UnifiedDiagStepStatus.PASS, result.steps[0].status)
        assertEquals(UnifiedDiagStepStatus.SKIPPED, result.steps[1].status)
    }

    @Test
    fun `cancellation marks remaining steps cancelled neutrally and preserves previous timestamp`() = runTest {
        val runner = UnifiedDiagnosticsRunner(totalBudgetMs = 30_000L, nowMs = { 5_000L })
        val executors: Map<UnifiedDiagStepId, suspend (Long) -> UnifiedDiagStepOutcome> = mapOf(
            UnifiedDiagStepId.CONNECTION_PERMS to {
                UnifiedDiagStepOutcome(UnifiedDiagStepStatus.PASS, "ok")
            },
            UnifiedDiagStepId.DNS_TLS_LOSS to {
                throw CancellationException("user cancelled")
            }
        )
        val result = runner.run(
            stepExecutors = executors,
            viaTunnel = false,
            previousLastRunMs = 1_234L,
            onProgress = {}
        )
        assertTrue(result.cancelled)
        assertEquals(1_234L, result.lastRunTimestampMs)
        assertEquals(UnifiedDiagStepStatus.PASS, result.steps[0].status)
        assertEquals(UnifiedDiagStepStatus.CANCELLED, result.steps[1].status)
        assertEquals(UnifiedDiagStepStatus.CANCELLED, result.steps[4].status)
        assertEquals(UnifiedDiagStepStatus.CANCELLED, result.summary?.severity)
    }

    @Test
    fun `summary builder prioritizes FAIL finding over WARN finding and healthy returns PASS`() {
        val warnFinding = UnifiedDiagFinding(
            id = "w",
            stepId = UnifiedDiagStepId.NETWORK_PROFILE,
            titleFa = "هشدار",
            causeFa = "علت هشدار",
            evidence = "",
            measuredValue = "",
            severity = UnifiedDiagStepStatus.WARN,
            suggestedFixFa = "پیشنهاد هشدار"
        )
        val failFinding = UnifiedDiagFinding(
            id = "f",
            stepId = UnifiedDiagStepId.DNS_TLS_LOSS,
            titleFa = "خطا",
            causeFa = "DNS آلوده است",
            evidence = "",
            measuredValue = "",
            severity = UnifiedDiagStepStatus.FAIL,
            suggestedFixFa = "از DNS درون تونل استفاده کنید"
        )
        val steps = UnifiedDiagStepId.entries.map { UnifiedDiagStepState(it, status = UnifiedDiagStepStatus.PASS) }
        val failSummary = UnifiedDiagnosticsSummaryBuilder.build(steps, listOf(warnFinding, failFinding))
        assertEquals(UnifiedDiagStepStatus.FAIL, failSummary.severity)
        assertEquals("DNS آلوده است", failSummary.mainProblemFa)

        val healthy = UnifiedDiagnosticsSummaryBuilder.build(steps, emptyList())
        assertEquals(UnifiedDiagStepStatus.PASS, healthy.severity)
    }
}
