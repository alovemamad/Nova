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
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Z2: Non-blocking rolling file writer for INFO+ log lines.
 * Flushes on the IO dispatcher every [flushIntervalMs] (2s) or [batchSize] (50) entries,
 * capping `current.log` at [maxFileBytes] (2MB) and rotating to `previous.log`.
 */
class RollingLogFileWriter(
    private val logsDir: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val flushIntervalMs: Long = DEFAULT_FLUSH_INTERVAL_MS,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val queue = ConcurrentLinkedQueue<String>()
    private val queuedCount = AtomicInteger(0)
    private val flushInFlight = AtomicBoolean(false)
    private val writeLock = Any()

    @Volatile
    private var timerJob: Job? = null

    val currentLogFile: File get() = File(logsDir, CURRENT_LOG_NAME)
    val previousLogFile: File get() = File(logsDir, PREVIOUS_LOG_NAME)

    fun enqueue(line: String) {
        queue.add(line)
        val count = queuedCount.incrementAndGet()
        if (count >= batchSize) {
            triggerAsyncFlush()
        } else if (timerJob?.isActive != true) {
            synchronized(this) {
                if (timerJob?.isActive != true) {
                    timerJob = scope.launch {
                        delay(flushIntervalMs)
                        timerJob = null
                        flushSync()
                    }
                }
            }
        }
    }

    private fun triggerAsyncFlush() {
        if (flushInFlight.compareAndSet(false, true)) {
            scope.launch {
                try {
                    flushSync()
                } finally {
                    flushInFlight.set(false)
                    if (queuedCount.get() >= batchSize) {
                        triggerAsyncFlush()
                    }
                }
            }
        }
    }

    /**
     * Drains all queued lines and writes them into `current.log`, rotating to `previous.log`
     * whenever the file would exceed [maxFileBytes].
     */
    fun flushSync() {
        val batch = ArrayList<String>()
        while (true) {
            val line = queue.poll() ?: break
            queuedCount.decrementAndGet()
            batch.add(line)
        }
        if (batch.isEmpty()) return

        synchronized(writeLock) {
            runCatching {
                if (!logsDir.exists()) logsDir.mkdirs()
                val current = currentLogFile
                val previous = previousLogFile
                var currentBytes = if (current.exists()) current.length() else 0L
                val safeMax = maxFileBytes.coerceAtLeast(1024L)

                var out = FileOutputStream(current, true)
                try {
                    for (rawLine in batch) {
                        val lineWithNl = "$rawLine\n"
                        var lineBytes = lineWithNl.toByteArray(StandardCharsets.UTF_8)
                        if (lineBytes.size.toLong() > safeMax) {
                            // Trim a single oversized entry so current.log never exceeds the cap.
                            lineBytes = lineBytes.copyOfRange(lineBytes.size - safeMax.toInt(), lineBytes.size)
                        }
                        if (currentBytes > 0L && currentBytes + lineBytes.size.toLong() > safeMax) {
                            out.flush()
                            out.close()
                            if (previous.exists()) previous.delete()
                            if (!current.renameTo(previous)) {
                                runCatching {
                                    current.copyTo(previous, overwrite = true)
                                    current.delete()
                                }
                            }
                            currentBytes = 0L
                            out = FileOutputStream(current, false)
                        }
                        out.write(lineBytes)
                        currentBytes += lineBytes.size.toLong()
                    }
                    out.flush()
                } finally {
                    runCatching { out.close() }
                }
            }
        }
    }

    fun readCombinedHistory(): String = synchronized(writeLock) {
        val prevText = runCatching {
            if (previousLogFile.isFile) previousLogFile.readText(StandardCharsets.UTF_8).trimEnd('\n') else ""
        }.getOrDefault("")
        val currText = runCatching {
            if (currentLogFile.isFile) currentLogFile.readText(StandardCharsets.UTF_8).trimEnd('\n') else ""
        }.getOrDefault("")
        return buildString {
            if (prevText.isNotEmpty()) append(prevText)
            if (prevText.isNotEmpty() && currText.isNotEmpty()) append('\n')
            if (currText.isNotEmpty()) append(currText)
        }
    }

    fun clearFiles() {
        while (queue.poll() != null) {
            queuedCount.decrementAndGet()
        }
        synchronized(writeLock) {
            runCatching { if (previousLogFile.exists()) previousLogFile.delete() }
            runCatching { if (currentLogFile.exists()) currentLogFile.delete() }
        }
    }

    companion object {
        const val CURRENT_LOG_NAME = "current.log"
        const val PREVIOUS_LOG_NAME = "previous.log"
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L // 2 MB
        const val DEFAULT_BATCH_SIZE = 50
        const val DEFAULT_FLUSH_INTERVAL_MS = 2_000L
        const val PREVIOUS_PROCESS_SEPARATOR = "--- previous process ---"
    }
}

