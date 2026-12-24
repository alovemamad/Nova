package app.novavpn.core.antifilter

import app.novavpn.domain.model.RouteChain

/**
 * Runtime context passed to the pure X1.2 diagnosis -> remedy rule table.
 */
data class RemedyContext(
    val hasCountry: Boolean = false,
    val currentGateway: String = "",
    val currentSni: String = "",
    val currentMtu: Int = 1500,
    val enabledRoutes: Set<RouteChain> = setOf(
        RouteChain.PSIPHON_ONLY,
        RouteChain.AETHER,
        RouteChain.FIREFOX,
        RouteChain.TOR_ONLY
    ),
    val allAetherCandidatesFailed: Boolean = false,
    val wireGuardDead: Boolean = false,
    val torBridgesConfigured: Boolean = false,
    val lastHandshakeViaCountry: String = "",
    val h2Suspicious: Boolean = false
)

/**
 * Pure, side-effect-free X1.2 diagnosis-to-remedy mapper.
 * Returns prioritized [Remedy] entries derived strictly from measured [AntiFilterScanResult] evidence.
 */
object AntiFilterDiagnosis {

    private val fallbackOrder = listOf(
        RouteChain.PSIPHON_ONLY,
        RouteChain.AETHER, // WireGuard alternative handled via protocol param
        RouteChain.FIREFOX,
        RouteChain.TOR_ONLY
    )

