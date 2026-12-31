package app.novavpn.core.tun

import app.novavpn.domain.model.AetherProtocol
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.VpnProfile
import app.novavpn.domain.validation.InputValidators
import java.util.Locale

/**
 * Y1 + Y3: Country-first fallback policy after Psiphon helper timeout/failure.
 *
 * Ensures a user-requested country (e.g. "US") is never silently dropped:
 * 1) Retry H3+via with a fresh attempt/state (`via_retry`)
 * 2) Try H2+Psiphon with the SAME requested country (`h2_psiphon`)
 * 3) Only if both fail, temporarily fall back to plain/Iran IP (`iran`) with explicit notice
 *    while preserving `requestedCountry` for subsequent connects.
 */
object CountryFallbackPolicy {

    enum class Stage(val logName: String) {
        VIA_RETRY("via_retry"),
        H2_PSIPHON("h2_psiphon"),
        IRAN("iran")
    }

    const val REASON_HELPER_TIMEOUT = "helper_timeout"

    fun normalizeRequestedCountry(raw: String?): String {
        val norm = InputValidators.normalizeExitCountry(raw.orEmpty()).trim().uppercase(Locale.US)
        return if (norm == "AUTO" || norm == "NONE") "" else norm
    }

    /**
     * Ordered country-first fallback stages when a requested exit country's helper fails/times out.
     */
    fun planFallbackStages(requestedCountry: String): List<Stage> {
        if (normalizeRequestedCountry(requestedCountry).isEmpty()) return emptyList()
        return listOf(Stage.VIA_RETRY, Stage.H2_PSIPHON, Stage.IRAN)
    }

    /**
     * Formats the exact Round 14 Y1 structured log line.
     */
    fun formatLogLine(
        requestedCountry: String,
        stage: Stage,
        reason: String = REASON_HELPER_TIMEOUT
    ): String {
        val cc = normalizeRequestedCountry(requestedCountry).ifEmpty { "NONE" }
        return "Country fallback requested=$cc stage=${stage.logName} reason=$reason"
    }

    /**
     * Builds the H2+Psiphon attempt spec/profile preserving the requested country.
     */
    fun buildH2PsiphonFallback(
        baseProfile: VpnProfile,
        baseStep: MasqueAttemptSpec,
        requestedCountry: String
    ): Pair<VpnProfile, MasqueAttemptSpec> {
        val cc = normalizeRequestedCountry(requestedCountry)
        val fallbackProfile = baseProfile.copy(
            routeChain = RouteChain.AETHER_PSIPHON,
            aetherProtocol = AetherProtocol.MASQUE,
            masqueOverH2 = true,
            psiphonRegion = cc,
            exitCountry = cc,
            legacyExitCountryH3 = ""
        )
        val fallbackStep = baseStep.copy(
            masqueOverH2 = true,
            usesPsiphon = true,
            suppressExitCountryH3 = false,
            handshakeVia = "",
            useFreshScan = true
        )
        return fallbackProfile to fallbackStep
    }

    /**
     * Y3: Only allows saving `last_good` / `learned` under [requestedCountry] when either
     * no specific country was requested, OR the actual verified exit matches [requestedCountry].
     * Prevents an `IR` fallback exit from ever poisoning or overwriting a `US` entry.
     */
    fun shouldAllowSaveForRequestedCountry(
        requestedCountry: String,
        actualExitCountry: String?
    ): Boolean {
        val req = normalizeRequestedCountry(requestedCountry)
        if (req.isEmpty()) return true
        val actual = normalizeRequestedCountry(actualExitCountry)
        if (actual.isEmpty()) return false
        return actual.equals(req, ignoreCase = true)
    }

    fun displayCountryName(code: String, isPersian: Boolean): String {
        val cc = normalizeRequestedCountry(code)
        return when (cc) {
            "US" -> if (isPersian) "آمریکا" else "US"
            "DE" -> if (isPersian) "آلمان" else "Germany"
            "NL" -> if (isPersian) "هلند" else "Netherlands"
            "GB", "UK" -> if (isPersian) "بریتانیا" else "UK"
            "FR" -> if (isPersian) "فرانسه" else "France"
            "CA" -> if (isPersian) "کانادا" else "Canada"
            "IR" -> if (isPersian) "ایران" else "Iran"
            else -> cc.ifEmpty { if (isPersian) "کشور انتخابی" else "Selected country" }
        }
    }

