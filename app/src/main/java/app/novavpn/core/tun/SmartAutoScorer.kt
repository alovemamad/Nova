package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.SmartAutoRouteScore
import app.novavpn.domain.model.VpnProfile
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

data class SmartAutoCandidate(
    val route: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean = true,
    val tlsFragment: Boolean = false
) {
    val label: String
        get() = when (route) {
            RouteChain.AETHER -> {
                val carrier = when (protocol) {
                    AetherProtocol.MASQUE, AetherProtocol.WARP_IN_MASQUE, AetherProtocol.MASQUE_IN_MASQUE ->
                        if (masqueOverH2) {
                            if (tlsFragment) "H2+Frag" else "H2"
                        } else {
                            "H3"
                        }
                    AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP -> "WG"
                }
                "AETHER/${protocol.name}/$carrier"
            }
            else -> route.name
        }

    fun matches(score: SmartAutoRouteScore): Boolean =
        score.route == route &&
            score.protocol == protocol &&
            score.masqueOverH2 == masqueOverH2 &&
            score.tlsFragment == tlsFragment
}

/**
 * Pure per-network Smart Auto candidate scoring, 24h decay, 3-failure/30-min demotion,
 * and degradation detection for candidate ordering (never includes Tor ahead of non-Tor).
 */
object SmartAutoScorer {
    const val HALF_LIFE_MS = 24L * 60L * 60L * 1000L
    const val DEMOTION_DURATION_MS = 30L * 60L * 1000L
    const val FAILURES_BEFORE_DEMOTION = 3

    private val TOR_ROUTES = setOf(RouteChain.TOR_ONLY, RouteChain.AETHER_TOR, RouteChain.TOR_REVERSE)

