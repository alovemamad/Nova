package app.novavpn.core.net

import app.novavpn.domain.model.AetherProtocol

/**
 * Per-transport MTU overhead calculator inspired by ZedSecure's MtuOverhead pattern (NOVA-ROUND6 R8-4).
 * Generalizes the H3/QUIC 1280 cap into explicit network-base minus carrier-overhead math.
 */
object MtuOverhead {
    const val MIN_MTU = 1200
    const val MAX_MTU = 1500
    const val QUIC_H3_CAP_MTU = 1280

    /** Typical IP + UDP/TCP + outer tunnel header overhead per transport in bytes. */
    fun overheadBytes(protocol: AetherProtocol, masqueOverH2: Boolean): Int = when (protocol) {
        AetherProtocol.WIREGUARD -> 80 // IPv6(40) + UDP(8) + WG(32)
        AetherProtocol.WARP_IN_WARP -> 160 // double WireGuard encapsulation
        AetherProtocol.MASQUE -> if (masqueOverH2) 96 else 120 // H2/TLS/TCP vs QUIC/H3
        AetherProtocol.WARP_IN_MASQUE -> if (masqueOverH2) 176 else 200
        AetherProtocol.MASQUE_IN_MASQUE -> if (masqueOverH2) 192 else 220
    }

    /**
     * Computes effective tunnel MTU from a probed physical/path [baseMtu] minus protocol overhead,
     * clamping H3/QUIC carriers to [QUIC_H3_CAP_MTU].
     */
    fun effectiveTunnelMtu(
        baseMtu: Int,
        protocol: AetherProtocol,
        masqueOverH2: Boolean
    ): Int {
        val clampedBase = baseMtu.coerceIn(MIN_MTU, MAX_MTU)
        val subtracted = clampedBase - overheadBytes(protocol, masqueOverH2)
        val isQuicH3 = !masqueOverH2 && (
            protocol == AetherProtocol.MASQUE ||
                protocol == AetherProtocol.WARP_IN_MASQUE ||
                protocol == AetherProtocol.MASQUE_IN_MASQUE
            )
        val capped = if (isQuicH3) minOf(subtracted, QUIC_H3_CAP_MTU) else subtracted
        return capped.coerceIn(MIN_MTU, MAX_MTU)
    }

    /**
     * Binary search over [low]..[high] (default 1200..1500) using a caller-supplied real probe.
     * Returns the largest MTU that succeeds, or [low] if all fail.
     */
    suspend fun findBestPathMtu(
        low: Int = MIN_MTU,
        high: Int = MAX_MTU,
        probe: suspend (mtu: Int) -> Boolean
    ): Int {
        var lo = low.coerceAtLeast(576)
        var hi = high.coerceAtLeast(lo)
        var best = lo
        // Align search steps cleanly to 8-byte boundaries to keep probe count fast (<= 6 probes)
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            val aligned = ((mid / 8) * 8).coerceIn(lo, hi)
            if (probe(aligned)) {
                best = aligned
                lo = aligned + 8
            } else {
                hi = aligned - 8
            }
        }
        return best.coerceIn(low, high)
    }
}