    fun formatIranFallbackNotice(requestedCountry: String, isPersian: Boolean): String {
        val name = displayCountryName(requestedCountry, isPersian)
        return if (isPersian) {
            "$name الان در دسترس نبود؛ با IP ایران وصل شدم"
        } else {
            "$name wasn't reachable right now; connected with an Iran IP"
        }
    }

    /**
     * Pure helper representing the temporary session fallback state (never mutates user's profile).
     */
    data class SessionFallbackNotice(
        val requestedCountry: String,
        val actualCountry: String,
        val stage: Stage
    ) {
        val chipCountryCode: String get() = actualCountry.ifBlank { "IR" }
        fun message(isPersian: Boolean): String = formatIranFallbackNotice(requestedCountry, isPersian)
    }

    // -------------------------------------------------------------------------
    // Round 16 (P1, P2, P4): Country carrier rotation & evidence-first priority
    // -------------------------------------------------------------------------

    enum class CountryCarrier(val tag: String) {
        H3_PSIPHON("h3+psiphon"),
        H3_VIA("h3+via"),
        H2_PSIPHON("h2+psiphon")
    }

    const val REASON_PSIPHON_NO_TRAFFIC = "psiphon_no_traffic"
    const val REASON_PSIPHON_NOT_READY = "psiphon_not_ready"
    const val REASON_REFUSED = "refused"
    const val REASON_HELPER_SLOW = "helper_slow"

    fun scopedNetworkCountryKey(networkKey: String, country: String): String {
        val net = networkKey.trim().lowercase(Locale.US).ifEmpty { "default" }
        val cc = normalizeRequestedCountry(country).ifEmpty { "NONE" }
        return "$net|$cc"
    }

    /**
     * P1: Supported rotation order for a country request (no guessed aether flags).
     */
    fun carrierRotationOrder(): List<CountryCarrier> = listOf(
        CountryCarrier.H3_PSIPHON,
        CountryCarrier.H3_VIA,
        CountryCarrier.H2_PSIPHON
    )

    fun normalizeCarrierTag(raw: String): String {
        val lower = raw.trim().lowercase(Locale.US)
        return when {
            lower == "h3+psiphon" -> CountryCarrier.H3_PSIPHON.tag
            lower == "h3+via" || lower == "h3" -> CountryCarrier.H3_VIA.tag
            lower == "h2+psiphon" || lower == "h2" -> CountryCarrier.H2_PSIPHON.tag
            else -> lower
        }
    }

    /**
     * P1: Picks the next distinct untried carrier in P1 order after [failedCarrierTag] fails.
     * Example: if `h2+psiphon` fails and `h3+psiphon` was not tried yet, returns `H3_PSIPHON`.
     */
    fun nextUntriedCarrier(
        failedCarrierTag: String,
        triedCarriers: Set<String>
    ): CountryCarrier? {
        val normFailed = normalizeCarrierTag(failedCarrierTag)
        val normTried = triedCarriers.map { normalizeCarrierTag(it) }.toSet() + normFailed
        return carrierRotationOrder().firstOrNull { it.tag !in normTried }
    }

    fun formatCarrierRotateLog(
        country: String,
        fromCarrier: String,
        toCarrier: String,
        reason: String
    ): String {
        val cc = normalizeRequestedCountry(country).ifEmpty { "NONE" }
        return "Carrier rotate country=$cc from=$fromCarrier to=$toCarrier reason=$reason"
    }

    fun classifyPsiphonFailureReason(
        reason: String,
        isVerifyTrafficFailed: Boolean,
        helperWasSlowInSession: Boolean = false
    ): String? {
        if (helperWasSlowInSession ||
            reason.contains("helper_slow", ignoreCase = true) ||
            reason.contains("slow", ignoreCase = true)
        ) {
            return REASON_HELPER_SLOW
        }
        if (reason.contains("refused", ignoreCase = true)) return REASON_REFUSED
        if (isVerifyTrafficFailed || reason.contains("traffic", ignoreCase = true)) return REASON_PSIPHON_NO_TRAFFIC
        if (
            reason.contains("psiphon", ignoreCase = true) ||
            reason.contains("not up", ignoreCase = true) ||
            reason.contains("handoff", ignoreCase = true) ||
            reason.contains("helper", ignoreCase = true)
        ) {
            return REASON_PSIPHON_NOT_READY
        }
        return null
    }

