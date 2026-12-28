package app.novavpn.core.tun

import app.novavpn.core.net.OperatorConfigCatalog
import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.LearnedMasqueCombo
import app.novavpn.domain.model.MasqueIpVersion
import app.novavpn.domain.model.OperatorId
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
    val suppressExitCountryH3: Boolean = false,
    val usesPsiphon: Boolean = false,
    val protocolOverride: AetherProtocol? = null,
    val opener: String = "",
    val endpointOverride: String? = null,
    val handshakeVia: String = ""
) {
    fun carrierTag(protocol: AetherProtocol, routeChain: RouteChain): String {
        if (routeChain == RouteChain.PSIPHON_REVERSE || routeChain == RouteChain.TOR_REVERSE) {
            return "h2"
        }
        val effProtocol = protocolOverride ?: protocol
        val base = when (effProtocol) {
            AetherProtocol.WIREGUARD, AetherProtocol.WARP_IN_WARP -> "wg"
            else -> if (masqueOverH2) "h2" else "h3"
        }
        return when {
            (usesPsiphon || routeChain == RouteChain.AETHER_PSIPHON) && base != "wg" -> "$base+psiphon"
            base == "h3" && handshakeVia.isNotBlank() -> "h3+via"
            else -> base
        }
    }

    fun applyToProfile(base: VpnProfile): VpnProfile {
        val effProtocol = protocolOverride ?: base.aetherProtocol
        val effOpener = opener.ifEmpty { base.opener }
        val isReverse = base.routeChain == RouteChain.PSIPHON_REVERSE ||
            base.routeChain == RouteChain.TOR_REVERSE
        val effectiveH2 = if (isReverse) true else masqueOverH2
        val effectiveRoute = when {
            usesPsiphon && !isReverse && effProtocol != AetherProtocol.WIREGUARD ->
                RouteChain.AETHER_PSIPHON
            !effectiveH2 && handshakeVia.isNotBlank() && !isReverse && effProtocol != AetherProtocol.WIREGUARD ->
                RouteChain.AETHER
            else -> base.routeChain
        }
        val (ipv4, ipv6) = when (ipVersion) {
            MasqueIpVersion.V4 -> true to base.ipv6Enabled
            MasqueIpVersion.DUAL -> true to true
            MasqueIpVersion.V6 -> false to true
        }
        return base.copy(
            routeChain = effectiveRoute,
            aetherProtocol = effProtocol,
            masqueSni = sni,
            masqueOverH2 = effectiveH2,
            ipv4Enabled = ipv4,
            ipv6Enabled = ipv6,
            exitCountry = when {
                suppressExitCountryH3 -> ""
                !effectiveH2 && handshakeVia.isNotBlank() -> handshakeVia
                else -> base.effectiveExitCountry
            },
            legacyExitCountryH3 = "",
            opener = effOpener
        )
    }

    fun matchesCombo(other: MasqueAttemptSpec): Boolean =
        sni == other.sni &&
            masqueOverH2 == other.masqueOverH2 &&
            ipVersion == other.ipVersion &&
            suppressExitCountryH3 == other.suppressExitCountryH3 &&
            usesPsiphon == other.usesPsiphon &&
            protocolOverride == other.protocolOverride &&
            opener == other.opener &&
            endpointOverride == other.endpointOverride &&
            handshakeVia == other.handshakeVia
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

    internal fun isDefaultOrAutoSni(raw: String): Boolean {
        val t = raw.trim()
        return t.isEmpty() ||
            t.equals(VpnProfile.AUTO_MASQUE_SNI, ignoreCase = true) ||
            t.equals(VpnProfile.BASE_MASQUE_SNI, ignoreCase = true) ||
            t.equals(VpnProfile.DEFAULT_MASQUE_SNI, ignoreCase = true)
    }

    fun shouldPrioritizeH3ForExitCountry(profile: VpnProfile): Boolean {
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE || profile.routeChain == RouteChain.TOR_REVERSE
        val isMasque = usesMasqueLadder(profile.routeChain, profile.aetherProtocol)
        val cleanExit = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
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
    fun isTwoLetterCountryCode(exitCountry: String): Boolean =
        InputValidators.normalizeExitCountry(exitCountry).matches(Regex("^[A-Za-z]{2}$"))

    fun buildSequence(
        profile: VpnProfile,
        fallbackList: List<String>,
        hasGlobalIpv6: Boolean,
        learnedCombo: LearnedMasqueCombo? = null,
        initialFreshScan: Boolean = false,
        networkOperatorKey: String = "",
        nowMs: Long = System.currentTimeMillis(),
        operatorId: OperatorId = OperatorId.AUTO,
        allowCarrierAlternation: Boolean = true,
        h2V6DataPlaneOk: Boolean = false,
        ignoreH3MarkForFirstAttempt: Boolean = false,
        h3ViaAvailable: Boolean = false,
        preferH3PsiphonFirst: Boolean = false
    ): List<MasqueAttemptSpec> {
        val allowIpv6 = hasGlobalIpv6 && h2V6DataPlaneOk
        val isReverse = profile.routeChain == RouteChain.PSIPHON_REVERSE ||
            profile.routeChain == RouteChain.TOR_REVERSE
        val supportsAlternation = allowCarrierAlternation &&
            supportsCarrierAlternation(profile.routeChain, profile.aetherProtocol)
        val operatorPreset = if (operatorId != OperatorId.AUTO && operatorId != OperatorId.OTHER) {
            OperatorConfigCatalog.presetFor(operatorId)
        } else {
            null
        }
        val primaryH2 = when {
            isReverse -> true
            !allowCarrierAlternation -> profile.masqueOverH2
            operatorPreset != null && supportsAlternation -> operatorPreset.prefersH2OverH3
            else -> profile.masqueOverH2
        }
        val cleanProfileSni = normalizeSniToken(profile.masqueSni)
        val hasCustomProfileSni = !isDefaultOrAutoSni(profile.masqueSni)
        val cleanExitCountry = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        val hasCountryExit = !isReverse && supportsAlternation && isTwoLetterCountryCode(cleanExitCountry)
        val h3Blocked = LearnedComboPolicy.isPlainH3Blocked(learnedCombo, nowMs)
        val h3ViaBlocked = LearnedComboPolicy.isHandshakeViaBlocked(learnedCombo, networkOperatorKey, nowMs)
        val learnedViaCountry = InputValidators.normalizeExitCountry(learnedCombo?.lastHandshakeVia.orEmpty())
            .ifBlank { cleanExitCountry }
        val allowH3Via = !h3ViaBlocked && (h3ViaAvailable || learnedViaCountry.isNotEmpty())
        val unstableStats = learnedCombo?.unstableComboStats.orEmpty()

        val rawMergedFallback = if (operatorPreset != null) {
            OperatorConfigCatalog.mergeSniFallbackForOperator(operatorPreset.id, fallbackList)
        } else {
            fallbackList
        }
        val sanitizedFallback = rawMergedFallback
            .map { normalizeSniToken(it) }
            .filter { it.isNotEmpty() && InputValidators.validateMasqueSni(it, allowEmpty = false).isValid }
            .distinct()
            .ifEmpty { VpnProfile.DEFAULT_SNI_FALLBACK_LIST }

        // User's manually chosen SNI always comes first; default/auto profiles use the operator start order.
        val sniOrder = buildList {
            if (hasCustomProfileSni || operatorPreset?.id != OperatorId.MCI) {
                add(cleanProfileSni)
            }
            for (sni in sanitizedFallback) {
                if (sni !in this) add(sni)
            }
            if (cleanProfileSni !in this) {
                add(cleanProfileSni)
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
            val exitForSpec = if (spec.suppressExitCountryH3 || (spec.masqueOverH2 && !spec.usesPsiphon)) "" else cleanExitCountry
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
            val h2 = lc.masqueOverH2 || isReverse
            val carrierLockedMismatch = !allowCarrierAlternation && h2 != primaryH2
            val isLearnedPlainH3 = !h2 && lc.lastHandshakeVia.isBlank()
            val isLearnedViaH3 = !h2 && lc.lastHandshakeVia.isNotBlank()
            val blockedByH3Flag = (h3Blocked && isLearnedPlainH3 && !ignoreH3MarkForFirstAttempt) ||
                (h3ViaBlocked && isLearnedViaH3)
            val invalidPlainH2WithCountry = hasCountryExit && h2 && !lc.usesPsiphon
            val lcCarrier = when {
                isReverse -> "h2"
                h2 && lc.usesPsiphon -> "h2+psiphon"
                h2 -> "h2"
                else -> "h3"
            }
            val lcExit = if (h2 && !lc.usesPsiphon) "" else cleanExitCountry
            !carrierLockedMismatch &&
                lc.consecutiveFailures < LearnedComboPolicy.CLEAR_AFTER_CONSECUTIVE_FAILURES &&
                !blockedByH3Flag &&
                !invalidPlainH2WithCountry &&
                !LearnedComboPolicy.isComboUnstable(
                    unstableStats = unstableStats,
                    networkOperatorKey = networkOperatorKey,
                    carrier = lcCarrier,
                    sni = lc.sni,
                    exitCountry = lcExit,
                    nowMs = nowMs
                )
        }

        val primarySpec = MasqueAttemptSpec(
            sni = cleanProfileSni,
            masqueOverH2 = primaryH2,
            ipVersion = baseIpVersion(profile),
            useFreshScan = initialFreshScan,
            usesPsiphon = hasCountryExit && primaryH2
        )
        val primaryExitH3Unstable = cleanExitCountry.isNotEmpty() &&
            !primaryH2 &&
            isSpecUnstable(primarySpec.copy(usesPsiphon = false))

        // Round 16 (P1 + P2): When QUIC is open and H3 recently succeeded on this network key
        // (for any country), prioritize H3+psiphon -> H3+handshake-via -> H2+psiphon ahead of learned H2.
        if (hasCountryExit && preferH3PsiphonFirst) {
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = true,
                        handshakeVia = ""
                    )
                )
            }
            if (allowH3Via) {
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = false,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            usesPsiphon = false,
                            handshakeVia = cleanExitCountry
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
                        useFreshScan = initialFreshScan,
                        usesPsiphon = true,
                        handshakeVia = ""
                    )
                )
            }
        }

        if (operatorPreset?.id == OperatorId.MCI && !isReverse && supportsAlternation) {
            // 1. Learned per-network combo still wins over operator preset start order
            //    (unless P2 evidence forces H3+psiphon ahead of learned H2).
            if (usableLearned != null && !(preferH3PsiphonFirst && hasCountryExit && usableLearned.masqueOverH2)) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
                val learnedSni = usableLearned.sni.trim()
                val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                if (learnedIpUsable && learnedSniValid) {
                    val savedVia = if (!usableLearned.masqueOverH2) usableLearned.lastHandshakeVia else ""
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = usableLearned.masqueOverH2,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = !usableLearned.masqueOverH2 && primaryExitH3Unstable && savedVia.isBlank(),
                            usesPsiphon = (hasCountryExit && usableLearned.masqueOverH2) || savedVia.isNotBlank(),
                            handshakeVia = savedVia
                        )
                    )
                }
            }

            // R2: When plain H3 is blocked, H3+handshake-via MUST remain eligible (never skipped by plain-H3 mark).
            if (h3Blocked && allowH3Via) {
                val viaCc = learnedViaCountry.ifBlank { "DE" }
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = false,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            usesPsiphon = true,
                            handshakeVia = viaCc
                        )
                    )
                }
            }

            // 2. MCI H3 IPv4 with opener stun + quic-v2 (skipped when plain H3 is blocked unless manual first attempt)
            if (!h3Blocked || ignoreH3MarkForFirstAttempt) {
                val h3Openers = if (profile.opener.isBlank()) {
                    operatorPreset.preferredH3Openers.ifEmpty { listOf("stun", "quic-v2") }
                } else {
                    listOf(profile.opener.trim().lowercase(Locale.US))
                }
                for (sni in sniOrder) {
                    for (op in h3Openers) {
                        addUnique(
                            MasqueAttemptSpec(
                                sni = sni,
                                masqueOverH2 = false,
                                ipVersion = MasqueIpVersion.V4,
                                useFreshScan = initialFreshScan,
                                suppressExitCountryH3 = primaryExitH3Unstable,
                                usesPsiphon = false,
                                opener = op
                            )
                        )
                    }
                }
            }

            // 3. MCI H2 IPv4 FIRST (all IPv4 options before any IPv6 attempt)
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = true,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = hasCountryExit
                    )
                )
            }

            // 4. MCI H2 IPv6 with SNI www.chess.com ONLY after all IPv4 options fail AND v6 data-plane is verified
            if (allowIpv6) {
                val v6Sni = operatorPreset.ipv6PreferredSni ?: "www.chess.com"
                addUnique(
                    MasqueAttemptSpec(
                        sni = v6Sni,
                        masqueOverH2 = true,
                        ipVersion = MasqueIpVersion.V6,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = hasCountryExit
                    )
                )
            }

            // 5. MCI WireGuard last
            if (!hasCountryExit) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = "",
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        protocolOverride = AetherProtocol.WIREGUARD
                    )
                )
            }
        } else if (operatorPreset?.id == OperatorId.IRANCELL && !isReverse && supportsAlternation) {
            // 1. Learned combo still wins first
            if (usableLearned != null) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
                val learnedSni = usableLearned.sni.trim()
                val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                if (learnedIpUsable && learnedSniValid) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = usableLearned.masqueOverH2,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = !usableLearned.masqueOverH2 && primaryExitH3Unstable,
                            usesPsiphon = hasCountryExit && usableLearned.masqueOverH2
                        )
                    )
                }
            }

            // 2. First H3 attempt (chatgpt.com by default, unless custom SNI chosen)
            if (!h3Blocked) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sniOrder.first(),
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        suppressExitCountryH3 = primaryExitH3Unstable,
                        usesPsiphon = false
                    )
                )
            }

            // 3. Early WireGuard rung right after the first H3 attempt
            if (!hasCountryExit) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = "",
                        masqueOverH2 = false,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        protocolOverride = AetherProtocol.WIREGUARD
                    )
                )
            }

            // 4. Remaining H3 SNIs
            if (!h3Blocked) {
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = false,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = primaryExitH3Unstable,
                            usesPsiphon = false
                        )
                    )
                }
            }

            // 5. H2 IPv4 SNIs (+ Psiphon when exit country set)
            for (sni in sniOrder) {
                addUnique(
                    MasqueAttemptSpec(
                        sni = sni,
                        masqueOverH2 = true,
                        ipVersion = MasqueIpVersion.V4,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = hasCountryExit
                    )
                )
            }

            // 6. IPv6 fallback only when global IPv6 and data-plane check both pass
            if (allowIpv6) {
                val ipv6H2 = if (h3Blocked) true else false
                addUnique(
                    MasqueAttemptSpec(
                        sni = sniOrder.first(),
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.DUAL,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = ipv6H2 && hasCountryExit
                    )
                )
                addUnique(
                    MasqueAttemptSpec(
                        sni = sniOrder.first(),
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.V6,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = ipv6H2 && hasCountryExit
                    )
                )
            }
        } else if (hasCountryExit) {
            // 1. Valid learned combo supporting the requested exit country
            //    (unless P2 evidence forces H3+psiphon ahead of learned H2).
            if (usableLearned != null && !(preferH3PsiphonFirst && usableLearned.masqueOverH2)) {
                val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
                val learnedSni = usableLearned.sni.trim()
                val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                if (learnedIpUsable && learnedSniValid) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = learnedSni,
                            masqueOverH2 = usableLearned.masqueOverH2,
                            ipVersion = usableLearned.ipVersion,
                            useFreshScan = initialFreshScan,
                            suppressExitCountryH3 = !usableLearned.masqueOverH2 && primaryExitH3Unstable,
                            usesPsiphon = usableLearned.masqueOverH2 && usableLearned.usesPsiphon
                        )
                    )
                }
            }

            if (primaryH2) {
                // Operator prefers H2 (e.g. Rightel): try H2 + Psiphon first, then H3 if not blocked
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = true,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            usesPsiphon = true
                        )
                    )
                }
                if (!h3Blocked) {
                    for (sni in sniOrder) {
                        addUnique(
                            MasqueAttemptSpec(
                                sni = sni,
                                masqueOverH2 = false,
                                ipVersion = MasqueIpVersion.V4,
                                useFreshScan = initialFreshScan,
                                suppressExitCountryH3 = primaryExitH3Unstable,
                                usesPsiphon = false
                            )
                        )
                    }
                }
            } else {
                // 2. H3+psiphon, H3+--handshake-via (when available)
                if (!h3Blocked) {
                    val tryH3PsiphonFirst = profile.routeChain == RouteChain.AETHER_PSIPHON || preferH3PsiphonFirst
                    if (!tryH3PsiphonFirst) {
                        for (sni in sniOrder) {
                            addUnique(
                                MasqueAttemptSpec(
                                    sni = sni,
                                    masqueOverH2 = false,
                                    ipVersion = MasqueIpVersion.V4,
                                    useFreshScan = initialFreshScan,
                                    suppressExitCountryH3 = primaryExitH3Unstable,
                                    usesPsiphon = false
                                )
                            )
                        }
                    }
                    for (sni in sniOrder) {
                        addUnique(
                            MasqueAttemptSpec(
                                sni = sni,
                                masqueOverH2 = false,
                                ipVersion = MasqueIpVersion.V4,
                                useFreshScan = initialFreshScan,
                                suppressExitCountryH3 = primaryExitH3Unstable,
                                usesPsiphon = true,
                                handshakeVia = ""
                            )
                        )
                    }
                    if (allowH3Via) {
                        for (sni in sniOrder) {
                            addUnique(
                                MasqueAttemptSpec(
                                    sni = sni,
                                    masqueOverH2 = false,
                                    ipVersion = MasqueIpVersion.V4,
                                    useFreshScan = initialFreshScan,
                                    suppressExitCountryH3 = primaryExitH3Unstable,
                                    usesPsiphon = false,
                                    handshakeVia = cleanExitCountry
                                )
                            )
                        }
                    }
                    if (tryH3PsiphonFirst) {
                        for (sni in sniOrder) {
                            addUnique(
                                MasqueAttemptSpec(
                                    sni = sni,
                                    masqueOverH2 = false,
                                    ipVersion = MasqueIpVersion.V4,
                                    useFreshScan = initialFreshScan,
                                    suppressExitCountryH3 = primaryExitH3Unstable,
                                    usesPsiphon = false
                                )
                            )
                        }
                    }
                }

                // 3. H2 + Psiphon (never plain H2 without Psiphon when exit country is set)
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = true,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan,
                            usesPsiphon = true
                        )
                    )
                }
            }

            // 4. IPv6 fallback only when global IPv6 and data-plane check both pass
            if (allowIpv6) {
                val ipv6H2 = if (h3Blocked) true else primaryH2
                val ipv6Psiphon = ipv6H2
                addUnique(
                    MasqueAttemptSpec(
                        sni = cleanProfileSni,
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.DUAL,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = ipv6Psiphon
                    )
                )
                addUnique(
                    MasqueAttemptSpec(
                        sni = cleanProfileSni,
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.V6,
                        useFreshScan = initialFreshScan,
                        usesPsiphon = ipv6Psiphon
                    )
                )
            }
        } else {
            val prioritizeH3 = shouldPrioritizeH3ForExitCountry(profile) && !h3Blocked
            if (prioritizeH3) {
                if (primaryExitH3Unstable) {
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
                    val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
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
                if (supportsAlternation) {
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
                        val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
                        val learnedSni = usableLearned.sni.trim()
                        if (learnedIpUsable && (learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid)) {
                            addUnique(
                                MasqueAttemptSpec(
                                    sni = learnedSni,
                                    masqueOverH2 = true,
                                    ipVersion = usableLearned.ipVersion,
                                    useFreshScan = initialFreshScan,
                                    usesPsiphon = usableLearned.usesPsiphon
                                )
                            )
                        }
                    }
                }
            } else {
                if (usableLearned != null) {
                    val learnedIpUsable = usableLearned.ipVersion == MasqueIpVersion.V4 || allowIpv6
                    val learnedH2 = if (isReverse) true else usableLearned.masqueOverH2
                    val learnedSni = usableLearned.sni.trim()
                    val learnedSniValid = learnedSni.isEmpty() || InputValidators.validateMasqueSni(learnedSni, allowEmpty = true).isValid
                    if (learnedIpUsable && learnedSniValid) {
                        addUnique(
                            MasqueAttemptSpec(
                                sni = learnedSni,
                                masqueOverH2 = learnedH2,
                                ipVersion = usableLearned.ipVersion,
                                useFreshScan = initialFreshScan,
                                usesPsiphon = if (isReverse) false else usableLearned.usesPsiphon
                            )
                        )
                    }
                }

                // (a) SNI list on current carrier (skip H3 when H3 is blocked)
                val effectivePrimaryH2 = if (h3Blocked && supportsAlternation) true else primaryH2
                for (sni in sniOrder) {
                    addUnique(
                        MasqueAttemptSpec(
                            sni = sni,
                            masqueOverH2 = effectivePrimaryH2,
                            ipVersion = MasqueIpVersion.V4,
                            useFreshScan = initialFreshScan
                        )
                    )
                }

                // (b) After list exhausted on current carrier, try alternate carrier (skip H3 if blocked)
                if (supportsAlternation && !h3Blocked) {
                    val secondaryH2 = !effectivePrimaryH2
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

            // (c) If global IPv6 and data-plane check both pass, try --dual then -6 with profile SNI
            if (allowIpv6) {
                val ipv6H2 = if (h3Blocked && supportsAlternation) true else primaryH2
                addUnique(
                    MasqueAttemptSpec(
                        sni = cleanProfileSni,
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.DUAL,
                        useFreshScan = initialFreshScan
                    )
                )
                addUnique(
                    MasqueAttemptSpec(
                        sni = cleanProfileSni,
                        masqueOverH2 = ipv6H2,
                        ipVersion = MasqueIpVersion.V6,
                        useFreshScan = initialFreshScan
                    )
                )
            }
        }

        val finalOrdered = if (unstableStats.isEmpty()) {
            steps
        } else {
            val stableFirst = steps.filterNot { isSpecUnstable(it) }
            val unstableDemoted = steps.filter { isSpecUnstable(it) }
            stableFirst + unstableDemoted
        }
        // R3: Manual user Connect always tries H3 on its very first attempt, ignoring any active H3 mark.
        if (ignoreH3MarkForFirstAttempt && !isReverse && supportsAlternation && finalOrdered.firstOrNull()?.masqueOverH2 != false) {
            val firstH3 = finalOrdered.firstOrNull { !it.masqueOverH2 && it.protocolOverride != AetherProtocol.WIREGUARD }
                ?: MasqueAttemptSpec(
                    sni = sniOrder.first(),
                    masqueOverH2 = false,
                    ipVersion = MasqueIpVersion.V4,
                    useFreshScan = initialFreshScan,
                    usesPsiphon = learnedViaCountry.isNotEmpty() && !h3ViaBlocked,
                    handshakeVia = if (!h3ViaBlocked) learnedViaCountry else ""
                )
            return listOf(firstH3) + finalOrdered.filterNot { it.matchesCombo(firstH3) }
        }
        return finalOrdered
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
        nowMs: Long = System.currentTimeMillis(),
        operatorId: OperatorId = OperatorId.AUTO,
        h2V6DataPlaneOk: Boolean = false
    ): MasqueAttemptSpec {
        val sequence = buildSequence(
            profile = profile,
            fallbackList = fallbackList,
            hasGlobalIpv6 = hasGlobalIpv6,
            learnedCombo = learnedCombo,
            initialFreshScan = true,
            networkOperatorKey = networkOperatorKey,
            nowMs = nowMs,
            operatorId = operatorId,
            h2V6DataPlaneOk = h2V6DataPlaneOk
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
    const val H3_BLOCKED_COOLDOWN_MS = 30L * 60L * 1000L // 30 minutes (R3)
    const val FULL_LADDER_FAIL_CLEAR_THRESHOLD = 3
    const val H3_FRESH_HISTORY_MS = 24L * 60L * 60L * 1000L // 24 hours
    const val HANDSHAKE_VIA_COOLDOWN_MS = 30L * 60L * 1000L // 30 minutes
    const val WG_SESSION_BLOCK_TTL_MS = 30L * 60L * 1000L // 30 minutes
    const val H2_SUSPICIOUS_TTL_MS = 30L * 60L * 1000L // 30 minutes
    const val WG_SUSPICIOUS_TTL_MS = 30L * 60L * 1000L // 30 minutes
    private const val MAX_STORED_KEYS = 24
    private val inMemoryHandshakeViaBlocks = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val inMemoryWgFailures = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()
    private val inMemoryH2Suspicious = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val inMemoryWgSuspicious = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val inMemoryFullLadderFailures = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun h2SuspiciousKey(networkOperatorKey: String, ipVersion: MasqueIpVersion?): String =
        if (ipVersion != null) "$networkOperatorKey|${ipVersion.logTag}" else networkOperatorKey

    fun markH2Suspicious(networkOperatorKey: String, nowMs: Long, ipVersion: MasqueIpVersion? = null) {
        if (networkOperatorKey.isBlank()) return
        inMemoryH2Suspicious[h2SuspiciousKey(networkOperatorKey, ipVersion)] = nowMs + H2_SUSPICIOUS_TTL_MS
    }

    fun isH2Suspicious(networkOperatorKey: String, nowMs: Long, ipVersion: MasqueIpVersion? = null): Boolean {
        if (networkOperatorKey.isBlank()) return false
        val scopedUntil = inMemoryH2Suspicious[h2SuspiciousKey(networkOperatorKey, ipVersion)]
        if (scopedUntil != null && scopedUntil > nowMs) return true
        // When checking without an explicit IP family, never let a v6-only failure poison all H2.
        if (ipVersion == null) {
            val v4Until = inMemoryH2Suspicious["$networkOperatorKey|${MasqueIpVersion.V4.logTag}"]
            return v4Until != null && v4Until > nowMs
        }
        return false
    }

    fun clearH2Suspicious(networkOperatorKey: String, ipVersion: MasqueIpVersion? = null) {
        if (networkOperatorKey.isBlank()) return
        if (ipVersion != null) {
            inMemoryH2Suspicious.remove(h2SuspiciousKey(networkOperatorKey, ipVersion))
        } else {
            inMemoryH2Suspicious.remove(networkOperatorKey)
            MasqueIpVersion.entries.forEach { v ->
                inMemoryH2Suspicious.remove("$networkOperatorKey|${v.logTag}")
            }
        }
    }

    fun markWgSuspicious(networkOperatorKey: String, nowMs: Long) {
        if (networkOperatorKey.isBlank()) return
        inMemoryWgSuspicious[networkOperatorKey] = nowMs + WG_SUSPICIOUS_TTL_MS
        markWgFailedInSession(networkOperatorKey, nowMs)
    }

    fun isWgSuspicious(networkOperatorKey: String, nowMs: Long): Boolean {
        if (networkOperatorKey.isBlank()) return false
        val until = inMemoryWgSuspicious[networkOperatorKey] ?: return false
        return until > nowMs
    }

    fun clearWgSuspicious(networkOperatorKey: String) {
        if (networkOperatorKey.isNotBlank()) inMemoryWgSuspicious.remove(networkOperatorKey)
    }

    fun markWgFailedInSession(networkOperatorKey: String, nowMs: Long): Int {
        if (networkOperatorKey.isBlank()) return 0
        val prev = inMemoryWgFailures[networkOperatorKey]
        val nextCount = if (prev != null && prev.second > nowMs) prev.first + 1 else 1
        inMemoryWgFailures[networkOperatorKey] = nextCount to (nowMs + WG_SESSION_BLOCK_TTL_MS)
        return nextCount
    }

    fun wgFailCountInSession(networkOperatorKey: String, nowMs: Long): Int {
        if (networkOperatorKey.isBlank()) return 0
        val entry = inMemoryWgFailures[networkOperatorKey] ?: return 0
        return if (entry.second > nowMs) entry.first else 0
    }

    fun isWgBlockedInSession(networkOperatorKey: String, nowMs: Long): Boolean =
        wgFailCountInSession(networkOperatorKey, nowMs) >= 1

    fun clearWgFailuresInSession(networkOperatorKey: String) {
        if (networkOperatorKey.isNotBlank()) inMemoryWgFailures.remove(networkOperatorKey)
    }

    internal fun clearInMemoryBlocks() {
        inMemoryHandshakeViaBlocks.clear()
        inMemoryWgFailures.clear()
        inMemoryH2Suspicious.clear()
        inMemoryWgSuspicious.clear()
        inMemoryFullLadderFailures.clear()
    }

    /**
     * R3: Records a full-ladder failure (all routes failed) on [networkOperatorKey].
     * Returns true when consecutive full failures reach [FULL_LADDER_FAIL_CLEAR_THRESHOLD] (3),
     * signaling that marks and learned combo for this key should be auto-cleared and retried fresh.
     */
    fun recordFullLadderFailure(networkOperatorKey: String): Boolean {
        if (networkOperatorKey.isBlank()) return false
        val next = inMemoryFullLadderFailures.compute(networkOperatorKey) { _, prev -> (prev ?: 0) + 1 } ?: 1
        return next >= FULL_LADDER_FAIL_CLEAR_THRESHOLD
    }

    fun resetFullLadderFailures(networkOperatorKey: String) {
        if (networkOperatorKey.isNotBlank()) inMemoryFullLadderFailures.remove(networkOperatorKey)
    }

    fun clearAllForKey(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        inMemoryHandshakeViaBlocks.remove(networkOperatorKey)
        inMemoryWgFailures.remove(networkOperatorKey)
        inMemoryWgSuspicious.remove(networkOperatorKey)
        inMemoryFullLadderFailures.remove(networkOperatorKey)
        clearH2Suspicious(networkOperatorKey, null)
        return existing - networkOperatorKey
    }

    fun effectiveHandshakeViaForRetry(
        profile: VpnProfile,
        learnedCombo: LearnedMasqueCombo?,
        defaultCountry: String = "US"
    ): String {
        val fromProfile = InputValidators.normalizeExitCountry(profile.effectiveExitCountry)
        if (MasqueFallbackLadder.isTwoLetterCountryCode(fromProfile)) return fromProfile.uppercase(Locale.US)
        val fromLearned = InputValidators.normalizeExitCountry(learnedCombo?.lastHandshakeVia.orEmpty())
        if (MasqueFallbackLadder.isTwoLetterCountryCode(fromLearned)) return fromLearned.uppercase(Locale.US)
        return defaultCountry.uppercase(Locale.US)
    }

    fun isHandshakeViaBlocked(
        combo: LearnedMasqueCombo?,
        networkOperatorKey: String,
        nowMs: Long
    ): Boolean {
        if (combo != null && (combo.h3ViaBlockedUntilMs > nowMs || combo.handshakeViaBlockedUntilMs > nowMs)) return true
        if (networkOperatorKey.isNotBlank()) {
            val memUntil = inMemoryHandshakeViaBlocks[networkOperatorKey] ?: 0L
            if (memUntil > nowMs) return true
        }
        return false
    }

    fun markHandshakeViaBlocked(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        nowMs: Long
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val until = nowMs + HANDSHAKE_VIA_COOLDOWN_MS
        inMemoryHandshakeViaBlocks[networkOperatorKey] = until
        val prev = existing[networkOperatorKey]
        val nextCombo = prev?.copy(
            h3ViaBlockedUntilMs = maxOf(prev.h3ViaBlockedUntilMs, until),
            handshakeViaBlockedUntilMs = maxOf(prev.handshakeViaBlockedUntilMs, until)
        ) ?: LearnedMasqueCombo(
            sni = "",
            masqueOverH2 = false,
            consecutiveFailures = 0,
            lastWorkedAtMs = 0L,
            h3ViaBlockedUntilMs = until,
            handshakeViaBlockedUntilMs = until
        )
        return existing + (networkOperatorKey to nextCombo)
    }

    /** J3: Cooldown (10 min) for a (network, handshakeVia) gateway whose handoff failed. */
    const val HANDOFF_GATEWAY_COOLDOWN_MS = 10L * 60_000L
    val PSIPHON_VIA_ROTATION_COUNTRIES = listOf("US", "DE", "NL", "GB", "FR", "CA")
    private val inMemoryHandoffGatewayBlocks = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun handoffGatewayKey(networkOperatorKey: String, handshakeVia: String): String =
        "${networkOperatorKey.trim().lowercase(Locale.US)}|${handshakeVia.trim().uppercase(Locale.US)}"

    fun markHandoffGatewayFailed(networkOperatorKey: String, handshakeVia: String, nowMs: Long) {
        if (networkOperatorKey.isBlank()) return
        inMemoryHandoffGatewayBlocks[handoffGatewayKey(networkOperatorKey, handshakeVia)] =
            nowMs + HANDOFF_GATEWAY_COOLDOWN_MS
    }

    fun isHandoffGatewayFailed(networkOperatorKey: String, handshakeVia: String, nowMs: Long): Boolean {
        if (networkOperatorKey.isBlank()) return false
        val until = inMemoryHandoffGatewayBlocks[handoffGatewayKey(networkOperatorKey, handshakeVia)] ?: return false
        return until > nowMs
    }

    /**
     * J3: Rotates through [PSIPHON_VIA_ROTATION_COUNTRIES] only when exit country is auto.
     * If the user pinned a specific country (e.g. "US"), never rotate.
     */
    fun nextHandshakeViaCountry(
        requestedExitCountry: String,
        currentVia: String,
        networkOperatorKey: String,
        nowMs: Long
    ): String {
        val normReq = InputValidators.normalizeExitCountry(requestedExitCountry)
        if (normReq.isNotEmpty() && !normReq.equals("AUTO", ignoreCase = true)) {
            return normReq
        }
        val normCur = InputValidators.normalizeExitCountry(currentVia)
        val startIdx = PSIPHON_VIA_ROTATION_COUNTRIES.indexOfFirst { it.equals(normCur, ignoreCase = true) }
        for (offset in 1..PSIPHON_VIA_ROTATION_COUNTRIES.size) {
            val cand = PSIPHON_VIA_ROTATION_COUNTRIES[(startIdx + offset).mod(PSIPHON_VIA_ROTATION_COUNTRIES.size)]
            if (!isHandoffGatewayFailed(networkOperatorKey, cand, nowMs)) {
                return cand
            }
        }
        return PSIPHON_VIA_ROTATION_COUNTRIES.first()
    }

    fun isPlainH3Blocked(combo: LearnedMasqueCombo?, nowMs: Long): Boolean =
        combo != null && (combo.plainH3BlockedUntilMs > nowMs || combo.h3BlockedUntilMs > nowMs)

    fun isH3Blocked(combo: LearnedMasqueCombo?, nowMs: Long): Boolean =
        isPlainH3Blocked(combo, nowMs)

    fun isH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        nowMs: Long
    ): Boolean {
        if (networkOperatorKey.isBlank()) return false
        return isPlainH3Blocked(existing[networkOperatorKey], nowMs)
    }

    /**
     * Marks ONLY plain H3 (no --handshake-via) blocked on this network.
     * Never blocks H3+handshake-via.
     */
    fun markPlainH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        nowMs: Long
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val until = nowMs + H3_BLOCKED_COOLDOWN_MS
        val prev = existing[networkOperatorKey]
        val nextCombo = if (prev == null) {
            LearnedMasqueCombo(
                sni = "",
                masqueOverH2 = true,
                consecutiveFailures = CLEAR_AFTER_CONSECUTIVE_FAILURES,
                lastWorkedAtMs = 0L,
                h3BlockedUntilMs = until,
                plainH3BlockedUntilMs = until,
                lastH3PlainFailAtMs = nowMs
            )
        } else if (!prev.masqueOverH2 && prev.lastHandshakeVia.isBlank()) {
            prev.copy(
                consecutiveFailures = CLEAR_AFTER_CONSECUTIVE_FAILURES,
                lastWorkedAtMs = 0L,
                h3BlockedUntilMs = maxOf(prev.h3BlockedUntilMs, until),
                plainH3BlockedUntilMs = maxOf(prev.plainH3BlockedUntilMs, until),
                lastH3PlainFailAtMs = nowMs
            )
        } else {
            prev.copy(
                h3BlockedUntilMs = maxOf(prev.h3BlockedUntilMs, until),
                plainH3BlockedUntilMs = maxOf(prev.plainH3BlockedUntilMs, until),
                lastH3PlainFailAtMs = nowMs
            )
        }
        return existing + (networkOperatorKey to nextCombo)
    }

    fun hasFreshH3Success(
        combo: LearnedMasqueCombo?,
        networkOperatorKey: String,
        simSubId: Int?,
        transport: String,
        nowMs: Long
    ): Boolean {
        if (combo == null || networkOperatorKey.isBlank() || transport.isBlank()) return false
        val h3Ts = combo.lastH3SuccessAtMs
        if (h3Ts <= 0L) return false
        val age = nowMs - h3Ts
        if (age < 0L || age >= H3_FRESH_HISTORY_MS) return false
        if (combo.lastH3NetworkOperatorKey != networkOperatorKey) return false
        if (combo.lastH3SimSubId != simSubId) return false
        return combo.lastH3Transport.equals(transport, ignoreCase = true)
    }

    fun markH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        nowMs: Long
    ): Map<String, LearnedMasqueCombo> = markPlainH3Blocked(existing, networkOperatorKey, nowMs)

    fun clearH3Blocked(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val current = existing[networkOperatorKey] ?: return existing
        return if (current.masqueOverH2 || current.lastWorkedAtMs <= 0L) {
            if (current.unstableComboStats.isEmpty()) {
                existing - networkOperatorKey
            } else {
                existing + (
                    networkOperatorKey to current.copy(
                        masqueOverH2 = false,
                        h3BlockedUntilMs = 0L,
                        plainH3BlockedUntilMs = 0L,
                        lastH3PlainFailAtMs = 0L,
                        consecutiveFailures = CLEAR_AFTER_CONSECUTIVE_FAILURES,
                        lastWorkedAtMs = 0L
                    )
                )
            }
        } else {
            existing + (
                networkOperatorKey to current.copy(
                    h3BlockedUntilMs = 0L,
                    plainH3BlockedUntilMs = 0L,
                    lastH3PlainFailAtMs = 0L
                )
            )
        }
    }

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
        return if (current.lastWorkedAtMs <= 0L && current.h3BlockedUntilMs <= 0L) {
            existing - networkOperatorKey
        } else {
            existing + (networkOperatorKey to current.copy(unstableComboStats = emptyMap()))
        }
    }

    fun recordSuccess(
        existing: Map<String, LearnedMasqueCombo>,
        networkOperatorKey: String,
        spec: MasqueAttemptSpec,
        nowMs: Long,
        simSubId: Int? = null,
        transport: String = ""
    ): Map<String, LearnedMasqueCombo> {
        if (networkOperatorKey.isBlank()) return existing
        val updated = LinkedHashMap<String, LearnedMasqueCombo>()
        updated.putAll(existing)
        val prev = existing[networkOperatorKey]
        val preservedUnstable = prev?.unstableComboStats
            ?.filterValues { it.unstableUntilMs > nowMs || it.recentDeadEventsMs.any { ts -> nowMs - ts <= UNSTABLE_WINDOW_MS } }
            .orEmpty()
        // R3: Any successful H3 connection (plain OR via) clears h3BlockedUntilMs and plainH3BlockedUntilMs.
        val isH3Success = !spec.masqueOverH2
        val preservedH3Blocked = if (!isH3Success && prev != null && prev.h3BlockedUntilMs > nowMs) {
            prev.h3BlockedUntilMs
        } else {
            0L
        }
        val preservedPlainH3Blocked = if (!isH3Success && prev != null && prev.plainH3BlockedUntilMs > nowMs) {
            prev.plainH3BlockedUntilMs
        } else {
            0L
        }
        val preservedH3ViaBlocked = if ((spec.masqueOverH2 || spec.handshakeVia.isBlank()) && prev != null && prev.h3ViaBlockedUntilMs > nowMs) {
            prev.h3ViaBlockedUntilMs
        } else {
            0L
        }
        if (networkOperatorKey.isNotBlank()) resetFullLadderFailures(networkOperatorKey)
        val cleanTransport = transport.trim()
        val normVia = InputValidators.normalizeExitCountry(spec.handshakeVia)
        val nextH3At = if (isH3Success) nowMs else (prev?.lastH3SuccessAtMs ?: 0L)
        val nextH3ViaAt = if (isH3Success && normVia.isNotEmpty()) nowMs else (prev?.lastH3ViaSuccessAtMs ?: 0L)
        val nextHandshakeVia = if (isH3Success && normVia.isNotEmpty()) normVia else (prev?.lastHandshakeVia.orEmpty())
        val nextPlainFail = if (isH3Success) 0L else (prev?.lastH3PlainFailAtMs ?: 0L)
        val nextH3Sub = if (isH3Success) simSubId else prev?.lastH3SimSubId
        val nextH3Transport = if (isH3Success) cleanTransport else (prev?.lastH3Transport.orEmpty())
        val nextH3OpKey = if (isH3Success) networkOperatorKey else (prev?.lastH3NetworkOperatorKey.orEmpty())
        updated[networkOperatorKey] = LearnedMasqueCombo(
            sni = spec.sni,
            masqueOverH2 = spec.masqueOverH2,
            ipVersion = spec.ipVersion,
            consecutiveFailures = 0,
            lastWorkedAtMs = nowMs,
            unstableComboStats = preservedUnstable,
            usesPsiphon = spec.usesPsiphon || normVia.isNotEmpty(),
            h3BlockedUntilMs = preservedH3Blocked,
            plainH3BlockedUntilMs = preservedPlainH3Blocked,
            h3ViaBlockedUntilMs = preservedH3ViaBlocked,
            handshakeViaBlockedUntilMs = if (!spec.masqueOverH2 && normVia.isNotEmpty()) 0L else (prev?.handshakeViaBlockedUntilMs ?: 0L),
            lastHandshakeVia = nextHandshakeVia,
            lastH3SuccessAtMs = nextH3At,
            lastH3ViaSuccessAtMs = nextH3ViaAt,
            lastH3PlainFailAtMs = nextPlainFail,
            lastH3SimSubId = nextH3Sub,
            lastH3Transport = nextH3Transport,
            lastH3NetworkOperatorKey = nextH3OpKey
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
            val currentAsSpec = MasqueAttemptSpec(
                sni = current.sni,
                masqueOverH2 = current.masqueOverH2,
                ipVersion = current.ipVersion,
                usesPsiphon = current.usesPsiphon
            )
            if (!currentAsSpec.matchesCombo(failedSpec)) {
                return existing
            }
        }
        val nextFailures = current.consecutiveFailures + 1
        return if (nextFailures >= CLEAR_AFTER_CONSECUTIVE_FAILURES) {
            if (current.unstableComboStats.isNotEmpty() || current.h3BlockedUntilMs > 0L) {
                existing + (networkOperatorKey to current.copy(consecutiveFailures = nextFailures, lastWorkedAtMs = 0L))
            } else {
                existing - networkOperatorKey
            }
        } else {
            existing + (networkOperatorKey to current.copy(consecutiveFailures = nextFailures))
        }
    }
}