    fun buildCandidatePool(
        profile: VpnProfile,
        hasPsiphon: Boolean,
        hasTor: Boolean
    ): List<SmartAutoCandidate> {
        val list = mutableListOf<SmartAutoCandidate>()
        // 1. MASQUE-H2
        list += SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            tlsFragment = profile.tlsFragment
        )
        // 2. MASQUE-H3
        list += SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            tlsFragment = false
        )
        // 3. WireGuard
        list += SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.WIREGUARD,
            masqueOverH2 = false,
            tlsFragment = false
        )

        if (hasPsiphon) {
            // 4. Aether+Psiphon
            list += SmartAutoCandidate(
                route = RouteChain.AETHER_PSIPHON,
                protocol = AetherProtocol.WARP_IN_MASQUE,
                masqueOverH2 = profile.masqueOverH2,
                tlsFragment = profile.tlsFragment
            )
            // 5. Psiphon only
            list += SmartAutoCandidate(
                route = RouteChain.PSIPHON_ONLY,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                tlsFragment = false
            )
        }
        if (hasTor) {
            // 6. Tor only
            list += SmartAutoCandidate(
                route = RouteChain.TOR_ONLY,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                tlsFragment = false
            )
        }
        return list.distinct()
    }

    fun isDemoted(score: SmartAutoRouteScore?, nowMs: Long): Boolean =
        score != null && score.demotedUntilMs > nowMs

    fun computeScore(record: SmartAutoRouteScore?, nowMs: Long): Double {
        if (record == null) return 250.0
        if (isDemoted(record, nowMs)) return -10_000.0 - (record.consecutiveFailures * 100.0)

        val connectPenalty = (record.connectTimeMs.coerceIn(0L, 15_000L) / 25.0)
        val latencyPenalty = (record.probeLatencyMs.coerceIn(0, 5_000) / 5.0)
        val rawQuality = (1000.0 - connectPenalty - latencyPenalty).coerceAtLeast(120.0)

        val ageMs = (nowMs - record.lastSuccessMs).coerceAtLeast(0L)
        val decayWeight = if (record.lastSuccessMs > 0L) {
            exp(-ln(2.0) * (ageMs.toDouble() / HALF_LIFE_MS.toDouble()))
        } else {
            0.35
        }
        val failurePenalty = record.consecutiveFailures * 220.0
        return (rawQuality * (0.35 + 0.65 * decayWeight)) - failurePenalty
    }

    fun rankCandidates(
        pool: List<SmartAutoCandidate>,
        scoresForNetwork: List<SmartAutoRouteScore>,
        nowMs: Long
    ): List<SmartAutoCandidate> {
        return pool.sortedWith(
            compareByDescending<SmartAutoCandidate> { cand ->
                val rec = scoresForNetwork.firstOrNull { cand.matches(it) }
                val base = computeScore(rec, nowMs)
                val workedCleanly = rec != null && rec.lastSuccessMs > 0L && rec.consecutiveFailures == 0 && !isDemoted(rec, nowMs)
                when {
                    workedCleanly && cand.route !in TOR_ROUTES -> base + 1_000.0
                    workedCleanly -> base + 500.0
                    cand.route in TOR_ROUTES && !isDemoted(rec, nowMs) -> base - 800.0
                    else -> base
                }
            }.thenBy { cand ->
                val rec = scoresForNetwork.firstOrNull { cand.matches(it) }
                val workedCleanly = rec != null && rec.lastSuccessMs > 0L && rec.consecutiveFailures == 0 && !isDemoted(rec, nowMs)
                if (cand.route in TOR_ROUTES && !workedCleanly) 1 else 0
            }
        )
    }

    fun selectBestNonDemotedFastCandidate(
        rankedPool: List<SmartAutoCandidate>,
        scoresForNetwork: List<SmartAutoRouteScore>,
        nowMs: Long
    ): SmartAutoCandidate? {
        return rankedPool.firstOrNull { cand ->
            if (cand.route in TOR_ROUTES) return@firstOrNull false
            val rec = scoresForNetwork.firstOrNull { cand.matches(it) }
            rec != null && !isDemoted(rec, nowMs) && rec.lastSuccessMs > 0L && rec.consecutiveFailures == 0
        }
    }

    /**
     * Selects up to 2 non-Tor candidates to race in parallel.
     * Tor routes are NEVER started inside the parallel race.
     */
    fun selectRacePair(
        rankedPool: List<SmartAutoCandidate>,
        scoresForNetwork: List<SmartAutoRouteScore>,
        excludeCandidate: SmartAutoCandidate?,
        nowMs: Long
    ): List<SmartAutoCandidate> {
        val eligibleNonTor = rankedPool.filter { cand ->
            cand.route !in TOR_ROUTES && cand != excludeCandidate
        }
        val nonDemoted = eligibleNonTor.filter { cand ->
            !isDemoted(scoresForNetwork.firstOrNull { cand.matches(it) }, nowMs)
        }
        val ordered = if (nonDemoted.isNotEmpty()) {
            nonDemoted + eligibleNonTor.filterNot { it in nonDemoted }
        } else {
            eligibleNonTor
        }
        return ordered.take(2)
    }

    fun selectTorFallbacks(rankedPool: List<SmartAutoCandidate>): List<SmartAutoCandidate> =
        rankedPool.filter { it.route in TOR_ROUTES }

    fun isDegraded(
        measuredProbeLatencyMs: Int?,
        storedScore: SmartAutoRouteScore?,
        nowMs: Long
    ): Boolean {
        if (storedScore != null && isDemoted(storedScore, nowMs)) return true
        if (measuredProbeLatencyMs == null) return false
        if (measuredProbeLatencyMs >= 8_000) return true
        if (storedScore != null && storedScore.sampleCount >= 3 && storedScore.probeLatencyMs > 0) {
            val threshold = maxOf(storedScore.probeLatencyMs * 3, storedScore.probeLatencyMs + 900)
            if (measuredProbeLatencyMs > threshold) return true
        }
        return false
    }

    fun recordSuccess(
        existing: List<SmartAutoRouteScore>,
        candidate: SmartAutoCandidate,
        connectTimeMs: Long,
        probeLatencyMs: Int,
        throughputKbps: Int = 0,
        nowMs: Long
    ): List<SmartAutoRouteScore> {
        val prev = existing.firstOrNull { candidate.matches(it) }
        val updated = SmartAutoRouteScore(
            route = candidate.route,
            protocol = candidate.protocol,
            masqueOverH2 = candidate.masqueOverH2,
            tlsFragment = candidate.tlsFragment,
            lastSuccessMs = nowMs,
            connectTimeMs = connectTimeMs.coerceAtLeast(1L),
            probeLatencyMs = probeLatencyMs.coerceAtLeast(1),
            throughputKbps = throughputKbps.coerceAtLeast(0),
            consecutiveFailures = 0,
            demotedUntilMs = 0L,
            sampleCount = (prev?.sampleCount ?: 0) + 1
        )
        return (existing.filterNot { candidate.matches(it) } + updated)
            .sortedByDescending { it.lastSuccessMs }
            .take(12)
    }

    fun recordFailure(
        existing: List<SmartAutoRouteScore>,
        candidate: SmartAutoCandidate,
        nowMs: Long
    ): List<SmartAutoRouteScore> {
        val prev = existing.firstOrNull { candidate.matches(it) }
        val failures = (prev?.consecutiveFailures ?: 0) + 1
        val demotedUntil = if (failures >= FAILURES_BEFORE_DEMOTION) {
            nowMs + DEMOTION_DURATION_MS
        } else {
            prev?.demotedUntilMs ?: 0L
        }
        val updated = (prev ?: SmartAutoRouteScore(
            route = candidate.route,
            protocol = candidate.protocol,
            masqueOverH2 = candidate.masqueOverH2,
            tlsFragment = candidate.tlsFragment
        )).copy(
            consecutiveFailures = failures,
            demotedUntilMs = demotedUntil
        )
        return (existing.filterNot { candidate.matches(it) } + updated).take(12)
    }

    fun recordImmediateDemotion(
        existing: List<SmartAutoRouteScore>,
        candidate: SmartAutoCandidate,
        nowMs: Long
    ): List<SmartAutoRouteScore> {
        val prev = existing.firstOrNull { candidate.matches(it) }
        val failures = maxOf((prev?.consecutiveFailures ?: 0) + 1, FAILURES_BEFORE_DEMOTION)
        val updated = (prev ?: SmartAutoRouteScore(
            route = candidate.route,
            protocol = candidate.protocol,
            masqueOverH2 = candidate.masqueOverH2,
            tlsFragment = candidate.tlsFragment
        )).copy(
            consecutiveFailures = failures,
            demotedUntilMs = nowMs + DEMOTION_DURATION_MS
        )
        return (existing.filterNot { candidate.matches(it) } + updated).take(12)
    }

    fun formatDecisionReason(
        winner: SmartAutoCandidate,
        modeLabel: String,
        score: Double,
        alternativesTried: List<String>
    ): String {
        val alts = if (alternativesTried.isEmpty()) "none" else alternativesTried.joinToString(", ")
        return "Smart Auto chose ${winner.label} ($modeLabel, score ${score.roundToInt()}); alternatives tried: $alts"
    }
}