    /**
     * P2: Learned/quick-reconnect H2 for a country must NOT override H3 when current NetProfile
     * reports `quic=true` and H3 succeeded on the same network key (for any country) within 6h.
     */
    fun shouldPreferH3OverLearnedH2(
        netProfileQuicReachable: Boolean?,
        hasRecentH3SuccessOnNetwork: Boolean,
        requestedCountry: String
    ): Boolean =
        normalizeRequestedCountry(requestedCountry).isNotEmpty() &&
            netProfileQuicReachable == true &&
            hasRecentH3SuccessOnNetwork

    data class FirstCarrierDecision(
        val carrier: String,
        val sni: String,
        val reason: String,
        val allowQuickReconnect: Boolean,
        val rejectQuickReconnectReason: String? = null
    )

    fun formatFirstCarrierChoiceLog(decision: FirstCarrierDecision): String =
        "FirstCarrierChoice carrier=${decision.carrier} sni=${decision.sni.ifBlank { "default" }} reason=${decision.reason}"

    private fun isH2FamilyCarrier(carrierTag: String): Boolean {
        val norm = carrierTag.trim().lowercase(Locale.US)
        return norm == "h2" || norm.startsWith("h2+")
    }

    private fun isH3FamilyCarrier(carrierTag: String): Boolean {
        val norm = carrierTag.trim().lowercase(Locale.US)
        return norm == "h3" || norm.startsWith("h3+")
    }

    private fun mapCarrierForRequest(rawCarrier: String, hasCountry: Boolean): String {
        val norm = rawCarrier.trim().lowercase(Locale.US)
        if (!hasCountry) {
            return when {
                norm.isEmpty() -> "h3"
                isH2FamilyCarrier(norm) -> "h2"
                else -> "h3"
            }
        }
        return when (norm) {
            "h3+psiphon", "h3+via", "h2+psiphon" -> norm
            "h3" -> CountryCarrier.H3_PSIPHON.tag
            "h2" -> CountryCarrier.H2_PSIPHON.tag
            else -> if (isH2FamilyCarrier(norm)) CountryCarrier.H2_PSIPHON.tag else CountryCarrier.H3_PSIPHON.tag
        }
    }

