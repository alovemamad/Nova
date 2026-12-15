package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.UnstableComboEntry
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators
import java.util.Locale

data class MasqueAttemptSpec(
    val sni: String,
    val masqueOverH2: Boolean,
    val ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
    val useFreshScan: Boolean = false,
    val suppressExitCountryH3: Boolean = false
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
            ipv6Enabled = ipv6,
            exitCountryH3 = if (suppressExitCountryH3) "" else base.exitCountryH3
        )
    }

    fun matchesCombo(other: MasqueAttemptSpec): Boolean =
        sni == other.sni &&
            masqueOverH2 == other.masqueOverH2 &&
            ipVersion == other.ipVersion &&
            suppressExitCountryH3 == other.suppressExitCountryH3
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

    fun shouldPrioritizeH3ForExitCountry(profile: VpnProfile): Boolean {
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE || profile.routeChain == RouteChain.TOR_REVERSE
        val isMasque = usesMasqueLadder(profile.routeChain, profile.aetherProtocol)
        val cleanExit = InputValidators.normalizeExitCountry(profile.exitCountryH3)
        return isMasque && !isReverse && baseIpVersion(profile) != MasqueIpVersion.V6 && cleanExit.isNotEmpty() && !profile.masqueOverH2
    }

    /**
     * Builds the sequential MASQUE SNI / carrier / IPv6 fallback ladder:
     * 1) Learned combo (if present for this network+operator & valid & not unstable)
     * 2) (a) SNIs from fallback list on current carrier
     * 3) (b) Alternate carrier & SNIs
     * 4) (c) If global IPv6 is present on the default network, --dual then -6 with profile SNI
     * If an active (carrier, sni, exitCountry) combo is marked unstable, demotes unstable steps
     * and inserts H3 without `--handshake-via` ahead of H2 / alternate SNIs.
     */
    fun buildSequence(
        profile: VpnProfile,
        fallbackList: List<String>,
        hasGlobalIpv6: Boolean,
        learnedCombo: LearnedMasqueCombo? = null,
        initialFreshScan: Boolean = false,
        networkOperatorKey: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): List<MasqueAttemptSpec> {
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE ||
            profile.routeChain == RouteChain.TOR_REVERSE
        val primaryH2 = if (isReverse) true else profile.masqueOverH2
        val cleanProfileSni = normalizeSniToken(profile.masqueSni)
        val cleanExitCountry = InputValidators.normalizeExitCountry(profile.exitCountryH3)
        val unstableStats = learnedCombo?.unstableComboStats.orEmpty()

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

        fun isSpecUnstable(spec: MasqueAttemptSpec): Boolean {
            if (unstableStats.isEmpty()) return false
            val carrier = spec.carrierTag(profile.aetherProtocol, profile.routeChain)
            val exitForSpec = if (spec.suppressExitCountryH3 || spec.masqueOverH2) "" else cleanExitCountry
            return LearnedComboPolicy.isComboUnstable(
                unstableStats = unstableStats,
                networkOperatorKey = networkOperatorKey,
                carrier = carrier,
                sni = spec.sni,
                exitCountry = exitForSpec,
                nowMs = nowMs
            )
        }

        val usableLearned = learnedCombo?.takeIf { lc ->
            lc.consecutiveFailures < LearnedComboPolicy.CLEAR_AFTER_CONSECUTIVE_FAILURES &&
                !LearnedComboPolicy.isComboUnstable(
                    unstableStats = unstableStats,
                    networkOperatorKey = networkOperatorKey,
                    carrier = if (lc.masqueOverH2 || isReverse) "h2" else "h3",
                    sni = lc.sni,
                    exitCountry = if (lc.masqueOverH2 || isReverse) "" else cleanExitCountry,
                    nowMs = nowMs
                )
        }

        val primarySpec = MasqueAttemptSpec(
            sni = cleanProfileSni,
            masqueOverH2 = primaryH2,
            ipVersion = baseIpVersion(profile),
            useFreshScan = initialFreshScan
        )
        val primaryExitH3Unstable = cleanExitCountry.isNotEmpty() &&
            !primaryH2 &&
            isSpecUnstable(primarySpec)

        val prioritizeH3 = shouldPrioritizeH3ForExitCountry(profile)
        if (prioritizeH3) {
            if (primaryExitH3Unstable) {
                // Step 1 on unstable H3+exit: try H3 without --handshake-via first
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = false,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = true
                        )
                    )
                }
            } else {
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
            }
            if (usableLearned != null && !usableLearned.masqueOverH2) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedSni = usableLearned.sni.trim()
                if (learnedIpUsable && (learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid)) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = false,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = primaryExitH3Unstable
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
            if (usableLearned != null && usableLearned.masqueOverH2) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedSni = usableLearned.sni.trim()
                if (learnedIpUsable && (learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid)) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = true,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }
        } else {
            if (usableLearned != null) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || hasGlobalIpv6
                val learnedH2 = if (isReverse) true else usableLearned.masqueOverH2
                val learnedSni = usableLearned.sni.trim()
                val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                if (learnedIpUsable && learnedSniValid) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = learnedH2,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan
                        )
                    )
                }
            }

            // (a) SNI list on current carrier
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

            // (b) After list exhausted on current carrier, try same SNI list on alternate carrier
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

        // Preserve remaining standard steps for IPv4 fallback coverage (preserving order when not prioritizedH3)
        if (!prioritizeH3) {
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

        if (unstableStats.isEmpty()) {
            return steps
        }
        val stableFirst = steps.filterNot { isSpecUnstable(it) }
        val unstableDemoted = steps.filter { isSpecUnstable(it) }
        return stableFirst + unstableDemoted
    }

    /**
     * Advances one step in the MASQUE ladder after a live tunnel drops or stalls,
     * ensuring the next attempt tries a different SNI / carrier / exit-mode / IP version.
     */
    fun nextOnDropOrStall(
        current: MasqueAttemptSpec?,
        profile: VpnProfile,
        fallbackList: List<String>,
        hasGlobalIpv6: Boolean,
        learnedCombo: LearnedMasqueCombo? = null,
        networkOperatorKey: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): MasqueAttemptSpec {
        val sequence = buildSequence(
            profile = profile,
            fallbackList = fallbackList,
            hasGlobalIpv6 = hasGlobalIpv6,
            learnedCombo = learnedCombo,
            initialFreshScan = true,
            networkOperatorKey = networkOperatorKey,
            nowMs = nowMs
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
            0
        } else {
            (idx + 1) % sequence.size
        }
        return sequence[nextIdx].copy(useFreshScan = true)
    }
}