class BufferedLogStore(
    private val maxStandardEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxPinnedEntries: Int = DEFAULT_PINNED_CAPACITY,
    private val throttleMs: Long = DEFAULT_THROTTLE_MS,
    private val nowWallMs: () -> Long = { System.currentTimeMillis() },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val ioScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {
    private val lock = Any()
    private val standardBuffer = ArrayDeque<LogEntry>(maxStandardEntries)
    private val pinnedBuffer = ArrayDeque<LogEntry>(maxPinnedEntries)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    @Volatile
    private var fileWriter: RollingLogFileWriter? = null

    @Volatile
    private var previousProcessHistory: String = ""

    @Volatile
    private var persistenceInitialized: Boolean = false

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

    /**
     * Attaches rolling file persistence at [logsDir] and loads previous+current logs
     * (separated by [RollingLogFileWriter.PREVIOUS_PROCESS_SEPARATOR]) to the front of the buffer.
     * Safe to invoke synchronously during startup or tests.
     */
    fun attachPersistence(
        logsDir: File,
        maxFileBytes: Long = RollingLogFileWriter.DEFAULT_MAX_FILE_BYTES,
        batchSize: Int = RollingLogFileWriter.DEFAULT_BATCH_SIZE,
        flushIntervalMs: Long = RollingLogFileWriter.DEFAULT_FLUSH_INTERVAL_MS,
        loadHistoryNow: Boolean = true
    ) {
        if (persistenceInitialized) return
        synchronized(this) {
            if (persistenceInitialized) return
            val writer = RollingLogFileWriter(
                logsDir = logsDir,
                maxFileBytes = maxFileBytes,
                batchSize = batchSize,
                flushIntervalMs = flushIntervalMs,
                scope = ioScope
            )
            fileWriter = writer
            persistenceInitialized = true
            if (loadHistoryNow) {
                loadPreviousHistoryFromWriter(writer)
            }
        }
    }

    private fun loadPreviousHistoryFromWriter(writer: RollingLogFileWriter) {
        val rawHistory = writer.readCombinedHistory()
        if (rawHistory.isBlank()) return
        previousProcessHistory = rawHistory
        val historyLines = rawHistory.lineSequence()
            .filter { it.isNotBlank() }
            .toList()
            .takeLast((maxStandardEntries / 2).coerceAtLeast(100))
        val baseTs = (nowWallMs() - historyLines.size.toLong() - 10L).coerceAtLeast(1L)
        synchronized(lock) {
            val existingStd = standardBuffer.toList()
            standardBuffer.clear()
            historyLines.forEachIndexed { idx, line ->
                val redactedLine = InputValidators.redactSensitiveForLog(line)
                val parsedEntry = LogEntry(
                    timestampMs = baseTs + idx,
                    level = parsePersistedLevel(redactedLine),
                    tag = "PrevProc",
                    message = redactedLine
                )
                if (standardBuffer.size >= maxStandardEntries) standardBuffer.removeFirst()
                standardBuffer.addLast(parsedEntry)
            }
            if (standardBuffer.size >= maxStandardEntries) standardBuffer.removeFirst()
            standardBuffer.addLast(
                LogEntry(
                    timestampMs = baseTs + historyLines.size,
                    level = LogLevel.INFO,
                    tag = "Process",
                    message = RollingLogFileWriter.PREVIOUS_PROCESS_SEPARATOR
                )
            )
            for (item in existingStd) {
                if (standardBuffer.size >= maxStandardEntries) standardBuffer.removeFirst()
                standardBuffer.addLast(item)
            }
            dirty = true
        }
        if (_logs.subscriptionCount.value > 0) {
            publishSnapshotNow()
        }
    }

    private fun parsePersistedLevel(line: String): LogLevel = when {
        line.contains(" [ERROR/") -> LogLevel.ERROR
        line.contains(" [WARN/") -> LogLevel.WARN
        else -> LogLevel.INFO
    }

    fun log(level: LogLevel, tag: String, message: String) {
        if (isLibboxSpam(tag, message) && level != LogLevel.WARN && level != LogLevel.ERROR) {
            return
        }
        val redacted = InputValidators.redactSensitiveForLog(message)
        val now = nowWallMs()
        val dedupKey = "${level.name}|$tag|$redacted"
        val isCritical = level == LogLevel.WARN || level == LogLevel.ERROR || tag in CRITICAL_TAGS

        val hasSubscribers: Boolean
        val persistedEntry: LogEntry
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

            persistedEntry = LogEntry(
                timestampMs = now,
                level = level,
                tag = tag,
                message = redacted + flushedSuffix
            )

            if (isCritical) {
                if (pinnedBuffer.size >= maxPinnedEntries) {
                    pinnedBuffer.removeFirst()
                }
                appendChronological(pinnedBuffer, persistedEntry)
            } else {
                if (standardBuffer.size >= maxStandardEntries) {
                    standardBuffer.removeFirst()
                }
                appendChronological(standardBuffer, persistedEntry)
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

        // Persist INFO+ outside the ring buffer lock so logging never blocks the connect path.
        if (level != LogLevel.DEBUG) {
            fileWriter?.let { writer ->
                val fmt = timeFormatThreadLocal.get()!!
                writer.enqueue(formatEntry(fmt, persistedEntry))
            }
        }
    }

    fun flushNow() {
        publishSnapshotNow()
    }

    fun flushPersistentNow() {
        fileWriter?.flushSync()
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
            previousProcessHistory = ""
            dirty = false
            flushJob?.cancel()
            flushJob = null
        }
        fileWriter?.clearFiles()
        _logs.value = emptyList()
    }

    fun lastLines(maxLines: Int = 200): List<String> {
        if (maxLines <= 0) return emptyList()
        val fmt = timeFormatThreadLocal.get()!!
        val snapshot = synchronized(lock) {
            mergeSortedRingsLocked(limit = maxLines)
        }
        return snapshot.map { entry -> formatEntry(fmt, entry) }
    }

    fun exportText(): String {
        val fmt = timeFormatThreadLocal.get()!!
        val prevHistory = previousProcessHistory
        val snapshot = synchronized(lock) {
            mergeSortedRingsLocked(limit = maxStandardEntries + maxPinnedEntries)
                .filterNot { it.tag == "PrevProc" || (it.tag == "Process" && it.message == RollingLogFileWriter.PREVIOUS_PROCESS_SEPARATOR) }
        }
        return buildString(prevHistory.length + snapshot.size * 72 + 40) {
            if (prevHistory.isNotBlank()) {
                append(prevHistory)
                append('\n')
                append(RollingLogFileWriter.PREVIOUS_PROCESS_SEPARATOR)
                if (snapshot.isNotEmpty()) append('\n')
            }
            snapshot.forEachIndexed { idx, entry ->
                if (idx > 0) append('\n')
                append(formatEntry(fmt, entry))
            }
        }
    }

    private fun formatEntry(fmt: SimpleDateFormat, entry: LogEntry): String =
        "${fmt.format(Date(entry.timestampMs))} [${entry.level.name}/${entry.tag}] ${entry.message}"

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
            "TunPath", "CoreEvent", "ProcessExit"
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

    fun initPersistence(logsDir: File) = store.attachPersistence(logsDir)

    fun log(level: LogLevel, tag: String, message: String) = store.log(level, tag, message)

    fun i(tag: String, message: String) = log(LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = log(LogLevel.WARN, tag, message)
    fun e(tag: String, message: String) = log(LogLevel.ERROR, tag, message)
    fun d(tag: String, message: String) = log(LogLevel.DEBUG, tag, message)

    fun clear() = store.clear()

    fun lastLines(maxLines: Int = 200): List<String> = store.lastLines(maxLines)

    fun exportText(): String = store.exportText()

    internal fun flushNow() = store.flushNow()

    internal fun flushPersistentNow() = store.flushPersistentNow()
}
