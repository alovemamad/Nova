package app.novavpn.domain.model

import android.content.Context
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

object ExitCountryCatalog {
    val DEFAULT_PSIPHON_EXIT_COUNTRIES = setOf(
        "AT", "AU", "BE", "CA", "CH", "CZ", "DE", "DK", "ES", "FI",
        "FR", "GB", "ID", "IE", "IN", "IT", "JP", "NL", "NO", "PL",
        "RO", "RS", "SE", "SG", "US"
    )

    private val runtimeSupportedCountries = AtomicReference<Set<String>>(emptySet())
    private const val PREFS_NAME = "nova_exit_country_prefs"
    private const val KEY_RUNTIME_COUNTRIES = "runtime_supported_countries"

    fun initFromContext(context: Context) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_RUNTIME_COUNTRIES, null)
            if (!raw.isNullOrBlank()) {
                val parsed = raw.split(',').map { it.trim().uppercase(Locale.US) }.filter { it.length == 2 }.toSet()
                if (parsed.isNotEmpty()) {
                    runtimeSupportedCountries.set(parsed)
                }
            }
        }
    }

    fun supportedCountries(context: Context? = null): Set<String> {
        context?.let { initFromContext(it) }
        val rt = runtimeSupportedCountries.get()
        return if (rt.isNotEmpty()) rt else DEFAULT_PSIPHON_EXIT_COUNTRIES
    }

    fun isCountrySupported(code: String, context: Context? = null): Boolean {
        val clean = code.trim().uppercase(Locale.US)
        if (clean.length != 2) return false
        return clean in supportedCountries(context)
    }

    fun parsePsiphonCanLeaveFromLine(line: String, context: Context? = null): Set<String>? {
        val lower = line.lowercase(Locale.US)
        if (!lower.contains("psiphon can leave from:") && !lower.contains("can leave from:")) return null
        val part = line.substringAfter(':').trim()
        val codes = part.split(Regex("""[\s,]+"""))
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.matches(Regex("^[A-Z]{2}$")) }
            .toSet()
        if (codes.isNotEmpty()) {
            runtimeSupportedCountries.set(codes)
            context?.let { ctx ->
                runCatching {
                    val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    prefs.edit().putString(KEY_RUNTIME_COUNTRIES, codes.joinToString(",")).apply()
                }
            }
            return codes
        }
        return null
    }

    fun nearestSuggestedCountry(code: String, context: Context? = null): String {
        val supported = supportedCountries(context)
        if (supported.isEmpty()) return "DE"
        val popular = listOf("DE", "NL", "GB", "US", "CA", "FR", "CH", "SE", "FI", "SG", "JP")
        for (p in popular) {
            if (p in supported) return p
        }
        return supported.firstOrNull() ?: "DE"
    }
}