object LearnedComboPolicy {
    const val CLEAR_AFTER_CONSECUTIVE_FAILURES = 2
    const val UNSTABLE_EVENT_THRESHOLD = 3
    const val UNSTABLE_WINDOW_MS = 10L * 60L * 1000L // 10 minutes
    const val UNSTABLE_COOLDOWN_MS = 30L * 60L * 1000L // 30 minutes
    private const val MAX_STORED_KEYS = 24

    fun unstableComboKey(
        networkOperatorKey: String,
        carrier: String,
        sni: String,
        exitCountry: String
    ): String {
        val op = networkOperatorKey.trim().lowercase(Locale.US)
        val car = carrier.trim().lowercase(Locale.US)
        val normalizedSni = MasqueFallbackLadder.normalizeSniToken(sni).lowercase(Locale.US)
        val normalizedExit = InputValidators.normalizeExitCountry(exitCountry).uppercase(Locale.US).ifEmpty { "NONE" }
        return "$op|$car|$normalizedSni|$normalizedExit"
    }

    fun isComboUnstable(
        unstableStats: Map<String, UnstableComboEntry>,
        networkOperatorKey: String,
        carrier: String,
        sni: String,
        exitCountry: String,
        nowMs: Long
    ): Boolean {
        if (unstableStats.isEmpty()) return false
        val key = unstableComboKey(networkOperatorKey, carrier, sni, exitCountry)
        val entry = unstableStats[key] ?: return false
        return entry.unstableUntilMs > nowMs
    }

    fun hasActiveUnstableExit(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        nowMs: Long
    ): String? {
        val combo = existing[networkOperatorKey] ?: return null
        return combo.unstableComboStats.values
            .firstOrNull { it.unstableUntilMs > nowMs && it.exitCountry.isNotBlank() }
            ?.exitCountry
    }

