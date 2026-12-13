package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators

data class MasqueAttemptSpec(
    val sni: String,
    val masqueOverH2: Boolean,
    val ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
    val useFreshScan: Boolean = false
) {
    fun carrierTag(protocol: AetherProtocol, routeChain: RouteChain): String {
        if (routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE) {
            return "h2"
        }
        return when (protocol) {
            AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP -> "wg"
            else -> if (masqueOverH2) "h2" else "h3"
        }
    }

    fun applyToProfile(base: VpnProfile): VpnProfile {
        val isReverse = base.routeChain == RouteChain.PSIPHON_REVERSE ||
            base.routeChain == RouteChain.TOR_REVERSE
        val effectiveH2 = if (isReverse) true else masqueOverH2
        val (ipv4, ipv6) = when (ipVersion) {
            MasqueIpVersion.V4 -> true to base.ipv6Enabled
            MasqueIpVersion.DUAL -> true to true
            MasqueIpVersion.V6 -> false to true
        }
        return base.copy(
            masqueSni = sni,
            masqueOverH2 = effectiveH2,
            ipv4Enabled = ipv4,
            ipv6Enabled = ipv6
        )
    }

    fun matchesCombo(other: MasqueAttemptSpec): Boolean =
        sni == other.sni &&
            masqueOverH2 == other.masqueOverH2 &&
            ipVersion == other.ipVersion
}

object MasqueFallbackLadder {

    fun usesMasqueLadder(routeChain: RouteChain, protocol: AetherProtocol): Boolean {
        if (routeChain == RouteChain.PSIPHON_ONLY ||
            routeChain == RouteChain.TOR_ONLY ||
            routeChain == RouteChain.FIREFOX
        ) return false
        if (routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE) return true
        return protocol == AetherProtocol.MASQUE ||
            protocol == AetherProtocol.WARP_IN_MASQUE ||
            protocol == AetherProtocol.MASQUE_IN_MASQUE
    }

    fun supportsCarrierAlternation(routeChain: RouteChain, protocol: AetherProtocol): Boolean {
        if (routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE) return false
        if (routeChain == RouteChain.PSIPHON_ONLY ||
            routeChain == RouteChain.TOR_ONLY ||
            routeChain == RouteChain.FIREFOX
        ) return false
        return protocol == AetherProtocol.MASQUE ||
            protocol == AetherProtocol.WARP_IN_MASQUE ||
            protocol == AetherProtocol.MASQUE_IN_MASQUE
    }

    fun baseIpVersion(profile: VpnProfile): MasqueIpVersion = when {
        !profile.ipv4Enabled && profile.ipv6Enabled -> MasqueIpVersion.V6
        profile.ipv4Enabled && profile.ipv6Enabled -> MasqueIpVersion.DUAL
        else -> MasqueIpVersion.V4
    }

    internal fun normalizeSniToken(raw: String): String {
        val t = raw.trim()
        return when {
            t.isEmpty() || t.equals("auto", ignoreCase = true) -> VpnProfile.DEFAULT_MASQUE_SNI
            t.equals("base", ignoreCase = true) -> VpnProfile.LEGACY_DEFAULT_SNI
            else -> t
        }
    }

    /**
     * Builds the sequential MASQUE SNI / carrier / IPv6 fallback ladder:
     * 1) Learned combo (if present for this network+operator & valid)
     * 2) (a) SNIs from fallback list on current carrier (h2 by default):
     *        auto -> base -> consumer-masque.cloudflareclient.com -> chatgpt.com
     * 3) (b) After exhausting current carrier, same SNI list on alternate carrier (h3) if supported
     * 4) (c) If global IPv6 is present on the default network, --dual then -6 with profile SNI
     * 5) Fresh scan cycle restarts from the ladder head when all IPv4+IPv6 steps fail
     */
    fun shouldPrioritizeH3ForExitCountry(profile: VpnProfile): Boolean {
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE || profile.routeChain == RouteChain.TOR_REVERSE
        val isMasque = usesMasqueLadder(profile.routeChain, profile.aetherProtocol)
        val cleanExit = InputValidators.normalizeExitCountry(profile.exitCountryH3)
        return isMasque && !isReverse && baseIpVersion(profile) != MasqueIpVersion.V6 && cleanExit.isNotEmpty() && !profile.masqueOverH2
    }