    fun diagnoseRemedies(
        scan: AntiFilterScanResult,
        ctx: RemedyContext = RemedyContext()
    ): List<Remedy> {
        val remedies = mutableListOf<Remedy>()

        // Rule 1 (H6): If QUIC responds, NEVER emit H3_BLOCKED / SWITCH_H2_PSIPHON.
        // Emit H3_DATAPLANE_BLOCKED with ENABLE_HANDSHAKE_VIA first instead.
        // Only emit SWITCH_H2_PSIPHON when QUIC actually failed AND H2 is not suspicious on this network.
        val quicOpen = scan.quicReachable == true || scan.h3StunOpenerOk == true
        if (quicOpen) {
            val viaCountry = ctx.lastHandshakeViaCountry.trim().uppercase().ifBlank { "US" }
            remedies.add(
                Remedy(
                    kind = RemedyKind.ENABLE_HANDSHAKE_VIA,
                    cause = AntiFilterCause.H3_DATAPLANE_BLOCKED,
                    params = mapOf(
                        "country" to viaCountry,
                        "sni" to "auto"
                    ),
                    evidence = "quic=${scan.quicReachable}, stunOpener=${scan.h3StunOpenerOk}",
                    confidence = 0.96
                )
            )
        } else if (scan.quicReachable == false && !ctx.h2Suspicious) {
            val viaCandidate = ctx.lastHandshakeViaCountry.trim().uppercase()
            if (viaCandidate.isNotEmpty() && scan.h3StunOpenerOk != false) {
                remedies.add(
                    Remedy(
                        kind = RemedyKind.ENABLE_HANDSHAKE_VIA,
                        cause = AntiFilterCause.H3_DATAPLANE_BLOCKED,
                        params = mapOf(
                            "country" to viaCandidate,
                            "sni" to "auto"
                        ),
                        evidence = "quic=${scan.quicReachable}, stunOpener=${scan.h3StunOpenerOk}, lastVia=$viaCandidate",
                        confidence = 0.94
                    )
                )
            }
            val params = buildMap {
                put("carrier", "H2")
                if (ctx.hasCountry) put("usePsiphon", "true")
                put("skipH3Hours", "6")
            }
            remedies.add(
                Remedy(
                    kind = RemedyKind.SWITCH_H2_PSIPHON,
                    cause = AntiFilterCause.H3_BLOCKED,
                    params = params,
                    evidence = "quic=${scan.quicReachable}, stunOpener=${scan.h3StunOpenerOk}, h2Suspicious=${ctx.h2Suspicious}",
                    confidence = 0.88,
                    ttlMs = Remedy.H3_BLOCK_TTL_MS
                )
            )
        }

        // Rule 2: Gateway ip:port filtered -> next working gateway/port from X1.1a
        val currentGw = ctx.currentGateway.trim()
        val workingGateways = scan.gateways.sortedBy { it.rttMs }
        val currentGwAlive = currentGw.isBlank() || workingGateways.any { it.endpoint == currentGw || it.host == currentGw }
        if (!currentGwAlive && workingGateways.isNotEmpty()) {
            val next = workingGateways.first()
            remedies.add(
                Remedy(
                    kind = RemedyKind.SWITCH_GATEWAY,
                    cause = AntiFilterCause.GATEWAY_FILTERED,
                    params = mapOf(
                        "gatewayHost" to next.host,
                        "gatewayPort" to next.port.toString(),
                        "endpoint" to next.endpoint
                    ),
                    evidence = "filtered=$currentGw next=${next.endpoint}@${next.rttMs}ms",
                    confidence = 0.88
                )
            )
        }

        // Rule 3: SNI throttled/blocked -> best SNI from X1.1b (temporary; user SNI untouched unless saved)
        val bestSni = scan.bestSni
        val currentSniEntry = ctx.currentSni.trim().takeIf { it.isNotBlank() }?.let { cur ->
            scan.sniResults.firstOrNull { it.sni.equals(cur, ignoreCase = true) }
        }
        val currentSniBad = (currentSniEntry != null && !currentSniEntry.ok) ||
            (scan.sniResults.any { !it.ok && (it.rejectReason == SniRejectReason.THROTTLED || it.rejectReason == SniRejectReason.TLS_FAIL || it.rejectReason == SniRejectReason.NO_TRACE) })
        if (currentSniBad && bestSni != null && !bestSni.sni.equals(ctx.currentSni, ignoreCase = true)) {
            remedies.add(
                Remedy(
                    kind = RemedyKind.SWITCH_SNI,
                    cause = AntiFilterCause.SNI_THROTTLED,
                    params = mapOf(
                        "sni" to bestSni.sni,
                        "uploadKbps" to bestSni.uploadKbps.toInt().toString()
                    ),
                    evidence = "best=${bestSni.sni} (${bestSni.uploadKbps.toInt()} KB/s) reason=${currentSniEntry?.rejectReason ?: "scan"}",
                    confidence = 0.86
                )
            )
        }

        // Rule 4: TCP/443 CF blocked or all Aether candidates fail -> Psiphon-only, WG, Firefox, Tor bridges
        if (scan.tcp443CfBlocked || ctx.allAetherCandidatesFailed) {
            val chosen = pickFallbackRoute(ctx)
            if (chosen != null) {
                val params = buildMap {
                    put("route", chosen.first.name)
                    if (chosen.second != null) put("protocol", chosen.second!!)
                    if (chosen.first == RouteChain.TOR_ONLY && ctx.torBridgesConfigured) {
                        put("useBridges", "true")
                    }
                }
                remedies.add(
                    Remedy(
                        kind = RemedyKind.FALLBACK_ROUTE,
                        cause = AntiFilterCause.TCP443_CF_BLOCKED,
                        params = params,
                        evidence = "tcp443CfBlocked=${scan.tcp443CfBlocked}, allAetherFailed=${ctx.allAetherCandidatesFailed}",
                        confidence = 0.84
                    )
                )
            }
        }

        // Rule 5: DNS poisoned / DoH blocked -> prefer DoT or direct UDP 1.1.1.1 (never system DNS or blocked DoH)
        if (scan.dns.poisoned || !scan.dns.dohReachable) {
            val chosenMode = when {
                scan.dns.dotReachable -> "DOT"
                scan.dns.directUdpDnsOk -> "UDP_DIRECT"
                else -> "IN_TUNNEL"
            }
            remedies.add(
                Remedy(
                    kind = RemedyKind.USE_IN_TUNNEL_DNS,
                    cause = if (scan.dns.poisoned) AntiFilterCause.DNS_POISONED else AntiFilterCause.DOH_BLOCKED,
                    params = mapOf("dnsMode" to chosenMode, "primary" to "1.1.1.1"),
                    evidence = "poisoned=${scan.dns.poisoned}, doh=${scan.dns.dohReachable}, dot=${scan.dns.dotReachable}, directUdp=${scan.dns.directUdpDnsOk}, inTunnel=${scan.dns.inTunnelDnsWorks}",
                    confidence = if (scan.dns.poisoned) 0.9 else 0.78
                )
            )
        }

        // Rule 6: MTU black hole -> measured MTU (only strictly below current MTU)
        val measuredMtu = scan.probedMtu
        if (measuredMtu != null && measuredMtu in 576 until ctx.currentMtu) {
            remedies.add(
                Remedy(
                    kind = RemedyKind.SET_MTU,
                    cause = AntiFilterCause.MTU_BLACK_HOLE,
                    params = mapOf("mtu" to measuredMtu.toString()),
                    evidence = "measured=$measuredMtu < current=${ctx.currentMtu}",
                    confidence = 0.82
                )
            )
        }

        // Rule 7: IPv6 broken -> ip=4; IPv6-only path works -> h2_v6 rung
        if (!scan.ipv6Working && scan.ipv4Works) {
            remedies.add(
                Remedy(
                    kind = RemedyKind.DISABLE_IPV6,
                    cause = AntiFilterCause.IPV6_BROKEN,
                    params = mapOf("ipVersion" to "4"),
                    evidence = "ipv6=false, ipv4=true",
                    confidence = 0.8
                )
            )
        } else if (!scan.ipv4Works && scan.ipv6Working && scan.h2V6Works) {
            remedies.add(
                Remedy(
                    kind = RemedyKind.PREFER_H2_V6,
                    cause = AntiFilterCause.IPV6_ONLY_WORKS,
                    params = mapOf("rung" to "h2_v6", "ipVersion" to "6"),
                    evidence = "ipv4=false, ipv6=true, h2_v6=true",
                    confidence = 0.85
                )
            )
        }

        // Rule 8: WireGuard dead (handshake ok, no data) -> skip WG in this scope
        if (ctx.wireGuardDead) {
            remedies.add(
                Remedy(
                    kind = RemedyKind.SKIP_WIREGUARD,
                    cause = AntiFilterCause.WIREGUARD_DEAD,
                    params = mapOf("skipProtocol" to "WIREGUARD"),
                    evidence = "handshake_ok_no_data",
                    confidence = 0.9
                )
            )
        }

        return remedies.sortedByDescending { it.confidence }
    }

