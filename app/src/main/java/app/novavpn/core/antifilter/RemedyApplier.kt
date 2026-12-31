package app.novavpn.core.antifilter

import app.novavpn.data.log.LogRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Snapshot of temporary attempt state that [RemedyApplier] saves and restores on rollback.
 * Never overwrites saved user profiles, country, or custom SNI unless the user explicitly saves.
 */
data class AttemptState(
    val masqueOverH2: Boolean = true,
    val usePsiphon: Boolean = false,
    val gatewayEndpoint: String = "",
    val sni: String = "",
    val routeName: String = "",
    val protocolName: String = "",
    val useInTunnelDns: Boolean = false,
    val mtu: Int = 1500,
    val ipv6Enabled: Boolean = false,
    val preferH2V6: Boolean = false,
    val skipWireGuard: Boolean = false,
    val h3Skipped6h: Boolean = false,
    val exitCountry: String = ""
) {
    fun withRemedy(remedy: Remedy): AttemptState = when (remedy.kind) {
        RemedyKind.SWITCH_H2_PSIPHON -> copy(
            masqueOverH2 = true,
            usePsiphon = remedy.params["usePsiphon"]?.toBooleanStrictOrNull() ?: usePsiphon,
            h3Skipped6h = true
        )
        RemedyKind.SWITCH_GATEWAY -> copy(
            gatewayEndpoint = remedy.params["endpoint"].orEmpty().ifBlank { gatewayEndpoint }
        )
        RemedyKind.SWITCH_SNI -> copy(
            sni = remedy.params["sni"].orEmpty().ifBlank { sni }
        )
        RemedyKind.FALLBACK_ROUTE -> copy(
            masqueOverH2 = remedy.params["masqueOverH2"]?.toBooleanStrictOrNull() ?: masqueOverH2,
            usePsiphon = remedy.params["usePsiphon"]?.toBooleanStrictOrNull() ?: usePsiphon,
            routeName = remedy.params["route"].orEmpty().ifBlank { routeName },
            protocolName = remedy.params["protocol"].orEmpty().ifBlank { protocolName },
            exitCountry = remedy.params["country"].orEmpty().ifBlank { exitCountry }
        )
        RemedyKind.USE_IN_TUNNEL_DNS -> copy(useInTunnelDns = true)
        RemedyKind.SET_MTU -> copy(
            mtu = remedy.params["mtu"]?.toIntOrNull()?.takeIf { it in 576..1500 } ?: mtu
        )
        RemedyKind.DISABLE_IPV6 -> copy(ipv6Enabled = false)
        RemedyKind.PREFER_H2_V6 -> copy(preferH2V6 = true, ipv6Enabled = true)
        RemedyKind.SKIP_WIREGUARD -> copy(skipWireGuard = true)
        RemedyKind.ENABLE_HANDSHAKE_VIA -> copy(
            masqueOverH2 = false,
            usePsiphon = true,
            h3Skipped6h = false,
            exitCountry = remedy.params["country"].orEmpty().ifBlank { "US" }
        )
    }
}

/**
 * Callback hooks wired by the service/orchestrator or faked in unit tests.
 */
interface RemedyExecutor {
    suspend fun applyAndReconnect(candidateState: AttemptState): Boolean
    suspend fun verifyTunnelTraffic(): Result<Int>
    suspend fun rollback(previousState: AttemptState)
}

/**
 * X1.3 RemedyApplier:
 * - Applies one remedy at a time as temporary attempt state
 * - Reconnects via the normal orchestrator hook and verifies real tunnel traffic
 * - On success: keeps state + records positive entry in [AntiFilterStore]
 * - On failure: rolls back to the exact previous state + tries next remedy
 * - Hard budgets: max 4 remedies, max 60s total, fully cancellable (cancel is neutral)
 */
