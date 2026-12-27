package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LastGoodConnection
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators
import java.util.Locale

/**
 * Policy for J2 fast reconnect: reuse the last working connection for the same
 * `operator|transport` network within 6h with a strict time budget (H3+via 30s, H2 15s),
 * no retries on the same combo, 10m cooldown on failure, and expiry after 2 consecutive failures.
 */
object LastGoodConnectionPolicy {
    const val TTL_MS: Long = 6L * 60L * 60L * 1000L
    const val COOLDOWN_MS: Long = 10L * 60L * 1000L
    const val MAX_CONSECUTIVE_FAILURES: Int = 2
    const val H3_VIA_BUDGET_MS: Long = RouteTimeoutBudgets.H3_VIA_INITIAL_MS
    const val H2_BUDGET_MS: Long = RouteTimeoutBudgets.H2_MS
    private const val MAX_STORED_ENTRIES: Int = 24

    fun networkKey(operatorKey: String, transport: String): String {
        val op = operatorKey.trim().lowercase(Locale.US).ifBlank { "unknown" }
        val tr = transport.trim().lowercase(Locale.US).ifBlank { "unknown" }
        return "$op|$tr"
    }

    /**
     * Y3: Country-scoped knowledge key = `operator|transport|country` (where country is `none`
     * when unrequested). Prevents `IR`/`NONE` learned entries from overwriting or being reused
     * for an explicit `US` request (and vice versa).
     */
    fun networkKey(operatorKey: String, transport: String, requestedCountry: String): String {
        val base = networkKey(operatorKey, transport)
        val cc = CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
            .lowercase(Locale.US)
            .ifBlank { "none" }
        return "$base|$cc"
    }

    fun isCompatibleWithRequestedCountry(entry: LastGoodConnection, requestedCountry: String): Boolean {
        val req = CountryFallbackPolicy.normalizeRequestedCountry(requestedCountry)
        val entryExit = CountryFallbackPolicy.normalizeRequestedCountry(entry.exitCountry)
        val entryVia = CountryFallbackPolicy.normalizeRequestedCountry(entry.handshakeVia)
        if (req.isEmpty()) {
            // Do not reuse a country-pinned entry for a NONE request.
            return entryExit.isEmpty() && entryVia.isEmpty()
        }
        return entryExit.equals(req, ignoreCase = true) || entryVia.equals(req, ignoreCase = true)
    }

    fun isEligible(entry: LastGoodConnection?, nowMs: Long): Boolean {
        if (entry == null) return false
        if (entry.route == RouteChain.SMART_AUTO || RouteChain.isFirefoxRoute(entry.route)) return false
        if (entry.savedAtMs <= 0L) return false
        if (nowMs - entry.savedAtMs >= TTL_MS) return false
        if (entry.consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) return false
        if (entry.cooldownUntilMs > nowMs) return false
        return true
    }

    fun isOnCooldown(entry: LastGoodConnection?, nowMs: Long): Boolean =
        entry != null && entry.cooldownUntilMs > nowMs

    fun isSameGatewayOnCooldown(
        entry: LastGoodConnection?,
        gatewayEndpoint: String?,
        nowMs: Long
    ): Boolean {
        if (!isOnCooldown(entry, nowMs)) return false
        val savedEp = entry?.gatewayEndpoint?.trim().orEmpty()
        val candidateEp = gatewayEndpoint?.trim().orEmpty()
        return savedEp.isNotBlank() && savedEp.equals(candidateEp, ignoreCase = true)
    }

    fun budgetMsFor(entry: LastGoodConnection): Long =
        RouteTimeoutBudgets.budgetMsFor(
            route = entry.route,
            protocol = entry.protocol,
            masqueOverH2 = entry.masqueOverH2,
            hasHandshakeVia = entry.handshakeVia.isNotBlank()
        )

    fun endpointOverrideFor(entry: LastGoodConnection): String? {
        val clean = entry.gatewayEndpoint.trim()
        if (clean.isEmpty()) return null
        return if (InputValidators.validateEndpoint(clean, allowEmpty = false).isValid) clean else null
    }

    fun isCompatibleWithProfile(profile: VpnProfile, entry: LastGoodConnection): Boolean {
        if (profile.routeChain == RouteChain.SMART_AUTO) return true
        return profile.routeChain == entry.route
    }

    fun isSameCombo(a: LastGoodConnection, b: LastGoodConnection): Boolean =
        a.route == b.route &&
            a.protocol == b.protocol &&
            a.masqueOverH2 == b.masqueOverH2 &&
            a.tlsFragment == b.tlsFragment &&
            a.sni.equals(b.sni, ignoreCase = true) &&
            a.handshakeVia.equals(b.handshakeVia, ignoreCase = true) &&
            a.exitCountry.equals(b.exitCountry, ignoreCase = true) &&
            a.opener.equals(b.opener, ignoreCase = true) &&
            a.ipVersion == b.ipVersion &&
            a.gatewayEndpoint.equals(b.gatewayEndpoint, ignoreCase = true) &&
            a.mtu == b.mtu