    /**
     * Checks whether X1.2 defines an actionable remedy for a given diagnostic finding ID.
     * Used by X2.6 to gate Remedy buttons strictly to rule-backed findings.
     */
    fun hasRuleForFindingId(findingId: String): Boolean = when (findingId.trim().lowercase()) {
        "h3_blocked",
        "gateway_filtered",
        "sni_throttled",
        "tcp443_cf_blocked",
        "tcp_443_blocked",
        "dns_poisoned",
        "doh_blocked",
        "mtu_tuning",
        "mtu_black_hole",
        "ipv6_broken",
        "ipv6_only",
        "wireguard_dead",
        "tcp_throttle",
        "h3_dataplane_blocked" -> true
        else -> false
    }

    private fun pickFallbackRoute(ctx: RemedyContext): Pair<RouteChain, String?>? {
        for (candidate in fallbackOrder) {
            if (candidate !in ctx.enabledRoutes) continue
            return when (candidate) {
                RouteChain.PSIPHON_ONLY -> RouteChain.PSIPHON_ONLY to null
                RouteChain.AETHER -> if (!ctx.wireGuardDead) RouteChain.AETHER to "WIREGUARD" else continue
                RouteChain.FIREFOX -> RouteChain.FIREFOX to null
                RouteChain.TOR_ONLY -> if (ctx.torBridgesConfigured) RouteChain.TOR_ONLY to "BRIDGES" else continue
                else -> continue
            }
        }
        return null
    }
}
