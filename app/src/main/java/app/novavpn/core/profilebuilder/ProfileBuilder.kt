package app.novavpn.core.profilebuilder

import app.novavpn.core.net.NetworkProfile
import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.DnsMode
import app.novavpn.domain.model.OperatorId
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.UUID

/**
 * Pure, standalone candidate matrix generator, scorer, and naming helper for
 * "ساخت پروفایل مناسب این شبکه" (ProfileBuilder).
 *
 * Independent from UnifiedDiagnosticsRunner, AutoConnect, and SmartAuto.
 * Never adds unverified CLI flags (e.g. --ironclad is intentionally omitted).
 */
data class ProfileBuilderCandidate(
    val id: String,
    val labelFa: String,
    val routeChain: RouteChain = RouteChain.AETHER,
    val protocol: AetherProtocol = AetherProtocol.MASQUE,
    val masqueOverH2: Boolean = false,
    val sni: String = "",
    val handshakeVia: String = "",
    val endpoint: String = "",
    val ipv4Enabled: Boolean = true,
    val ipv6Enabled: Boolean = false,
    val mtu: Int = 1280,
    val dnsMode: DnsMode = DnsMode.PLAIN,
    val tlsFragment: Boolean = false
)

data class ProfileBuilderOutcome(
    val candidate: ProfileBuilderCandidate,
    val ok: Boolean,
    val connectMs: Long,
    val httpsOkCount: Int,
    val httpsTargetCount: Int = ProfileBuilder.REQUIRED_HTTPS_TARGETS,
    val stable10s: Boolean = false,
    val error: String? = null
)

data class ProfileBuilderState(
    val running: Boolean = false,
    val cancelled: Boolean = false,
    val completed: Int = 0,
    val total: Int = 0,
    val currentLabelFa: String = "",
    val summaryFa: String? = null,
    val createdProfileName: String? = null
)

object ProfileBuilder {
    const val MAX_CANDIDATES = 24
    const val PER_CANDIDATE_TIMEOUT_MS = 15_000L
    const val STABILITY_WINDOW_MS = 10_000L
    const val REQUIRED_HTTPS_TARGETS = 3

    fun operatorDisplayFa(operatorId: OperatorId, fallbackLabel: String = ""): String = when (operatorId) {
        OperatorId.MCI -> "همراه اول"
        OperatorId.IRANCELL -> "ایرانسل"
        OperatorId.RIGHTEL -> "رایتل"
        OperatorId.AUTO, OperatorId.OTHER -> fallbackLabel.trim().ifBlank { "این شبکه" }
    }

