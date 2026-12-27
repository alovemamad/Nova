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
}