    fun buildEntry(
        route: RouteChain,
        profile: VpnProfile,
        attemptSpec: MasqueAttemptSpec,
        gatewayEndpoint: String?,
        nowMs: Long
    ): LastGoodConnection {
        val normalizedVia = if (!profile.masqueOverH2) {
            InputValidators.normalizeExitCountry(attemptSpec.handshakeVia.ifBlank { profile.effectiveExitCountry })
        } else {
            ""
        }
        val normalizedExit = profile.effectiveExitCountry.trim().uppercase(Locale.US)
            .takeIf { it.isNotBlank() && it != "AUTO" }
            .orEmpty()
        val normalizedEp = gatewayEndpoint?.trim()
            ?.takeIf { it.isNotBlank() && InputValidators.validateEndpoint(it, allowEmpty = false).isValid }
            .orEmpty()
        return LastGoodConnection(
            route = route,
            protocol = profile.aetherProtocol,
            masqueOverH2 = profile.masqueOverH2,
            tlsFragment = profile.tlsFragment,
            sni = attemptSpec.sni.ifBlank { profile.masqueSni }.trim(),
            handshakeVia = normalizedVia,
            exitCountry = normalizedExit,
            opener = attemptSpec.opener.ifBlank { profile.opener }.trim(),
            ipVersion = attemptSpec.ipVersion,
            gatewayEndpoint = normalizedEp,
            mtu = profile.mtu.coerceIn(576, 1500),
            savedAtMs = nowMs,
            lastSuccessAtMs = nowMs,
            successCount = 1,
            consecutiveFailures = 0,
            cooldownUntilMs = 0L
        )
    }

    fun recordSuccess(
        existing: Map<String, LastGoodConnection>,
        key: String,
        entry: LastGoodConnection,
        nowMs: Long
    ): Map<String, LastGoodConnection> {
        if (entry.route == RouteChain.SMART_AUTO || RouteChain.isFirefoxRoute(entry.route)) {
            return existing
        }
        val prev = existing[key]
        val nextCount = if (prev != null && isSameCombo(prev, entry)) {
            (prev.successCount + 1).coerceAtLeast(1)
        } else {
            1
        }
        val updated = entry.copy(
            savedAtMs = nowMs,
            lastSuccessAtMs = nowMs,
            successCount = nextCount,
            consecutiveFailures = 0,
            cooldownUntilMs = 0L
        )
        return prune(existing + (key to updated), nowMs)
    }

    fun recordFailure(
        existing: Map<String, LastGoodConnection>,
        key: String,
        nowMs: Long
    ): Map<String, LastGoodConnection> {
        val prev = existing[key] ?: return existing
        val nextFailures = (prev.consecutiveFailures + 1).coerceAtLeast(1)
        val updated = prev.copy(
            consecutiveFailures = nextFailures,
            cooldownUntilMs = nowMs + COOLDOWN_MS
        )
        return existing + (key to updated)
    }

    fun applyToProfile(base: VpnProfile, entry: LastGoodConnection): VpnProfile {
        val (ipv4, ipv6) = when (entry.ipVersion) {
            MasqueIpVersion.V4 -> true to base.ipv6Enabled
            MasqueIpVersion.DUAL -> true to true
            MasqueIpVersion.V6 -> false to true
        }
        return base.copy(
            routeChain = entry.route,
            aetherProtocol = entry.protocol,
            masqueOverH2 = entry.masqueOverH2,
            tlsFragment = entry.tlsFragment,
            masqueSni = entry.sni.ifBlank { base.masqueSni },
            exitCountry = when {
                !entry.masqueOverH2 && entry.handshakeVia.isNotBlank() -> entry.handshakeVia
                entry.exitCountry.isNotBlank() -> entry.exitCountry
                else -> ""
            },
            psiphonRegion = if (entry.exitCountry.isNotBlank()) entry.exitCountry else base.psiphonRegion,
            opener = entry.opener.ifBlank { base.opener },
            ipv4Enabled = ipv4,
            ipv6Enabled = ipv6,
            mtu = entry.mtu.coerceIn(576, 1500)
        )
    }

    fun toAttemptSpec(entry: LastGoodConnection): MasqueAttemptSpec =
        MasqueAttemptSpec(
            sni = entry.sni,
            masqueOverH2 = entry.masqueOverH2,
            ipVersion = entry.ipVersion,
            useFreshScan = false,
            usesPsiphon = entry.route == RouteChain.AETHER_PSIPHON,
            protocolOverride = entry.protocol,
            opener = entry.opener,
            endpointOverride = endpointOverrideFor(entry),
            handshakeVia = entry.handshakeVia
        )

    fun carrierTag(entry: LastGoodConnection): String {
        val base = when (entry.protocol) {
            AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP -> "wg"
            else -> if (entry.masqueOverH2) "h2" else "h3"
        }
        return if (entry.route == RouteChain.AETHER_PSIPHON && base != "wg") "$base+psiphon" else base
    }

    private fun prune(map: Map<String, LastGoodConnection>, nowMs: Long): Map<String, LastGoodConnection> {
        if (map.size <= MAX_STORED_ENTRIES) return map
        return map.entries
            .filter { (_, v) -> nowMs - v.savedAtMs < TTL_MS * 4L || v.cooldownUntilMs > nowMs }
            .sortedByDescending { it.value.lastSuccessAtMs }
            .take(MAX_STORED_ENTRIES)
            .associate { it.key to it.value }
    }
}