    /**
     * Generates up to [MAX_CANDIDATES] realistic route/carrier/SNI/handshake-via combinations.
     * Always includes the explicit `H3 + auto SNI + handshake-via` candidate (D5).
     */
    fun buildCandidateMatrix(
        operatorId: OperatorId,
        networkProfile: NetworkProfile? = null,
        baseProfile: VpnProfile = VpnProfile(id = "pb_base", name = "base"),
        lastHandshakeViaCountry: String = "",
        hasPsiphon: Boolean = true
    ): List<ProfileBuilderCandidate> {
        val preset = OperatorConfigCatalog.presetFor(operatorId)
        val out = mutableListOf<ProfileBuilderCandidate>()
        val viaCountries = buildList {
            listOf(lastHandshakeViaCountry, "US", baseProfile.effectiveExitCountry, "DE").forEach { raw ->
                val cc = raw.trim().uppercase(Locale.ROOT)
                if (cc.matches(Regex("^[A-Z]{2}$")) && cc !in this && size < 3) add(cc)
            }
            if (isEmpty()) add("US")
        }
        val snis = buildList {
            add("") // auto SNI first (explicit D5 requirement)
            preset.preferredSniOrder.forEach { raw ->
                val clean = raw.trim().lowercase(Locale.ROOT)
                if (clean.isNotEmpty() && clean !in this && size < 5) add(clean)
            }
            if (size < 5 && baseProfile.masqueSni.isNotBlank()) {
                val clean = baseProfile.masqueSni.trim().lowercase(Locale.ROOT)
                if (clean !in this) add(clean)
            }
        }
        val dnsChoice = DnsMode.PLAIN
        val quicPossible = networkProfile == null || networkProfile.quicReachable || networkProfile.udpScore > 0
        val endpoint = baseProfile.customEndpoint.trim()

        // 1. Explicit D5 priority candidate: H3 + auto SNI + handshake-via (default US / last successful)
        if (hasPsiphon && quicPossible) {
            for (cc in viaCountries) {
                out += ProfileBuilderCandidate(
                    id = "h3_auto_via_${cc.lowercase(Locale.ROOT)}",
                    labelFa = "H3 + SNI خودکار + handshake-via=$cc",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    sni = "",
                    handshakeVia = cc,
                    endpoint = endpoint,
                    mtu = 1280,
                    dnsMode = dnsChoice
                )
            }
        }

        // 2. Plain H3 with auto + preset SNIs
        if (quicPossible) {
            for (sni in snis) {
                out += ProfileBuilderCandidate(
                    id = "h3_plain_${sni.ifEmpty { "auto" }}",
                    labelFa = "H3 ساده (${sni.ifEmpty { "SNI خودکار" }})",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    sni = sni,
                    handshakeVia = "",
                    endpoint = endpoint,
                    mtu = 1280,
                    dnsMode = dnsChoice
                )
            }
        }

        // 3. H3 + handshake-via (primary country) with preset SNIs
        if (hasPsiphon && quicPossible) {
            val topVia = viaCountries.first()
            for (sni in snis.filter { it.isNotEmpty() }.take(3)) {
                out += ProfileBuilderCandidate(
                    id = "h3_${sni}_via_${topVia.lowercase(Locale.ROOT)}",
                    labelFa = "H3 + $sni + handshake-via=$topVia",
                    routeChain = RouteChain.AETHER,
                    protocol = AetherProtocol.MASQUE,
                    masqueOverH2 = false,
                    sni = sni,
                    handshakeVia = topVia,
                    endpoint = endpoint,
                    mtu = 1280,
                    dnsMode = dnsChoice
                )
            }
        }

        // 4. H2 (with & without TLS fragment, MTU 1500)
        for (sni in snis.take(4)) {
            out += ProfileBuilderCandidate(
                id = "h2_${sni.ifEmpty { "auto" }}",
                labelFa = "H2 (${sni.ifEmpty { "SNI خودکار" }})",
                routeChain = RouteChain.AETHER,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                sni = sni,
                handshakeVia = "",
                endpoint = endpoint,
                mtu = 1500,
                dnsMode = dnsChoice,
                tlsFragment = false
            )
        }
        if (hasPsiphon) {
            out += ProfileBuilderCandidate(
                id = "aether_psiphon_h2",
                labelFa = "AETHER + Psiphon (H2)",
                routeChain = RouteChain.AETHER_PSIPHON,
                protocol = AetherProtocol.MASQUE,
                masqueOverH2 = true,
                sni = snis.firstOrNull { it.isNotEmpty() }.orEmpty(),
                handshakeVia = viaCountries.first(),
                endpoint = endpoint,
                mtu = 1500,
                dnsMode = dnsChoice
            )
        }

        // 5. WireGuard last (only when UDP is possible)
        if (networkProfile == null || networkProfile.udpScore > 0) {
            out += ProfileBuilderCandidate(
                id = "wireguard",
                labelFa = "WireGuard",
                routeChain = RouteChain.AETHER,
                protocol = AetherProtocol.WIREGUARD,
                masqueOverH2 = false,
                sni = "",
                handshakeVia = "",
                endpoint = endpoint,
                mtu = 1280,
                dnsMode = dnsChoice
            )
        }

        return out.distinctBy { it.id }.take(MAX_CANDIDATES)
    }

