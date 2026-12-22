package app.novavpn.domain.validation

import android.content.Context
import app.novavpn.domain.model.ExitCountryCatalog
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

sealed class ValidationResult {
    data object Valid : ValidationResult()
    data class Warning(val code: String, val suggested: String, val reason: String) : ValidationResult()
    data class Invalid(val reason: String) : ValidationResult()

    val isValid: Boolean get() = this is Valid || this is Warning
}

object InputValidators {
    private val SHELL_META_REGEX = Regex("""[;|&$`><\n\r(){}*?~!]""")
    private val DOMAIN_REGEX = Regex("""^(\*\.)?([a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,63}$""")
    private val MASQUE_SNI_HOST_REGEX = Regex("""^([a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,63}$""")
    private val SINGLE_LABEL_HOST = Regex("""^[a-zA-Z0-9]([a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?$""")
    private val HEX_40_REGEX = Regex("""^[0-9a-fA-F]{40}$""")
    private val IPV4_REGEX = Regex("""^((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$""")

    private val BLOCKED_EXTRA_FLAGS = setOf(
        "--config-write",
        "-config-write",
        "--shell",
        "--exec",
        "-e",
        "--plugin-exec",
        "--log-file"
    )

    fun validatePort(port: Int): ValidationResult {
        return if (port in 1..65535) ValidationResult.Valid
        else ValidationResult.Invalid("Port must be between 1 and 65535")
    }

    fun validateMtu(mtu: Int): ValidationResult {
        return if (mtu in 576..1500) ValidationResult.Valid
        else ValidationResult.Invalid("MTU must be between 576 and 1500")
    }