class RemedyApplier(
    private val store: AntiFilterStore,
    private val executor: RemedyExecutor,
    private val maxRemedies: Int = DEFAULT_MAX_REMEDIES,
    private val totalBudgetMs: Long = DEFAULT_TOTAL_BUDGET_MS,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    suspend fun applyFirstWorking(
        scope: AntiFilterScopeKey,
        initialState: AttemptState,
        remedies: List<Remedy>,
        routeConfigKey: String = "",
        skipNegativeLearning: Boolean = false
    ): RemedyRunSummary {
        val startedAt = nowMs()
        val attempts = mutableListOf<AntiFilterAttemptLog>()
        val bounded = remedies.take(maxRemedies.coerceIn(1, DEFAULT_MAX_REMEDIES))
        if (bounded.isEmpty()) {
            LogRepository.i(LOG_TAG, "Remedy applied=none persisted=none lockChanged=false")
            return RemedyRunSummary(totalDurationMs = (nowMs() - startedAt).coerceAtLeast(0L))
        }

        var rolledBack = false
        try {
            val completed = withTimeoutOrNull(totalBudgetMs) {
                for (remedy in bounded) {
                    val stepStart = nowMs()
                    val candidate = initialState.withRemedy(remedy)
                    val connected = try {
                        executor.applyAndReconnect(candidate)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        LogRepository.w(LOG_TAG, "cause=${remedy.cause} remedy=${remedy.kind} result=remedy failed (reconnect_error) ms=${nowMs() - stepStart} err=${t.message}")
                        false
                    }
                    if (!connected) {
                        val ms = (nowMs() - stepStart).coerceAtLeast(0L)
                        if (isInstantKnowledgeBaseSkip(remedy, ms)) {
                            attempts.add(
                                AntiFilterAttemptLog(
                                    remedy.cause,
                                    remedy.kind,
                                    "skipped",
                                    ms,
                                    "instant_kb_not_tested"
                                )
                            )
                            LogRepository.i(
                                LOG_TAG,
                                "cause=${remedy.cause} remedy=${remedy.kind} result=skipped (instant_kb_not_tested) ms=$ms evidence=${remedy.evidence}"
                            )
                            continue
                        }
                        executor.rollback(initialState)
                        rolledBack = true
                        if (!skipNegativeLearning) {
                            store.recordOutcome(scope, remedy, worked = false, routeConfigKey = routeConfigKey)
                        }
                        attempts.add(AntiFilterAttemptLog(remedy.cause, remedy.kind, "remedy failed", ms, "connect_failed"))
                        LogRepository.i(LOG_TAG, "Remedy rolled back cause=${remedy.cause} remedy=${remedy.kind} reason=connect_failed evidence=${remedy.evidence}")
                        LogRepository.i(LOG_TAG, "cause=${remedy.cause} remedy=${remedy.kind} result=remedy failed (connect_failed) ms=$ms evidence=${remedy.evidence}")
                        LogRepository.i(LOG_TAG, "Remedy applied=none persisted=none lockChanged=false")
                        continue
                    }
                    val verify = try {
                        executor.verifyTunnelTraffic()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        Result.failure(t)
                    }
                    val ms = (nowMs() - stepStart).coerceAtLeast(0L)
                    if (verify.isSuccess) {
                        val latencyMs = verify.getOrNull()
                        store.recordOutcome(scope, remedy, worked = true, routeConfigKey = routeConfigKey)
                        attempts.add(AntiFilterAttemptLog(remedy.cause, remedy.kind, "ok", ms, "latency=${latencyMs}ms"))
                        LogRepository.i(LOG_TAG, "cause=${remedy.cause} remedy=${remedy.kind} result=ok ms=$ms evidence=${remedy.evidence}")
                        LogRepository.i(LOG_TAG, "Remedy applied=${remedy.kind} persisted=knowledge_base lockChanged=false evidence=${remedy.evidence}")
                        return@withTimeoutOrNull RemedyRunSummary(
                            appliedRemedy = remedy,
                            succeeded = true,
                            rolledBack = false,
                            totalDurationMs = (nowMs() - startedAt).coerceAtLeast(0L),
                            attempts = attempts,
                            verifyLatencyMs = latencyMs
                        )
                    } else {
                        executor.rollback(initialState)
                        rolledBack = true
                        if (!skipNegativeLearning) {
                            store.recordOutcome(scope, remedy, worked = false, routeConfigKey = routeConfigKey)
                        }
                        attempts.add(
                            AntiFilterAttemptLog(
                                remedy.cause,
                                remedy.kind,
                                "remedy failed",
                                ms,
                                verify.exceptionOrNull()?.message.orEmpty().ifBlank { "verify_failed" }
                            )
                        )
                        LogRepository.i(LOG_TAG, "Remedy rolled back cause=${remedy.cause} remedy=${remedy.kind} reason=verify_failed evidence=${remedy.evidence}")
                        LogRepository.i(LOG_TAG, "cause=${remedy.cause} remedy=${remedy.kind} result=remedy failed (verify_failed) ms=$ms evidence=${remedy.evidence}")
                        LogRepository.i(LOG_TAG, "Remedy applied=none persisted=none lockChanged=false")
                    }
                }
                null
            }
            if (completed != null) return completed
        } catch (ce: CancellationException) {
            // Cancellation is neutral: full rollback of temporary state, never record negative learning
            withContext(NonCancellable) {
                runCatching { executor.rollback(initialState) }
            }
            LogRepository.i(LOG_TAG, "Remedy rolled back reason=cancelled lockChanged=false")
            LogRepository.i(LOG_TAG, "result=cancelled ms=${nowMs() - startedAt} lockChanged=false")
            LogRepository.i(LOG_TAG, "Remedy applied=none persisted=none lockChanged=false")
            throw ce
        }

        LogRepository.i(LOG_TAG, "Remedy applied=none persisted=none lockChanged=false")
        return RemedyRunSummary(
            appliedRemedy = null,
            succeeded = false,
            rolledBack = rolledBack,
            totalDurationMs = (nowMs() - startedAt).coerceAtLeast(0L),
            attempts = attempts
        )
    }

    companion object {
        const val LOG_TAG = "AntiFilter"
        const val DEFAULT_MAX_REMEDIES = 4
        const val DEFAULT_TOTAL_BUDGET_MS = 60_000L
        const val INSTANT_KB_SKIP_THRESHOLD_MS = 50L

        fun isInstantKnowledgeBaseSkip(remedy: Remedy, durationMs: Long): Boolean {
            if (durationMs > INSTANT_KB_SKIP_THRESHOLD_MS) return false
            val ev = remedy.evidence.lowercase()
            return ev.startsWith("knowledge_base_") ||
                ev.startsWith("kb_") ||
                ev.contains("evidence_only")
        }
    }
}
