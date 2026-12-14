package app.novavpn.data.log

import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.LogLevel
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LogRepository {
    private const val MAX_ENTRIES = 3000
    private const val PINNED_CAPACITY = 400
    private val lock = Any()
    private val standardBuffer = ArrayDeque<LogEntry>(MAX_ENTRIES)
    private val pinnedBuffer = ArrayDeque<LogEntry>(PINNED_CAPACITY)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val CRITICAL_TAGS = setOf(
        "NetEvent", "TunnelStart", "NovaVpnService", "ConnectSummary",
        "Watchdog", "AutoHeal", "Reconnect", "FirefoxStuck", "SniProbe",
        "ExitCountry", "SingBoxTraffic", "CoreProcess", "CoreAdapter"
    )

    private val timeFormatThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private fun isLibboxSpam(tag: String, message: String): Boolean {
        if (tag.equals("libbox", ignoreCase = true) || tag.equals("sing-box", ignoreCase = true) || tag.equals("box", ignoreCase = true)) {
            val lower = message.lowercase(Locale.US)
            return lower.contains("inbound connection") ||
                lower.contains("outbound connection") ||
                lower.contains("packet connection") ||
                lower.contains("dns: exchanged") ||
                Regex("""\[\d+ms\]""").containsMatchIn(message)
        }
        return false
    }

    fun log(level: LogLevel, tag: String, message: String) {
        if (isLibboxSpam(tag, message) && level != LogLevel.WARN && level != LogLevel.ERROR) {
            return
        }
        val redacted = InputValidators.redactSensitiveForLog(message)
        val entry = LogEntry(
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = redacted
        )
        val isCritical = level == LogLevel.WARN || level == LogLevel.ERROR || tag in CRITICAL_TAGS

        val snapshot = synchronized(lock) {
            if (isCritical) {
                if (pinnedBuffer.size >= PINNED_CAPACITY) {
                    pinnedBuffer.removeFirst()
                }
                pinnedBuffer.addLast(entry)
            } else {
                if (standardBuffer.size >= MAX_ENTRIES) {
                    standardBuffer.removeFirst()
                }
                standardBuffer.addLast(entry)
            }
            val combined = (standardBuffer + pinnedBuffer).sortedBy { it.timestampMs }
            if (combined.size > MAX_ENTRIES + PINNED_CAPACITY) {
                combined.takeLast(MAX_ENTRIES + PINNED_CAPACITY)
            } else {
                combined
            }
        }
        _logs.value = snapshot
    }

    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)
    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)

    fun clear() {
        synchronized(lock) {
            standardBuffer.clear()
            pinnedBuffer.clear()
        }
        _logs.value = emptyList()
    }

    fun lastLines(maxLines: Int = 200): List<String> {
        if (maxLines <= 0) return emptyList()
        val fmt = timeFormatThreadLocal.get()!!
        val snapshot = _logs.value.takeLast(maxLines)
        return snapshot.map { entry ->
            "${fmt.format(Date(entry.timestampMs))} [${entry.level.name}/${entry.tag}] ${entry.message}"
        }
    }

    fun exportText(): String {
        val fmt = timeFormatThreadLocal.get()!!
        val snapshot = _logs.value
        return buildString(snapshot.size * 72) {
            snapshot.forEachIndexed { idx, entry ->
                if (idx > 0) append('\n')
                append(fmt.format(Date(entry.timestampMs)))
                append(" [")
                append(entry.level.name)
                append('/')
                append(entry.tag)
                append("] ")
                append(entry.message)
            }
        }
    }
}
