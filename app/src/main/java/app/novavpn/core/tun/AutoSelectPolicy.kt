package app.novavpn.core.tun

import app.novavpn.domain.model.VpnProfile

/**
 * Hysteresis-driven Auto-Select policy inspired by ZedSecure's AutoSelectConfig (NOVA-ROUND6 R6-a/b, R8-2).
 * Prevents flapping by requiring candidates to be at least 30% faster before switching,
 * and never switches away from a healthy member during active downloads.
 */
data class AutoSelectConfig(
    val probeTimeoutMs: Long = 5_000L,
    val activeCheckIntervalMs: Long = 30_000L,
    val fullSweepIntervalMs: Long = 10L * 60L * 1_000L,
    val switchMarginRatio: Double = 0.30, // candidate must be >= 30% faster
    val excludedCountries: Set<String> = emptySet(),
    val maxFailoverAttempts: Int = 3
)

object AutoSelectPolicy {

    /**
     * Filters out profiles whose explicit exit country is excluded by [config].
     */
    fun eligibleCandidates(
        profiles: List<VpnProfile>,
        config: AutoSelectConfig = AutoSelectConfig()
    ): List<VpnProfile> {
        if (config.excludedCountries.isEmpty()) return profiles
        val excludedUpper = config.excludedCountries.map { it.trim().uppercase() }.toSet()
        return profiles.filter { prof ->
            val via = prof.effectiveExitCountry.trim().uppercase()
            val psiphon = prof.psiphonRegion.trim().uppercase()
            (via.isEmpty() || via == "AUTO" || via !in excludedUpper) &&
                (psiphon.isEmpty() || psiphon == "AUTO" || psiphon !in excludedUpper)
        }
    }

    /**
     * Returns true if switching from [currentLatencyMs] to [candidateLatencyMs] clears
     * the hysteresis margin (default 30% faster).
     */
    fun shouldSwitchForSpeed(
        currentLatencyMs: Long?,
        candidateLatencyMs: Long?,
        hasActiveDownload: Boolean,
        config: AutoSelectConfig = AutoSelectConfig()
    ): Boolean {
        if (hasActiveDownload) return false
        if (candidateLatencyMs == null || candidateLatencyMs <= 0L) return false
        if (currentLatencyMs == null || currentLatencyMs <= 0L) return true
        val threshold = currentLatencyMs.toDouble() * (1.0 - config.switchMarginRatio.coerceIn(0.05, 0.80))
        return candidateLatencyMs.toDouble() <= threshold
    }

    /**
     * Selects the fastest healthy candidate that isn't [failedProfileId],
     * respecting [config.excludedCountries] and [config.maxFailoverAttempts].
     */
    fun pickFailoverCandidate(
        profiles: List<VpnProfile>,
        probeLatenciesMs: Map<String, Long>,
        failedProfileId: String,
        alreadyTriedIds: Set<String>,
        config: AutoSelectConfig = AutoSelectConfig()
    ): VpnProfile? {
        if (alreadyTriedIds.size >= config.maxFailoverAttempts) return null
        val blocked = alreadyTriedIds + failedProfileId
        return eligibleCandidates(profiles, config)
            .filter { it.id !in blocked }
            .mapNotNull { profile ->
                val ms = probeLatenciesMs[profile.id] ?: return@mapNotNull null
                if (ms > 0L) profile to ms else null
            }
            .minByOrNull { it.second }
            ?.first
    }

    // -------------------------------------------------------------------------
    // E3: Short-memory candidate scoring (6h half-life decay + median time +
    // 1-in-10 exploration when the last successful connect was fast).
    // Never permanently removes any candidate.
    // -------------------------------------------------------------------------

    const val SCORE_HALF_LIFE_MS: Long = 6L * 60L * 60L * 1_000L // 6 hours
    const val EXPLORATION_INTERVAL: Int = 10
    const val FAST_CONNECT_THRESHOLD_MS: Long = 20_000L
    const val MAX_SUCCESS_SAMPLES: Int = 5

    data class CandidateKey(
        val networkKey: String,
        val requestedCountry: String,
        val carrier: String,
        val sni: String,
        val handshakeVia: String,
        val ipVersion: String = "",
        val variant: String = ""
    ) {
        fun id(): String {
            val base = listOf(
                networkKey.trim().lowercase(),
                requestedCountry.trim().uppercase().ifEmpty { "NONE" },
                carrier.trim().lowercase(),
                sni.trim().lowercase(),
                handshakeVia.trim().uppercase().ifEmpty { "NONE" }
            )
            return if (ipVersion.isBlank() && variant.isBlank()) {
                base.joinToString("|")
            } else {
                (base + listOf(
                    ipVersion.trim().lowercase().ifEmpty { "any" },
                    variant.trim().lowercase().ifEmpty { "default" }
                )).joinToString("|")
            }
        }
    }

    data class CandidateStats(
        val successWeight: Double = 0.0,
        val failureWeight: Double = 0.0,
        val lastUpdatedMs: Long = 0L,
        val lastAttemptMs: Long = 0L,
        val recentSuccessDurationsMs: List<Long> = emptyList()
    ) {
        fun decayedSuccess(nowMs: Long): Double = decay(successWeight, nowMs - lastUpdatedMs)
        fun decayedFailure(nowMs: Long): Double = decay(failureWeight, nowMs - lastUpdatedMs)

        fun medianDurationMs(): Long? {
            if (recentSuccessDurationsMs.isEmpty()) return null
            val sorted = recentSuccessDurationsMs.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
        }

        private fun decay(value: Double, ageMs: Long): Double {
            if (value <= 0.0) return 0.0
            if (ageMs <= 0L) return value
            val halfLives = ageMs.toDouble() / SCORE_HALF_LIFE_MS.toDouble()
            return value * Math.pow(0.5, halfLives)
        }
    }

