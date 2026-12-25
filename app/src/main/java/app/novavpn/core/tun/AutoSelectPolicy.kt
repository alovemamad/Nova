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
}