    /**
     * Picks the fastest verified winner that passed all required HTTPS targets and stayed stable.
     * Falls back to fastest `ok` candidate if none achieved full stability.
     */
    fun chooseBestCandidate(outcomes: List<ProfileBuilderOutcome>): ProfileBuilderOutcome? {
        val passing = outcomes.filter { it.ok && it.httpsOkCount > 0 }
        if (passing.isEmpty()) return null
        return passing.sortedWith(
            compareByDescending<ProfileBuilderOutcome> { it.stable10s }
                .thenByDescending { it.httpsOkCount >= it.httpsTargetCount }
                .thenByDescending { it.httpsOkCount }
                .thenBy { it.connectMs }
        ).firstOrNull()
    }

    /**
     * Produces `"مناسب {اپراتور}"`, or `"مناسب {اپراتور} 2"`, `"مناسب {اپراتور} 3"`, ... if taken.
     */
    fun nextProfileName(
        operatorLabelFa: String,
        existingNames: Collection<String>,
        winner: ProfileBuilderCandidate? = null
    ): String {
        val op = operatorLabelFa.trim().ifBlank { "این شبکه" }
        val suffix = winner?.let { cand ->
            val preview = toVpnProfile(name = "", winner = cand)
            val carrier = app.novavpn.domain.model.ProfileNaming.carrierLabel(preview)
            val via = cand.handshakeVia.trim().uppercase().takeIf { it.isNotEmpty() && it != "AUTO" }
            buildList {
                carrier?.let { add(it) }
                via?.let { add("via $it") }
            }.joinToString(" ").takeIf { it.isNotBlank() }
        }
        val base = if (suffix != null) "مناسب $op · $suffix" else "مناسب $op"
        val taken = existingNames.map { it.trim() }.toSet()
        if (base !in taken) return base
        var idx = 2
        while ("$base $idx" in taken) {
            idx++
        }
        return "$base $idx"
    }

    fun toVpnProfile(
        name: String,
        winner: ProfileBuilderCandidate,
        baseProfile: VpnProfile = VpnProfile(id = "base", name = "base")
    ): VpnProfile {
        val effectiveMtu = if (!winner.masqueOverH2 && (
                winner.protocol == AetherProtocol.MASQUE ||
                    winner.protocol == AetherProtocol.WARP_IN_MASQUE ||
                    winner.protocol == AetherProtocol.MASQUE_IN_MASQUE
                )
        ) {
            minOf(winner.mtu, app.novavpn.core.net.MtuOverhead.QUIC_H3_CAP_MTU)
        } else {
            winner.mtu.coerceIn(576, app.novavpn.core.net.MtuOverhead.MAX_MTU)
        }
        return baseProfile.copy(
            id = "pb_${UUID.randomUUID().toString().take(8)}",
            name = name,
            routeChain = winner.routeChain,
            aetherProtocol = winner.protocol,
            masqueOverH2 = winner.masqueOverH2,
            masqueSni = winner.sni,
            exitCountry = winner.handshakeVia,
            customEndpoint = winner.endpoint,
            ipv4Enabled = winner.ipv4Enabled,
            ipv6Enabled = winner.ipv6Enabled,
            mtu = effectiveMtu,
            dnsMode = winner.dnsMode,
            tlsFragment = winner.tlsFragment
        )
    }

    /**
     * Sequential cancellable runner. Cancellation propagates neutrally (never treated as failure).
     */
    suspend fun run(
        candidates: List<ProfileBuilderCandidate>,
        probeFn: suspend (ProfileBuilderCandidate) -> ProfileBuilderOutcome,
        onProgress: (completed: Int, total: Int, candidate: ProfileBuilderCandidate) -> Unit = { _, _, _ -> }
    ): List<ProfileBuilderOutcome> {
        val limited = candidates.take(MAX_CANDIDATES)
        val results = mutableListOf<ProfileBuilderOutcome>()
        for ((idx, cand) in limited.withIndex()) {
            onProgress(idx, limited.size, cand)
            val outcome = try {
                probeFn(cand)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ProfileBuilderOutcome(
                    candidate = cand,
                    ok = false,
                    connectMs = 0L,
                    httpsOkCount = 0,
                    error = t.message
                )
            }
            results += outcome
            onProgress(idx + 1, limited.size, cand)
            if (outcome.ok && outcome.stable10s && outcome.httpsOkCount >= outcome.httpsTargetCount) {
                break
            }
        }
        return results
    }
}