    /**
     * Builds the sequential MASQUE SNI / carrier / IPv6 fallback ladder:
     * 1) Learned combo (if present for this network+operator & valid)
     * 2) (a) SNIs from fallback list on current carrier (h2 by default):
     *        auto -> base -> consumer-masque.cloudflareclient.com -> chatgpt.com
     * 3) (b) After exhausting current carrier, same SNI list on alternate carrier (h3) if supported
     * 4) (c) If global IPv6 is present on the default network, --dual then -6 with profile SNI
     * 5) Fresh scan cycle restarts from the ladder head when all IPv4+IPv6 steps fail
     */
    fun buildSequence(
        profile: VpnProfile,
        fallbackList: List<String>,
        hasGlobalIpv6: Boolean,
        learnedCombo: LearnedMasqueCombo? = null,
        initialFreshScan: Boolean = false
    ): List<MasqueAttemptSpec> {
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE ||
            profile.routeChain == RouteChain.TOR_REVERSE
        val primaryH2 = if (isReverse) true else profile.masqueOverH2
        val cleanProfileSni = normalizeSniToken(profile.masqueSni)
        val sanitizedFallback = fallbackList
            .map { normalizeSniToken(it) }
            .filter { it.isNotEmpty() && InputValidators.validateMasqueSni(it, allowEmpty = false).isValid }
            .distinct()
            .ifEmpty { VpnProfile.DEFAULT_SNI_FALLBACK_LIST }

        val sniOrder = buildList {
            add(cleanProfileSni)
            for (sni in sanitizedFallback) {
                if (sni !in this) add(sni)
            }
        }

        val steps = mutableListOf<MasqueAttemptSpec>()
        fun addUnique(spec: MasqueAttemptSpec) {
            if (steps.none { it.matchesCombo(spec) }) {
                steps.add(spec)
            }
        }

        val prioritizeH3 = shouldPrioritizeH3ForExitCountry(profile)
        if (prioritizeH3) {
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan
                    )
                )
            }
            if (learnedCombo != null && !learnedCombo.masqueOverH2) {
                val learnedIpUsable = learnedCombo.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedSni = learnedCombo.sni.trim()
                if (learnedIpUsable && (learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid)) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = false,
                            ipVersion = learnedCombo.ipVersion,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = true,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan
                    )
                )
            }
            if (learnedCombo != null && learnedCombo.masqueOverH2) {
                val learnedIpUsable = learnedCombo.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedSni = learnedCombo.sni.trim()
                if (learnedIpUsable && (learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid)) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = true,
                            ipVersion = learnedCombo.ipVersion,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }
        } else {
            // Learned working combo first (if IP version is usable right now).
            if (learnedCombo != null) {
                val learnedIpUsable = learnedCombo.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedH2 = if (isReverse) true else learnedCombo.masqueOverH2
                val learnedSni = learnedCombo.sni.trim()
                val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                if (learnedIpUsable && learnedSniValid) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = learnedH2,
                            ipVersion = learnedCombo.ipVersion,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }

            // (a) SNI list on current carrier (normally h2)
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = primaryH2,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan
                    )
                )
            }

            // (b) After list exhausted on current carrier, try same SNI list on alternate carrier (h3)
            if (supportsCarrierAlternation(profile.routeChain, profile.aetherProtocol)) {
                val secondaryH2 = !primaryH2
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = secondaryH2,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }
        }

        // (a) SNI list on current carrier (normally h2)
        for (sni in sniOrder) {
            addUnique(
                MasqueAttemptSpec(
                    sni = sni,
                    masqueOverH2 = primaryH2,
                    ipVersion = MasqueIpVersion.V4,
                    useFreshScan = initialFreshScan
                )
            )
        }

        // (b) After list exhausted on current carrier, try same SNI list on alternate carrier (h3)
        if (supportsCarrierAlternation(profile.routeChain, profile.aetherProtocol)) {
            val secondaryH2 = !primaryH2
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = secondaryH2,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan
                    )
                )
            }
        }

        // (c) If global IPv6 exists on default network, try --dual then -6 with profile SNI
        if (hasGlobalIpv6) {
            addUnique(
                MasqueAttemptSpec(
                    sni = cleanProfileSni,
                    masqueOverH2 = primaryH2,
                    ipVersion = MasqueIpVersion.DUAL,
                    useFreshScan = initialFreshScan
                )
            )
            addUnique(
                MasqueAttemptSpec(
                    sni = cleanProfileSni,
                    masqueOverH2 = primaryH2,
                    ipVersion = MasqueIpVersion.V6,
                    useFreshScan = initialFreshScan
                )
            )
        }

        return steps
    }

    /**
     * Advances one step in the MASQUE ladder after a live tunnel drops or stalls,
     * ensuring the next attempt tries a different SNI / carrier / IP version rather than repeating
     * the exact stalled settings. Wraps back with [useFreshScan] = true after exhausting the list.
     */
    fun nextOnDropOrStall(
        current: MasqueAttemptSpec?,
        profile: VpnProfile,
        fallbackList: List<String>,
        hasGlobalIpv6: Boolean
    ): MasqueAttemptSpec {
        val sequence = buildSequence(
            profile = profile,
            fallbackList = fallbackList,
            hasGlobalIpv6 = hasGlobalIpv6,
            learnedCombo = null,
            initialFreshScan = true
        )
        if (sequence.isEmpty()) {
            return MasqueAttemptSpec(
                sni = normalizeSniToken(profile.masqueSni),
                masqueOverH2 = !profile.masqueOverH2,
                ipVersion = baseIpVersion(profile),
                useFreshScan = true
            )
        }
        val active = current ?: MasqueAttemptSpec(
            sni = normalizeSniToken(profile.masqueSni),
            masqueOverH2 = profile.masqueOverH2,
            ipVersion = baseIpVersion(profile),
            useFreshScan = true
        )
        val idx = sequence.indexOfFirst { it.matchesCombo(active) }
        val nextIdx = if (idx < 0) {
            if (sequence.size > 1) 1 else 0
        } else {
            (idx + 1) % sequence.size
        }
        return sequence[nextIdx].copy(useFreshScan = true)
    }
}

