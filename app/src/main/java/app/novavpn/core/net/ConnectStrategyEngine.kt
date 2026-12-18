package app.novavpn.core.net

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile

data class StrategyAttemptOption(
    val route: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean,
    val sni: String,
    val port: Int,
    val score: Double,
    val descriptionFa: String
)

object ConnectStrategyEngine {
    fun scoreAndRankCandidates(
        profile: VpnProfile,
        networkProfile: NetworkProfile?,
        learnedCombos: Map<String, LearnedMasqueCombo>,
        operatorKey: String,
        nowMs: Long
    ): List<StrategyAttemptProvider> {
        val candidates = mutableListOf<StrategyAttemptProvider>()

        // H3 candidate if quic reachable or not blocked
        val h3Viable = networkProfile?.quicReachable == true
        val baseScore = if (h3Viable) 100.0 else 40.0

        candidates.add(
            StrategyAttemptProvider(
                route = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = false,
                sni = profile.masqueSni,
                port = 443,
                score = baseScore,
                descriptionFa = "اتصال H3 روی پورت ۴۴۳"
            )
        )

        candidates.add(
            StrategyAttemptProvider(
                route = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                sni = profile.masqueSni,
                port = 443,
                score = if (!h3Viable) 95.0 else 80.0,
                descriptionFa = "اتصال H2 روی پورت ۴۴۳"
            )
        )

        candidates.add(
            StrategyAttemptProvider(
                route = RouteChain.AETHER,
                protocol = AetherProtocol.WIREGUARD,
                masqueOverH2 = true,
                sni = profile.masqueSni,
                port = 4500,
                score = 70.0,
                descriptionFa = "اتصال WireGuard روی پورت ۴۵۰۰"
            )
        )

        candidates.add(
            StrategyAttemptProvider(
                route = RouteChain.AETHER_PSIPHON,
                protocol = AetherProtocol.WARP_IN_MASQUE,
                masqueOverH2 = true,
                sni = profile.masqueSni,
                port = 443,
                score = 60.0,
                descriptionFa = "مسیر کمکی Aether → Psiphon"
            )
        )

        return candidates.sortedByDescending { it.score }
    }
}

data class StrategyAttemptProvider(
    val route: RouteChain,
    val protocol: AetherProtocol,
    val masqueOverH2: Boolean,
    val sni: String,
    val port: Int,
    val score: Double,
    val descriptionFa: String
)
