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
    val tlsFragment: Boolean = false,
    val handshakeVia: String = ""
) {
    val label: String
        get() = when (route) {
            RouteChain.AETHER -> {
                val carrier = when (protocol) {
                    AetherProtocol.MASQUE, AetherProtocol.WARP_IN_MASQUE, AetherProtocol.MASQUE_IN_MASQUE ->
                        if (masqueOverH2) {
                            if (tlsFragment) "H2+Frag" else "H2"
                        } else {
                            if (handshakeVia.isNotBlank()) "H3+via($handshakeVia)" else "H3"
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

enum class SampleConfidence {
    LOW,
    MEDIUM,
    HIGH
}

/**
 * Pure per-network Smart Auto candidate scoring, 24h decay, 3-failure/30-min demotion,
 * switch hysteresis/cooldown, and degradation detection for candidate ordering
 * (never includes Tor ahead of non-Tor).
 */
object SmartAutoScorer {
    const val HALF_LIFE_MS = 24L * 60L * 60L * 1000L
    const val DEMOTION_DURATION_MS = 30L * 60L * 1000L
    const val FAILURES_BEFORE_DEMOTION = 3
    const val SWITCH_COOLDOWN_MS = 120_000L
    const val DEFAULT_HYSTERESIS_MARGIN = 120.0
    const val WG_SHORT_TIMEOUT_MS = 12_000L

    private val TOR_ROUTES = setOf(RouteChain.TOR_ONLY, RouteChain.AETHER_TOR, RouteChain.TOR_REVERSE)

    fun sampleConfidence(sampleCount: Int): SampleConfidence = when {
        sampleCount >= 5 -> SampleConfidence.HIGH
        sampleCount >= 2 -> SampleConfidence.MEDIUM
        else -> SampleConfidence.LOW
    }

    fun buildCandidatePool(
        profile: VpnProfile,
        hasPsiphon: Boolean,
        hasTor: Boolean,
        isH3Blocked: Boolean = false,
        skipWireGuard: Boolean = false,
        operatorId: app.novavpn.domain.model.OperatorId = app.novavpn.domain.model.OperatorId.AUTO,
        quicReachable: Boolean = false,
        preferH3WithVia: Boolean = false,
        handshakeViaCountry: String = "",
        isH3ViaBlocked: Boolean = false,
        wgDataPlaneVerified: Boolean = false
    ): List<SmartAutoCandidate> {
        val list = mutableListOf<SmartAutoCandidate>()
        val hasTwoLetterExit = MasqueFallbackLadder.isTwoLetterCountryCode(profile.exitCountryH3)
        val isIrancell = operatorId == app.novavpn.domain.model.OperatorId.IRANCELL
        val isMci = operatorId == app.novavpn.domain.model.OperatorId.MCI
        val effectiveVia = handshakeViaCountry.trim().uppercase()
            .takeIf { MasqueFallbackLadder.isTwoLetterCountryCode(it) }
            ?: profile.exitCountryH3.trim().uppercase().takeIf { MasqueFallbackLadder.isTwoLetterCountryCode(it) }
            ?: "US"

        val h3PlainCand = SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            tlsFragment = false,
            handshakeVia = ""
        )
        val h3ViaCand = SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.MASQUE,
            masqueOverH2 = false,
            tlsFragment = false,
            handshakeVia = effectiveVia
        )
        val h3Cand = h3PlainCand
        val h2Cand = if (hasTwoLetterExit && hasPsiphon) {
            SmartAutoCandidate(
                route = RouteChain.AETHER_PSIPHON,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                tlsFragment = profile.tlsFragment
            )
        } else {
            SmartAutoCandidate(
                route = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                tlsFragment = profile.tlsFragment
            )
        }
        val wgCand = SmartAutoCandidate(
            route = RouteChain.AETHER,
            protocol = AetherProtocol.WIREGUARD,
            masqueOverH2 = false,
            tlsFragment = false
        )

        when {
            isMci -> {
                // MCI: H3+handshake-via (if preferred/eligible or plain H3 blocked while QUIC open)
                // -> H3 plain (if not blocked) -> H2 -> WG LAST (WG first only if data-plane verified)
                if (wgDataPlaneVerified && !skipWireGuard) list += wgCand
                val addVia = hasPsiphon && !isH3ViaBlocked && (preferH3WithVia || (isH3Blocked && quicReachable))
                if (addVia) list += h3ViaCand
                if (!isH3Blocked) list += h3PlainCand
                if (!addVia && hasPsiphon && !isH3ViaBlocked && quicReachable) list += h3ViaCand
                list += h2Cand
                if (hasPsiphon) {
                    list += SmartAutoCandidate(
                        route = RouteChain.AETHER_PSIPHON,
                        protocol = AetherProtocol.WARP_IN_MASQUE,
                        masqueOverH2 = true,
                        tlsFragment = profile.tlsFragment
                    )
                }
                if (!wgDataPlaneVerified && !skipWireGuard) list += wgCand
            }
            isIrancell -> {
                // Irancell: H3 first, then WireGuard right after first H3 attempt, then H2
                if (!isH3Blocked) list += h3Cand
                if (!skipWireGuard) list += wgCand
                list += h2Cand
                if (hasPsiphon) {
                    list += SmartAutoCandidate(
                        route = RouteChain.AETHER_PSIPHON,
                        protocol = AetherProtocol.WARP_IN_MASQUE,
                        masqueOverH2 = hasTwoLetterExit || isH3Blocked,
                        tlsFragment = profile.tlsFragment
                    )
                }
            }
            hasTwoLetterExit && hasPsiphon && operatorId != app.novavpn.domain.model.OperatorId.RIGHTEL -> {
                if (!isH3Blocked) list += h3Cand
                list += h2Cand
                if (!skipWireGuard) list += wgCand
                list += SmartAutoCandidate(
                    route = RouteChain.AETHER_PSIPHON,
                    protocol = AetherProtocol.WARP_IN_MASQUE,
                    masqueOverH2 = true,
                    tlsFragment = profile.tlsFragment
                )
            }
            operatorId == app.novavpn.domain.model.OperatorId.RIGHTEL -> {
                // Rightel (quic=false, udp 2/4): H2 first, then H3 if viable, then Aether+Psiphon, WireGuard LATE
                list += h2Cand
                if (!isH3Blocked) list += h3Cand
                if (hasPsiphon) {
                    list += SmartAutoCandidate(
                        route = RouteChain.AETHER_PSIPHON,
                        protocol = AetherProtocol.WARP_IN_MASQUE,
                        masqueOverH2 = true,
                        tlsFragment = profile.tlsFragment
                    )
                }
                if (!skipWireGuard) list += wgCand
            }
            else -> {
                // Default: MASQUE-H2, MASQUE-H3 (if viable), WireGuard, Aether+Psiphon
                list += h2Cand
                if (!isH3Blocked) list += h3Cand
                if (!skipWireGuard) list += wgCand
                if (hasPsiphon) {
                    list += SmartAutoCandidate(
                        route = RouteChain.AETHER_PSIPHON,
                        protocol = AetherProtocol.WARP_IN_MASQUE,
                        masqueOverH2 = if (isH3Blocked) true else profile.masqueOverH2,
                        tlsFragment = profile.tlsFragment
                    )
                }
            }
        }

        if (hasPsiphon) {
            list += SmartAutoCandidate(
                route = RouteChain.PSIPHON_ONLY,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                tlsFragment = false
            )
        }
        if (hasTor) {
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
        val dnsPenalty = (record.dnsLatencyMs.coerceIn(0, 3_000) / 15.0)
        val stabilityBonus = (record.stabilitySeconds.coerceIn(0L, 1_800L) / 30.0)
        val confidenceBonus = record.sampleCount.coerceIn(0, 10) * 8.0
        val rawQuality = (1000.0 - connectPenalty - latencyPenalty - dnsPenalty + stabilityBonus + confidenceBonus)
            .coerceAtLeast(120.0)

        val ageMs = (nowMs - record.lastSuccessMs).coerceAtLeast(0L)
        val decayWeight = if (record.lastSuccessMs > 0L) {
            exp(-ln(2.0) * (ageMs.toDouble() / HALF_LIFE_MS.toDouble()))
        } else {
            0.35
        }
        val totalAttempts = record.totalSuccessCount + record.errorCount
        val errorRatioPenalty = if (totalAttempts >= 2 && record.errorCount > 0) {
            (record.errorCount.toDouble() / totalAttempts.toDouble()) * 250.0
        } else {
            0.0
        }
        val failurePenalty = (record.consecutiveFailures * 220.0) + errorRatioPenalty
        return (rawQuality * (0.35 + 0.65 * decayWeight)) - failurePenalty
    }

    fun shouldSwitchRoute(
        currentScore: SmartAutoRouteScore?,
        candidateScore: SmartAutoRouteScore?,
        nowMs: Long,
        hysteresisMargin: Double = DEFAULT_HYSTERESIS_MARGIN,
        cooldownMs: Long = SWITCH_COOLDOWN_MS
    ): Boolean {
        if (candidateScore == null || isDemoted(candidateScore, nowMs)) return false
        if (currentScore == null || isDemoted(currentScore, nowMs)) return true
        if (currentScore.lastSwitchedAtMs > 0L && (nowMs - currentScore.lastSwitchedAtMs) < cooldownMs) {
            return false
        }
        val currentVal = computeScore(currentScore, nowMs)
        val candidateVal = computeScore(candidateScore, nowMs)
        return (candidateVal - currentVal) >= hysteresisMargin
    }

    fun rankCandidates(
        pool: List<SmartAutoCandidate>,
        scoresForNetwork: List<SmartAutoRouteScore>,
        nowMs: Long,
        isH3Blocked: Boolean = false,
        isH3ViaBlocked: Boolean = false
    ): List<SmartAutoCandidate> {
        return pool.sortedWith(
            compareByDescending<SmartAutoCandidate> { cand ->
                val isH3Via = (!cand.masqueOverH2 && cand.protocol != AetherProtocol.WIREGUARD && cand.handshakeVia.isNotBlank())
                val isPlainH3 = (!cand.masqueOverH2 && cand.protocol != AetherProtocol.WIREGUARD && cand.handshakeVia.isBlank())
                if ((isPlainH3 && isH3Blocked) || (isH3Via && isH3ViaBlocked)) {
                    -20_000.0
                } else {
                    val rec = scoresForNetwork.firstOrNull { cand.matches(it) }
                    val base = computeScore(rec, nowMs)
                    val workedCleanly = rec != null && rec.lastSuccessMs > 0L && rec.consecutiveFailures == 0 && !isDemoted(rec, nowMs)
                    when {
                        workedCleanly && cand.route !in TOR_ROUTES -> base + 1_000.0
                        workedCleanly -> base + 500.0
                        cand.route in TOR_ROUTES && !isDemoted(rec, nowMs) -> base - 800.0
                        else -> base
                    }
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
        nowMs: Long,
        dnsLatencyMs: Int = 0,
        stabilitySeconds: Long = 0L,
        switchedAtMs: Long? = null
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
            dnsLatencyMs = if (dnsLatencyMs > 0) dnsLatencyMs else (prev?.dnsLatencyMs ?: 0),
            throughputKbps = throughputKbps.coerceAtLeast(0),
            consecutiveFailures = 0,
            errorCount = prev?.errorCount ?: 0,
            totalSuccessCount = (prev?.totalSuccessCount ?: 0) + 1,
            stabilitySeconds = maxOf(prev?.stabilitySeconds ?: 0L, stabilitySeconds.coerceAtLeast(0L)),
            lastSwitchedAtMs = switchedAtMs ?: (prev?.lastSwitchedAtMs ?: 0L),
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
            errorCount = (prev?.errorCount ?: 0) + 1,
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
            errorCount = (prev?.errorCount ?: 0) + 1,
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