object LearnedComboPolicy {
    const val CLEAR_AFTER_CONSECUTIVE_FAILURES = 2
    private const val MAX_STORED_KEYS = 24

    fun recordSuccess(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        spec: MasqueAttemptSpec,
        nowMs: Long
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val updated = LinkedHashMap<String, LearnedMasqueCombo>()
        updated.putAll(existing)
        updated[networkOperatorKey] = LearnedMasqueCombo(
            sni = spec.sni,
            masqueOverH2 = spec.masqueOverH2,
            ipVersion = spec.ipVersion,
            consecutiveFailures = 0,
            lastWorkedAtMs = nowMs
        )
        while (updated.size > MAX_STORED_KEYS) {
            val oldestKey = updated.entries.minByOrNull { it.value.lastWorkedAtMs }?.key ?: break
            updated.remove(oldestKey)
        }
        return updated
    }

    fun recordFailure(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        failedSpec: MasqueAttemptSpec? = null
    ): Map<String, LearnedMasqueCombo> {
        val current = existing[networkOperatorKey] ?: return existing
        if (failedSpec != null) {
            val currentAsSpec = MasqueAttemptSpec(current.sni, current.masqueOverH2, current.ipVersion)
            if (!currentAsSpec.matchesCombo(failedSpec)) {
                return existing
            }
        }
        val nextFailures = current.consecutiveFailures + 1
        return if (nextFailures >= CLEAR_AFTER_CONSECUTIVE_FAILURES) {
            existing - networkOperatorKey
        } else {
            existing + (networkOperatorKey to current.copy(consecutiveFailures = nextFailures))
        }
    }
}