    data class CandidateScoreEvidence(
        val score: Double,
        val successRate: Double,
        val sampleCount: Double,
        val medianDurationMs: Long?,
        val explored: Boolean
    ) {
        fun formatCompact(): String {
            val ratePct = (successRate * 100.0).toInt()
            val medPart = medianDurationMs?.let { "${it}ms" } ?: "?"
            val expPart = if (explored) " explore=1" else ""
            return "score=${"%.2f".format(java.util.Locale.US, score)} rate=$ratePct% med=$medPart n=${"%.1f".format(java.util.Locale.US, sampleCount)}$expPart"
        }
    }

    private val candidateStatsMap = java.util.concurrent.ConcurrentHashMap<String, CandidateStats>()
    private val successCountByNetCountry = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private val lastSuccessDurationByNetCountry = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun netCountryKey(networkKey: String, requestedCountry: String): String =
        "${networkKey.trim().lowercase()}|${requestedCountry.trim().uppercase().ifEmpty { "NONE" }}"

    fun recordCandidateOutcome(
        key: CandidateKey,
        ok: Boolean,
        durationMs: Long,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val mapKey = key.id()
        candidateStatsMap.compute(mapKey) { _, prev ->
            val decOk = prev?.decayedSuccess(nowMs) ?: 0.0
            val decFail = prev?.decayedFailure(nowMs) ?: 0.0
            val nextDurations = if (ok && durationMs > 0L) {
                (prev?.recentSuccessDurationsMs.orEmpty() + durationMs).takeLast(MAX_SUCCESS_SAMPLES)
            } else {
                prev?.recentSuccessDurationsMs.orEmpty()
            }
            CandidateStats(
                successWeight = decOk + if (ok) 1.0 else 0.0,
                failureWeight = decFail + if (ok) 0.0 else 1.0,
                lastUpdatedMs = nowMs,
                lastAttemptMs = nowMs,
                recentSuccessDurationsMs = nextDurations
            )
        }
        if (ok) {
            val ncKey = netCountryKey(key.networkKey, key.requestedCountry)
            successCountByNetCountry.compute(ncKey) { _, prev -> (prev ?: 0) + 1 }
            if (durationMs > 0L) {
                lastSuccessDurationByNetCountry[ncKey] = durationMs
            }
        }
    }

    /**
     * Scores a candidate using decayed Bayesian-smoothed success rate (half-life 6h)
     * plus a speed bonus derived from median connect time.
     */
    fun scoreCandidate(
        key: CandidateKey,
        nowMs: Long = System.currentTimeMillis()
    ): CandidateScoreEvidence {
        val stats = candidateStatsMap[key.id()]
        val okW = stats?.decayedSuccess(nowMs) ?: 0.0
        val failW = stats?.decayedFailure(nowMs) ?: 0.0
        val total = okW + failW
        // Mild neutral prior (0.5) so untried candidates remain competitive without dominating proven ones.
        val smoothedRate = (okW + 0.5) / (total + 1.0)
        val medMs = stats?.medianDurationMs()
        val speedFactor = when {
            medMs == null || medMs <= 0L -> 1.0
            else -> (15_000.0 / (medMs.toDouble() + 10_000.0)).coerceIn(0.45, 1.35)
        }
        return CandidateScoreEvidence(
            score = smoothedRate * speedFactor,
            successRate = smoothedRate,
            sampleCount = total,
            medianDurationMs = medMs,
            explored = false
        )
    }

    /**
     * Ranks [candidates] by descending short-memory score.
     * On every [EXPLORATION_INTERVAL]th (1-in-10) successful connect, if the previous
     * successful connect was fast (<= [FAST_CONNECT_THRESHOLD_MS]), promotes the least-recently
     * tried candidate to index 0. Never drops any candidate.
     */
    fun rankCandidates(
        networkKey: String,
        requestedCountry: String,
        candidates: List<CandidateKey>,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<List<CandidateKey>, CandidateScoreEvidence?> {
        if (candidates.size <= 1) {
            val ev = candidates.firstOrNull()?.let { scoreCandidate(it, nowMs) }
            return candidates to ev
        }
        val scored = candidates.mapIndexed { idx, key ->
            Triple(idx, key, scoreCandidate(key, nowMs))
        }.sortedWith(
            compareByDescending<Triple<Int, CandidateKey, CandidateScoreEvidence>> { it.third.score }
                .thenBy { it.first }
        )

        val ncKey = netCountryKey(networkKey, requestedCountry)
        val successes = successCountByNetCountry[ncKey] ?: 0
        val lastFast = (lastSuccessDurationByNetCountry[ncKey] ?: Long.MAX_VALUE) <= FAST_CONNECT_THRESHOLD_MS
        val shouldExplore = successes > 0 && successes % EXPLORATION_INTERVAL == 0 && lastFast

        if (shouldExplore) {
            val staleCandidate = candidates.minByOrNull { candidateStatsMap[it.id()]?.lastAttemptMs ?: 0L }
            val topKey = scored.first().second
            if (staleCandidate != null && staleCandidate.id() != topKey.id()) {
                val reordered = listOf(staleCandidate) + scored.map { it.second }.filterNot { it.id() == staleCandidate.id() }
                val ev = scoreCandidate(staleCandidate, nowMs).copy(explored = true)
                return reordered to ev
            }
        }
        return scored.map { it.second } to scored.first().third
    }

    internal fun clearScoringForTests() {
        candidateStatsMap.clear()
        successCountByNetCountry.clear()
        lastSuccessDurationByNetCountry.clear()
    }
}