    /**
     * A3: Selects first carrier from current evidence in strict priority:
     * 1) Last real success on same network key (<= 6h, any country)
     * 2) Current NetProfile.plan ("H3" / "H2")
     * 3) Learned combo for the same country
     * 4) Default carrier
     *
     * Quick-reconnect is allowed ONLY when it does not conflict with [netProfilePlan]
     * OR when [lastSuccessCarrierOnNetwork] is the same carrier family.
     */
    fun decideFirstCarrierChoice(
        requestedCountry: String,
        netProfilePlan: String?,
        lastSuccessCarrierOnNetwork: String?,
        lastSuccessSni: String?,
        quickReconnectCarrier: String?,
        quickReconnectSni: String?,
        learnedSameCountryCarrier: String?,
        learnedSameCountrySni: String?,
        defaultCarrier: String = if (normalizeRequestedCountry(requestedCountry).isNotEmpty()) CountryCarrier.H3_PSIPHON.tag else "h3",
        defaultSni: String = "chatgpt.com"
    ): FirstCarrierDecision {
        val hasCountry = normalizeRequestedCountry(requestedCountry).isNotEmpty()
        val normPlan = netProfilePlan?.trim()?.uppercase(Locale.US)?.takeIf { it == "H3" || it == "H2" }
        val cleanDefault = mapCarrierForRequest(defaultCarrier, hasCountry)
        val lastCarrier = lastSuccessCarrierOnNetwork?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?.let { mapCarrierForRequest(it, hasCountry) }
        val quickCarrier = quickReconnectCarrier?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?.let { mapCarrierForRequest(it, hasCountry) }
        val learnedCarrier = learnedSameCountryCarrier?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            ?.let { mapCarrierForRequest(it, hasCountry) }

        val quickConflictsWithPlan = quickCarrier != null && normPlan != null && (
            (normPlan == "H3" && isH2FamilyCarrier(quickCarrier)) ||
                (normPlan == "H2" && isH3FamilyCarrier(quickCarrier))
            )
        val quickMatchesLastSuccess = quickCarrier != null && lastCarrier != null &&
            (isH2FamilyCarrier(quickCarrier) == isH2FamilyCarrier(lastCarrier))

        if (quickConflictsWithPlan && !quickMatchesLastSuccess) {
            val why = "plan_${normPlan}_conflicts_with_${quickCarrier}"
            val (chosenCarrier, chosenSni) = when {
                lastCarrier != null -> lastCarrier to (lastSuccessSni?.ifBlank { defaultSni } ?: defaultSni)
                normPlan == "H3" -> mapCarrierForRequest("h3", hasCountry) to defaultSni
                normPlan == "H2" -> mapCarrierForRequest("h2", hasCountry) to defaultSni
                learnedCarrier != null -> learnedCarrier to (learnedSameCountrySni?.ifBlank { defaultSni } ?: defaultSni)
                else -> cleanDefault to defaultSni
            }
            return FirstCarrierDecision(
                carrier = chosenCarrier,
                sni = chosenSni,
                reason = "quick_reconnect_rejected($why)",
                allowQuickReconnect = false,
                rejectQuickReconnectReason = why
            )
        }

        if (lastCarrier != null) {
            val quickOkForLast = quickCarrier != null &&
                (isH2FamilyCarrier(quickCarrier) == isH2FamilyCarrier(lastCarrier))
            return FirstCarrierDecision(
                carrier = lastCarrier,
                sni = (if (quickOkForLast) quickReconnectSni else lastSuccessSni)?.takeIf { !it.isNullOrBlank() } ?: defaultSni,
                reason = "last_success",
                allowQuickReconnect = quickCarrier != null && (!quickConflictsWithPlan || quickMatchesLastSuccess)
            )
        }

        if (quickCarrier != null) {
            return FirstCarrierDecision(
                carrier = quickCarrier,
                sni = quickReconnectSni?.ifBlank { defaultSni } ?: defaultSni,
                reason = "quick_reconnect_ok",
                allowQuickReconnect = true
            )
        }

        if (normPlan != null) {
            val planCarrier = if (normPlan == "H3") mapCarrierForRequest("h3", hasCountry) else mapCarrierForRequest("h2", hasCountry)
            val sniFromLearnedIfCompatible = if (learnedCarrier != null &&
                (isH2FamilyCarrier(learnedCarrier) == isH2FamilyCarrier(planCarrier))
            ) {
                learnedSameCountrySni?.takeIf { it.isNotBlank() }
            } else null
            return FirstCarrierDecision(
                carrier = planCarrier,
                sni = sniFromLearnedIfCompatible ?: defaultSni,
                reason = "profile_plan",
                allowQuickReconnect = false
            )
        }

        if (learnedCarrier != null) {
            return FirstCarrierDecision(
                carrier = learnedCarrier,
                sni = learnedSameCountrySni?.ifBlank { defaultSni } ?: defaultSni,
                reason = "profile_plan",
                allowQuickReconnect = false
            )
        }

        return FirstCarrierDecision(
            carrier = cleanDefault,
            sni = defaultSni,
            reason = "profile_plan",
            allowQuickReconnect = false
        )
    }

    /**
     * P2: Priority order for first carrier choice on a country request:
     * 1) last real success on this network key (any country, 6h)
     * 2) current NetProfile (`quic=true`)
     * 3) learned carrier for the same country
     * 4) default (`H3_PSIPHON`)
     */
    fun resolveFirstCarrierForCountry(
        netProfileQuicReachable: Boolean?,
        hasRecentH3SuccessOnNetwork: Boolean,
        learnedCarrierForCountry: String?,
        defaultCarrier: CountryCarrier = CountryCarrier.H3_PSIPHON
    ): CountryCarrier {
        if (hasRecentH3SuccessOnNetwork) return CountryCarrier.H3_PSIPHON
        if (netProfileQuicReachable == true) return CountryCarrier.H3_PSIPHON
        val learnedNorm = learnedCarrierForCountry?.let { normalizeCarrierTag(it) }.orEmpty()
        return carrierRotationOrder().firstOrNull { it.tag == learnedNorm } ?: defaultCarrier
    }

    fun formatFirefoxCountryFallbackNotice(requestedCountry: String, isPersian: Boolean): String {
        val name = displayCountryName(requestedCountry, isPersian)
        return if (isPersian) {
            "با Firefox به $name وصل شدی (مسیر Nova کار نکرد)"
        } else {
            "Connected to $name via Firefox (Nova route did not work)"
        }
    }
}
