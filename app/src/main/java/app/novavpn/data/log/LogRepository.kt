package app.novavpn.data.log

import app.novavpn.core.NovaTrace
import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.LogLevel
import app.novavpn.domain.validation.InputValidators
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BufferedLogStore(
    private val maxStandardEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxPinnedEntries: Int = DEFAULT_PINNED_CAPACITY,
    private val throttleMs: Long = DEFAULT_THROTTLE_MS,
    private val nowWallMs: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    private val lock = Any()
    private val standardBuffer = ArrayDeque<LogEntry>(maxStandardEntries)
    private val pinnedBuffer = ArrayDeque<LogEntry>(maxPinnedEntries)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    @Volatile
    private var dirty: Boolean = false
    private var flushJob: Job? = null
    private var lastPublishWallMs: Long = 0L

    private val timeFormatThreadLocal = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    init {
        scope.launch {
            _logs.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collect { hasCollectors ->
                    if (hasCollectors && dirty) {
                        publishSnapshotNow()
                    }
                }
        }
    }

    private var lastLogKey: String? = null
    private var lastLogWallMs: Long = 0L
    private var duplicateCount: Int = 0

    fun log(level: LogLevel, tag: String, message: String) {
        if (isLibboxSpam(tag, message) && level != LogLevel.WARN && level != LogLevel.ERROR) {
            return
        }
        val redacted = InputValidators.redactSensitiveForLog(message)
        val now = nowWallMs()
        val dedupKey = "${level.name}|$tag|$redacted"
        val isCritical = level == LogLevel.WARN || level == LogLevel.ERROR || tag in CRITICAL_TAGS

        val hasSubscribers: Boolean
        synchronized(lock) {
            if (!isCritical && dedupKey == lastLogKey && (now - lastLogWallMs) in 0L..DUPLICATE_RATE_LIMIT_MS) {
                duplicateCount++
                return
            }
            val flushedSuffix = if (duplicateCount > 0 && lastLogKey != null && dedupKey == lastLogKey) {
                val c = duplicateCount
                duplicateCount = 0
                " (×${c + 1})"
            } else {
                duplicateCount = 0
                ""
            }
            lastLogKey = dedupKey
            lastLogWallMs = now

            val entry = LogEntry(
                timestampMs = now,
                level = level,
                tag = tag,
                message = redacted + flushedSuffix
            )

            if (isCritical) {
                if (pinnedBuffer.size >= maxPinnedEntries) {
                    pinnedBuffer.removeFirst()
                }
                appendChronological(pinnedBuffer, entry)
            } else {
                if (standardBuffer.size >= maxStandardEntries) {
                    standardBuffer.removeFirst()
                }
                appendChronological(standardBuffer, entry)
            }
            dirty = true
            hasSubscribers = _logs.subscriptionCount.value > 0
            if (hasSubscribers && flushJob?.isActive != true) {
                val elapsed = (now - lastPublishWallMs).coerceAtLeast(0L)
                val waitMs = if (throttleMs <= 0L || elapsed >= throttleMs) 0L else (throttleMs - elapsed)
                flushJob = scope.launch {
                    if (waitMs > 0L) {
                        delay(waitMs)
                    }
                    publishSnapshotNow()
                }
            }
        }
    }

    fun flushNow() {
        publishSnapshotNow()
    }

    private fun publishSnapshotNow() {
        val snapshot = synchronized(lock) {
            dirty = false
            flushJob = null
            lastPublishWallMs = nowWallMs()
            mergeSortedRingsLocked(limit = maxStandardEntries + maxPinnedEntries)
        }
        _logs.value = snapshot
    }

    fun clear() {
        synchronized(lock) {
            standardBuffer.clear()
            pinnedBuffer.clear()
            dirty = false
            flushJob?.cancel()
            flushJob = null
        }
        _logs.value = emptyList()
    }

    fun lastLines(maxLines: Int = 200): List<String> {
        if (maxLines <= 0) return emptyList()
        val fmt = timeFormatThreadLocal.get()!!
        val snapshot = synchronized(lock) {
            mergeSortedRingsLocked(limit = maxLines)
        }
        return snapshot.map { entry ->
            "${fmt.format(Date(entry.timestampMs))} [${entry.level.name}/${entry.tag}] ${entry.message}"
        }
    }

    fun exportText(): String {
        val fmt = timeFormatThreadLocal.get()!!
        val snapshot = synchronized(lock) {
            mergeSortedRingsLocked(limit = maxStandardEntries + maxPinnedEntries)
        }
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

    /**
     * O(n) two-pointer chronological merge of [standardBuffer] and [pinnedBuffer].
     * Never called per-log; invoked only on reads or throttled UI snapshots.
     */
    private fun mergeSortedRingsLocked(limit: Int): List<LogEntry> = NovaTrace.section("Nova:LogMerge") {
        val total = standardBuffer.size + pinnedBuffer.size
        if (total == 0) return@section emptyList()
        val cap = limit.coerceAtMost(total)
        val merged = ArrayList<LogEntry>(total)
        var i = 0
        var j = 0
        val stdSize = standardBuffer.size
        val pinSize = pinnedBuffer.size
        while (i < stdSize && j < pinSize) {
            val a = standardBuffer[i]
            val b = pinnedBuffer[j]
            if (a.timestampMs <= b.timestampMs) {
                merged.add(a)
                i++
            } else {
                merged.add(b)
                j++
            }
        }
        while (i < stdSize) {
            merged.add(standardBuffer[i])
            i++
        }
        while (j < pinSize) {
            merged.add(pinnedBuffer[j])
            j++
        }
        return@section if (merged.size > cap) {
            merged.subList(merged.size - cap, merged.size).toList()
        } else {
            merged
        }
    }

    private fun appendChronological(ring: ArrayDeque<LogEntry>, entry: LogEntry) {
        if (ring.isEmpty() || ring.last().timestampMs <= entry.timestampMs) {
            ring.addLast(entry)
            return
        }
        // Clock skew fallback: keep ring sorted in-place from tail
        val temp = ArrayList<LogEntry>(ring.size + 1)
        var inserted = false
        for (existing in ring) {
            if (!inserted && entry.timestampMs < existing.timestampMs) {
                temp.add(entry)
                inserted = true
            }
            temp.add(existing)
        }
        if (!inserted) temp.add(entry)
        ring.clear()
        ring.addAll(temp)
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 3000
        const val DEFAULT_PINNED_CAPACITY = 400
        const val DEFAULT_THROTTLE_MS = 300L
        const val DUPLICATE_RATE_LIMIT_MS = 10_000L

        private val LIBBOX_MS_REGEX = Regex("""\[\d+ms\]""")

        val CRITICAL_TAGS = setOf(
            "NetEvent", "NetProfile", "TunnelStart", "NovaVpnService", "ConnectSummary",
            "Watchdog", "AutoHeal", "Reconnect", "FirefoxStuck", "SniProbe",
            "ExitCountry", "SingBoxTraffic", "CoreProcess", "CoreAdapter",
            "TunPath", "CoreEvent"
        )

        internal fun isLibboxSpam(tag: String, message: String): Boolean {
            if (tag.equals("libbox", ignoreCase = true) ||
                tag.equals("sing-box", ignoreCase = true) ||
                tag.equals("box", ignoreCase = true)
            ) {
                return message.contains("inbound connection", ignoreCase = true) ||
                    message.contains("outbound connection", ignoreCase = true) ||
                    message.contains("packet connection", ignoreCase = true) ||
                    message.contains("dns: exchanged", ignoreCase = true) ||
                    LIBBOX_MS_REGEX.containsMatchIn(message)
            }
            return false
        }
    }
}

object LogRepository {
    internal val CRITICAL_TAGS: Set<String> = BufferedLogStore.CRITICAL_TAGS

    private val store = BufferedLogStore()

    val logs: StateFlow<List<LogEntry>>
        get() = store.logs

    fun log(level: LogLevel, tag: String, message: String) = store.log(level, tag, message)

    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)
    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)

    fun clear() = store.clear()

    fun lastLines(maxLines: Int = 200): List<String> = store.lastLines(maxLines)

    fun exportText(): String = store.exportText()

    internal fun flushNow() = store.flushNow()
}