    /**
     * Records a dead tunnel / Zero-RX event for a specific `(networkOperatorKey, carrier, sni, exitCountry)` combo.
     * After >= 3 dead events within 10 minutes, marks that exact combination `"unstable"` for 30 minutes.
     */
    fun recordDeadTunnelEvent(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        carrier: String,
        sni: String,
        exitCountry: String,
        ipVersion: MasqueIpVersion = MasqueIpVersion.V4,
        masqueOverH2: Boolean = true,
        nowMs: Long
    ): Pair<Map<String, LearnedMasqueCombo>, Boolean> {
        if (networkOperatorKey.isBlank()) return existing to false
        val normExit = InputValidators.normalizeExitCountry(exitCountry)
        val normSni = MasqueFallbackLadder.normalizeSniToken(sni)
        val comboKey = unstableComboKey(networkOperatorKey, carrier, normSni, normExit)

        val currentRoot = existing[networkOperatorKey] ?: LearnedMasqueCombo(
            sni = normSni,
            masqueOverH2 = masqueOverH2,
            ipVersion = ipVersion,
            consecutiveFailures = CLEAR_AFTER_CONSECUTIVE_FAILURES,
            lastWorkedAtMs = 0L
        )
        val prevStats = currentRoot.unstableComboStats.filterValues { entry ->
            entry.unstableUntilMs > nowMs || entry.recentDeadEventsMs.any { nowMs - it <= UNSTABLE_WINDOW_MS }
        }
        val prevEntry = prevStats[comboKey] ?: UnstableComboEntry(
            exitCountry = normExit,
            carrier = carrier.lowercase(Locale.US),
            sni = normSni
        )
        val updatedEvents = prevEntry.recentDeadEventsMs.filter { nowMs - it <= UNSTABLE_WINDOW_MS } + nowMs
        val becameUnstable = updatedEvents.size >= UNSTABLE_EVENT_THRESHOLD
        val nextUntil = if (becameUnstable) {
            maxOf(prevEntry.unstableUntilMs, nowMs + UNSTABLE_COOLDOWN_MS)
        } else {
            prevEntry.unstableUntilMs
        }
        val updatedEntry = prevEntry.copy(
            recentDeadEventsMs = updatedEvents,
            unstableUntilMs = nextUntil,
            exitCountry = normExit,
            carrier = carrier.lowercase(Locale.US),
            sni = normSni
        )
        val updatedRoot = currentRoot.copy(
            unstableComboStats = prevStats + (comboKey to updatedEntry)
        )
        return (existing + (networkOperatorKey to updatedRoot)) to becameUnstable
    }

    fun clearUnstableForNetwork(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val current = existing[networkOperatorKey] ?: return existing
        if (current.unstableComboStats.isEmpty()) return existing
        return if (current.lastWorkedAtMs <= 0L) {
            existing - networkOperatorKey
        } else {
            existing + (networkOperatorKey to current.copy(unstableComboStats = emptyMap()))
        }
    }

    fun recordSuccess(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        spec: MasqueAttemptSpec,
        nowMs: Long
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val updated = LinkedHashMap<String, LearnedMasqueCombo>()
        updated.putAll(existing)
        val preservedUnstable = existing[networkOperatorKey]?.unstableComboStats
            ?.filterValues { it.unstableUntilMs > nowMs || it.recentDeadEventsMs.any { ts -> nowMs - ts <= UNSTABLE_WINDOW_MS } }
            .orEmpty()
        updated[networkOperatorKey] = LearnedMasqueCombo(
            sni = spec.sni,
            masqueOverH2 = spec.masqueOverH2,
            ipVersion = spec.ipVersion,
            consecutiveFailures = 0,
            lastWorkedAtMs = nowMs,
            unstableComboStats = preservedUnstable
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
            if (current.unstableComboStats.isNotEmpty()) {
                existing + (networkOperatorKey to current.copy(consecutiveFailures = nextFailures, lastWorkedAtMs = 0L))
            } else {
                existing - networkOperatorKey
            }
        } else {
            existing + (networkOperatorKey to current.copy(consecutiveFailures = nextFailures))
        }
    }
}