    fun validateEndpoint(raw: String, allowEmpty: Boolean = true): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return if (allowEmpty) ValidationResult.Valid else ValidationResult.Invalid("Endpoint cannot be empty")
        }
        if (SHELL_META_REGEX.containsMatchIn(trimmed) || trimmed.contains(' ')) {
            return ValidationResult.Invalid("Endpoint contains illegal characters")
        }
        // Check [IPv6]:port
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1 || closeIdx + 2 >= trimmed.length || trimmed[closeIdx + 1] != ':') {
                return ValidationResult.Invalid("IPv6 endpoint must use [addr]:port format")
            }
            val ip = trimmed.substring(1, closeIdx)
            val portStr = trimmed.substring(closeIdx + 2)
            val port = portStr.toIntOrNull() ?: return ValidationResult.Invalid("Invalid port in endpoint")
            if (!validatePort(port).isValid) return ValidationResult.Invalid("Port out of range")
            return if (isValidIp(ip)) ValidationResult.Valid else ValidationResult.Invalid("Invalid IPv6 address")
        }
        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx <= 0 || colonIdx == trimmed.lastIndex) {
            return ValidationResult.Invalid("Endpoint must be host:port or ip:port")
        }
        val host = trimmed.substring(0, colonIdx)
        val port = trimmed.substring(colonIdx + 1).toIntOrNull()
            ?: return ValidationResult.Invalid("Invalid port number")
        if (!validatePort(port).isValid) return ValidationResult.Invalid("Port must be 1..65535")
        return if (isValidIp(host) || DOMAIN_REGEX.matches(host) || SINGLE_LABEL_HOST.matches(host)) {
            ValidationResult.Valid
        } else {
            ValidationResult.Invalid("Invalid host or IP address")
        }
    }

    fun validateCidrOrIp(raw: String): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ValidationResult.Invalid("Empty IP/CIDR")
        if (SHELL_META_REGEX.containsMatchIn(trimmed)) return ValidationResult.Invalid("Illegal characters")
        val slashIdx = trimmed.indexOf('/')
        if (slashIdx < 0) {
            return if (isValidIp(trimmed)) ValidationResult.Valid else ValidationResult.Invalid("Invalid IP address: $trimmed")
        }
        val ip = trimmed.substring(0, slashIdx)
        val prefix = trimmed.substring(slashIdx + 1).toIntOrNull()
            ?: return ValidationResult.Invalid("Invalid CIDR prefix length")
        if (IPV4_REGEX.matches(ip)) {
            return if (prefix in 0..32) ValidationResult.Valid else ValidationResult.Invalid("IPv4 CIDR prefix must be 0..32")
        }
        if (isValidIpv6(ip)) {
            return if (prefix in 0..128) ValidationResult.Valid else ValidationResult.Invalid("IPv6 CIDR prefix must be 0..128")
        }
        return ValidationResult.Invalid("Invalid IP in CIDR: $ip")
    }

    fun validateDnsServer(raw: String): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ValidationResult.Invalid("DNS server cannot be empty")
        if (SHELL_META_REGEX.containsMatchIn(trimmed) || trimmed.contains(' ')) {
            return ValidationResult.Invalid("DNS server contains illegal characters")
        }
        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val rest = trimmed.removePrefix("https://").substringBefore('/')
            val host = rest.substringBefore(':')
            return if (host.isNotBlank() && (isValidIp(host) || DOMAIN_REGEX.matches(host))) {
                ValidationResult.Valid
            } else {
                ValidationResult.Invalid("Invalid DoH URL")
            }
        }
        if (trimmed.startsWith("tls://", ignoreCase = true)) {
            val host = trimmed.removePrefix("tls://").substringBefore(':')
            return if (host.isNotBlank() && (isValidIp(host) || DOMAIN_REGEX.matches(host))) {
                ValidationResult.Valid
            } else {
                ValidationResult.Invalid("Invalid DoT endpoint")
            }
        }
        return if (isValidIp(trimmed) || DOMAIN_REGEX.matches(trimmed)) {
            ValidationResult.Valid
        } else {
            ValidationResult.Invalid("Invalid DNS IP or hostname")
        }
    }

    fun validateUpstreamProxy(raw: String): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ValidationResult.Valid
        if (SHELL_META_REGEX.containsMatchIn(trimmed) || trimmed.contains(' ')) {
            return ValidationResult.Invalid("Proxy URI contains illegal characters")
        }
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme !in setOf("socks5", "http", "https")) {
            return ValidationResult.Invalid("Proxy must start with socks5://, http://, or https://")
        }
        val hostPort = trimmed.substringAfter("://").substringAfterLast('@')
        return validateEndpoint(hostPort, allowEmpty = false)
    }

    fun validateTorBridgeLine(raw: String): ValidationResult {
        val trimmed = raw.trim()
            .removePrefix("Bridge ")
            .removePrefix("bridge ")
            .trim()
        if (trimmed.isEmpty()) return ValidationResult.Invalid("Bridge line is empty")
        if (SHELL_META_REGEX.containsMatchIn(trimmed)) {
            return ValidationResult.Invalid("Bridge line contains forbidden shell characters")
        }
        val parts = trimmed.split(Regex("""\s+"""))
        // Support plain ip:port relays or ip:port + 40-hex fingerprint
        if (parts.size <= 2 && validateEndpoint(parts[0], allowEmpty = false).isValid) {
            if (parts.size == 2 && !HEX_40_REGEX.matches(parts[1])) {
                return ValidationResult.Invalid("Bridge fingerprint must be 40 hex characters")
            }
            return ValidationResult.Valid
        }
        if (parts.size < 3) return ValidationResult.Invalid("Incomplete bridge line")
        val transport = parts[0].lowercase()
        if (transport !in setOf("obfs4", "webtunnel", "snowflake", "meek_lite")) {
            return ValidationResult.Invalid("Unsupported pluggable transport: $transport")
        }
        val endpointCheck = validateEndpoint(parts[1], allowEmpty = false)
        if (!endpointCheck.isValid) return ValidationResult.Invalid("Invalid bridge endpoint: ${parts[1]}")
        if (!HEX_40_REGEX.matches(parts[2])) {
            return ValidationResult.Invalid("Bridge fingerprint must be 40 hex characters")
        }
        if (transport == "obfs4" && parts.none { it.startsWith("cert=") }) {
            return ValidationResult.Invalid("obfs4 bridge missing cert= parameter")
        }
        if (transport == "webtunnel" && parts.none { it.startsWith("url=https://") }) {
            return ValidationResult.Invalid("webtunnel bridge missing url=https:// parameter")
        }
        return ValidationResult.Valid
    }

    fun parseAndValidateExtraArgs(raw: String): Result<List<String>> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return Result.success(emptyList())
        if (SHELL_META_REGEX.containsMatchIn(trimmed)) {
            return Result.failure(IllegalArgumentException("Extra args contain disallowed shell metacharacters"))
        }
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inSingleQuote = false
        var inDoubleQuote = false
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            when {
                ch == '\'' && !inDoubleQuote -> inSingleQuote = !inSingleQuote
                ch == '"' && !inSingleQuote -> inDoubleQuote = !inDoubleQuote
                ch.isWhitespace() && !inSingleQuote && !inDoubleQuote -> {
                    if (current.isNotEmpty()) {
                        tokens.add(current.toString())
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
            i++
        }
        if (inSingleQuote || inDoubleQuote) {
            return Result.failure(IllegalArgumentException("Unclosed quote in extra arguments"))
        }
        if (current.isNotEmpty()) tokens.add(current.toString())

        for (token in tokens) {
            val flagName = token.substringBefore('=')
            if (flagName.lowercase() in BLOCKED_EXTRA_FLAGS) {
                return Result.failure(IllegalArgumentException("Forbidden flag: $flagName"))
            }
        }
        return Result.success(tokens)
    }

    private val TLD_REGEX = Regex("""^[a-zA-Z]{2,63}$""")

    fun isValidDomainOrPattern(raw: String): Boolean {
        val t = raw.trim()
        if (t.isEmpty()) return false
        if (t.startsWith("geosite:", ignoreCase = true) || t.startsWith("geoip:", ignoreCase = true)) {
            if (SHELL_META_REGEX.containsMatchIn(t)) return false
            val tag = t.substringAfter(':').trim()
            return tag.isNotEmpty() && !tag.contains(' ')
        }
        if (t.startsWith("*.")) {
            val rest = t.removePrefix("*.")
            if (SHELL_META_REGEX.containsMatchIn(rest)) return false
            return TLD_REGEX.matches(rest) || DOMAIN_REGEX.matches(rest)
        }
        if (SHELL_META_REGEX.containsMatchIn(t)) return false
        return DOMAIN_REGEX.matches(t)
    }

    fun isValidIp(ip: String): Boolean {
        return IPV4_REGEX.matches(ip) || isValidIpv6(ip)
    }

    fun isValidIpv6(ip: String): Boolean {
        if (!ip.contains(':')) return false
        return try {
            val addr = InetAddress.getByName(ip)
            addr is Inet6Address
        } catch (_: Exception) {
            false
        }
    }

    fun validateMasqueSni(raw: String, allowEmpty: Boolean = true): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return if (allowEmpty) ValidationResult.Valid
            else ValidationResult.Invalid("SNI hostname cannot be empty")
        }
        if (trimmed.equals("auto", ignoreCase = true) || trimmed.equals("base", ignoreCase = true)) {
            return ValidationResult.Valid
        }
        if (trimmed.contains(',')) {
            val items = trimmed.split(',').map { it.trim() }
            if (items.any { it.isEmpty() }) {
                return ValidationResult.Invalid("MASQUE SNI list contains an empty entry")
            }
            for (item in items) {
                if (item.equals("auto", ignoreCase = true) || item.equals("base", ignoreCase = true)) continue
                val check = validateMasqueHostname(item)
                if (check is ValidationResult.Invalid) return check
            }
            return ValidationResult.Valid
        }
        return validateMasqueHostname(trimmed)
    }

    private fun validateMasqueHostname(hostname: String): ValidationResult {
        if (hostname.length > 253) {
            return ValidationResult.Invalid("SNI hostname cannot exceed 253 characters")
        }
        if (SHELL_META_REGEX.containsMatchIn(hostname) || hostname.any { it.isWhitespace() } || hostname.contains('*')) {
            return ValidationResult.Invalid("SNI contains illegal characters or wildcards")
        }
        if (isValidIp(hostname)) {
            return ValidationResult.Invalid("MASQUE SNI must be a hostname, not an IP address")
        }
        if (!hostname.contains('.')) {
            return ValidationResult.Invalid("MASQUE SNI must contain at least one dot")
        }
        return if (MASQUE_SNI_HOST_REGEX.matches(hostname)) {
            ValidationResult.Valid
        } else {
            ValidationResult.Invalid("Invalid hostname for MASQUE SNI")
        }
    }

    fun validateMasqueSniList(raw: String, allowEmpty: Boolean = true): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return if (allowEmpty) ValidationResult.Valid
            else ValidationResult.Invalid("MASQUE SNI list cannot be empty")
        }
        val items = trimmed.split(',').map { it.trim() }
        if (items.any { it.isEmpty() }) {
            return ValidationResult.Invalid("MASQUE SNI list contains an empty entry")
        }
        for (item in items) {
            val check = validateMasqueHostname(item)
            if (check is ValidationResult.Invalid) {
                return ValidationResult.Invalid("$item: ${check.reason}")
            }
        }
        return ValidationResult.Valid
    }

    fun normalizeMasqueSniList(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return trimmed.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && !it.equals("auto", ignoreCase = true) }
            .distinct()
            .joinToString(",")
    }

    fun normalizeExitCountry(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.matches(Regex("""^[A-Za-z]{2}$"""))) {
            return trimmed.uppercase()
        }
        if (trimmed.startsWith("socks5://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            val scheme = if (trimmed.startsWith("socks5://", ignoreCase = true)) "socks5://" else "http://"
            val rest = trimmed.substring(scheme.length)
            val hostPort = rest.substringAfterLast('@').substringBefore('/')
            if (validateEndpoint(hostPort, allowEmpty = false).isValid) {
                return "$scheme$rest"
            }
        }
        return ""
    }

    fun validateExitCountry(raw: String, context: Context? = null): ValidationResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ValidationResult.Valid
        if (trimmed.matches(Regex("""^[A-Za-z]{2}$"""))) {
            val code = trimmed.uppercase()
            return if (ExitCountryCatalog.isCountrySupported(code, context)) {
                ValidationResult.Valid
            } else {
                val suggested = ExitCountryCatalog.nearestSuggestedCountry(code, context)
                ValidationResult.Warning(code, suggested, "Country $code is not supported by Psiphon; suggestion: $suggested")
            }
        }
        if (trimmed.startsWith("socks5://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val scheme = if (trimmed.startsWith("socks5://", ignoreCase = true)) "socks5://" else "http://"
            val rest = trimmed.substring(scheme.length)
            val hostPort = rest.substringAfterLast('@').substringBefore('/')
            if (validateEndpoint(hostPort, allowEmpty = false).isValid) {
                return ValidationResult.Valid
            }
            return ValidationResult.Invalid("Helper proxy URL must start with socks5:// or http:// and have a valid host:port")
        }
        return ValidationResult.Invalid("Enter a valid 2-letter ISO country code (e.g. DE) or proxy URI")
    }

    fun normalizeNat64(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("auto", ignoreCase = true)) return ""
        if (trimmed.equals("off", ignoreCase = true)) return "off"
        if (trimmed.contains('/')) {
            val parts = trimmed.split('/')
            if (parts.size == 2 && parts[1] == "96" && isValidIpv6(parts[0])) {
                return trimmed
            }
        }
        val allowed = setOf("NL", "GB", "FI", "US")
        val items = trimmed.split(',')
            .map { it.trim().uppercase() }
            .filter { it in allowed }
            .distinct()
        return if (items.isNotEmpty()) items.joinToString(",") else ""
    }

    fun normalizeOpener(raw: String): String {
        val trimmed = raw.trim().lowercase()
        return when (trimmed) {
            "stun", "quic-v2", "off" -> trimmed
            else -> ""
        }
    }

    fun parseAndValidateSniFallbackList(raw: String): Result<List<String>> {
        val lines = raw.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map {
                when {
                    it.equals("auto", ignoreCase = true) -> "auto"
                    it.equals("base", ignoreCase = true) -> "www.cloudflare.com"
                    else -> it
                }
            }
            .distinct()
        if (lines.isEmpty()) {
            return Result.failure(IllegalArgumentException("SNI fallback list cannot be empty"))
        }
        for (line in lines) {
            val check = validateMasqueSni(line, allowEmpty = false)
            if (check is ValidationResult.Invalid) {
                return Result.failure(IllegalArgumentException("${line}: ${check.reason}"))
            }
        }
        return Result.success(lines)
    }

    fun isValidIpv4(ip: String): Boolean {
        return IPV4_REGEX.matches(ip) && try {
            InetAddress.getByName(ip) is Inet4Address
        } catch (_: Exception) {
            false
        }
    }

    private val ANSI_ESCAPE_REGEX = Regex("""\u001B\[[0-9;]*[A-Za-z]""")

    private val ROUTE_FLAG_CSV_REGEX = Regex("""(--route-(?:direct|block))\s+(\S+)""")

    /**
     * Summarizes massive `--route-direct <csv>` / `--route-block <csv>` argument values
     * to `<N rules, X.X KB>` so logs and diagnostics exports remain compact.
     */
    fun summarizeRouteFlagArgs(raw: String): String {
        if (!raw.contains("--route-")) return raw
        return ROUTE_FLAG_CSV_REGEX.replace(raw) { m ->
            val flag = m.groupValues[1]
            val value = m.groupValues[2]
            if (value.startsWith("<")) {
                m.value
            } else {
                val count = value.split(',').count { it.isNotBlank() }
                val kb = value.toByteArray(Charsets.UTF_8).size / 1024.0
                "$flag <$count rules, ${String.format(java.util.Locale.US, "%.1f", kb)} KB>"
            }
        }
    }

    /**
     * Strips ANSI color codes, summarizes large routing CSV flags, and redacts sensitive bridge certs, proxy credentials, and third-party IPs before storing in logs.
     */
    fun redactSensitiveForLog(raw: String): String {
        var sanitized = ANSI_ESCAPE_REGEX.replace(raw, "")
        sanitized = summarizeRouteFlagArgs(sanitized)
        // Redact obfs4 cert= and webtunnel url=
        sanitized = sanitized.replace(Regex("""cert=[A-Za-z0-9+/=]+"""), "cert=[REDACTED]")
        sanitized = sanitized.replace(Regex("""url=https?://\S+"""), "url=[REDACTED]")
        // Redact proxy credentials user:pass@ and CLI auth flags
        sanitized = sanitized.replace(Regex("""(socks5|https?)://[^:@\s]+:[^@\s]+@"""), "$1://[REDACTED]@")
        sanitized = sanitized.replace(
            Regex("""(--(?:socks|http)-(?:user|pass)|Socks5ProxyPassword|Socks5ProxyUsername)\s+\S+"""),
            "$1 [REDACTED]"
        )
        // Mask non-loopback IPv4 addresses (keep first two octets for troubleshooting)
        sanitized = sanitized.replace(Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")) { m ->
            val full = m.value
            if (full == "127.0.0.1" || full == "0.0.0.0" || full.startsWith("10.0.") || full.startsWith("192.168.")) {
                full
            } else {
                "${m.groupValues[1]}.${m.groupValues[2]}.x.x"
            }
        }
        return sanitized
    }
}
