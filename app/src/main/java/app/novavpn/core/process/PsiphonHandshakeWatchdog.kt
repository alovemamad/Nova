package app.novavpn.core.process

enum class HandshakeWatchdogAction {
    NONE,
    START_TIMER,
    EXTEND_TIMER,
    CANCEL_TIMER,
    TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
}

/**
 * Pure state machine tracking the Psiphon handshake helper startup logs (Y2 soft budget):
 * - Line containing "[handoff] starting psiphon in" starts a 15 s timer.
 * - Line containing "psiphon in" and "is up on" cancels the timer.
 * - If "psiphon ... can leave from" appears before "is up", extends budget once from 15 s to 30 s.
 * - Further progress lines in that window may extend up to a hard cap of 40 s (never beyond).
 * - If timer expires or "failed to fetch common remote server list" appears before "is up":
 *   triggers country-first fallback retry.
 */
class PsiphonHandshakeWatchdog(
    private val initialTimeoutMs: Long = 15_000L,
    private val extendedTimeoutMs: Long = 18_000L,
    private val maxTimeoutMs: Long = 18_000L
) {
    private var timerStartedAtMs: Long = 0L
    private var currentTimeoutMs: Long = initialTimeoutMs
    private var extendedOnCanLeaveFrom: Boolean = false
    private var extendedOnProgress: Boolean = false
    private var waitingForUp: Boolean = false
    private var helperUp: Boolean = false

    val effectiveTimeoutMs: Long
        get() = currentTimeoutMs

    fun onLine(line: String, nowMs: Long): HandshakeWatchdogAction {
        val lower = line.lowercase()
        if (lower.contains("[handoff] starting psiphon in")) {
            timerStartedAtMs = nowMs
            currentTimeoutMs = initialTimeoutMs
            extendedOnCanLeaveFrom = false
            extendedOnProgress = false
            waitingForUp = true
            helperUp = false
            return HandshakeWatchdogAction.START_TIMER
        }

        if (!waitingForUp && !helperUp && lower.contains("psiphon") && lower.contains("can leave from")) {
            timerStartedAtMs = nowMs
            currentTimeoutMs = maxOf(initialTimeoutMs, extendedTimeoutMs).coerceAtMost(maxTimeoutMs)
            extendedOnCanLeaveFrom = true
            extendedOnProgress = false
            waitingForUp = true
            return HandshakeWatchdogAction.START_TIMER
        }

        if (waitingForUp) {
            if (lower.contains("psiphon in") && lower.contains("is up on")) {
                waitingForUp = false
                helperUp = true
                return HandshakeWatchdogAction.CANCEL_TIMER
            }

            if (lower.contains("failed to fetch common remote server list")) {
                waitingForUp = false
                return HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
            }

            if (!extendedOnCanLeaveFrom && lower.contains("psiphon") && lower.contains("can leave from")) {
                extendedOnCanLeaveFrom = true
                currentTimeoutMs = maxOf(currentTimeoutMs, extendedTimeoutMs).coerceAtMost(maxTimeoutMs)
                return HandshakeWatchdogAction.EXTEND_TIMER
            }

            if (extendedOnCanLeaveFrom && !extendedOnProgress && isIntermediateProgressLine(lower)) {
                extendedOnProgress = true
                currentTimeoutMs = maxTimeoutMs
                return HandshakeWatchdogAction.EXTEND_TIMER
            }

            if (nowMs - timerStartedAtMs >= currentTimeoutMs) {
                waitingForUp = false
                return HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
            }
        }
        return HandshakeWatchdogAction.NONE
    }

    private fun isIntermediateProgressLine(lower: String): Boolean =
        lower.contains("quic handshake done") ||
            lower.contains("connect-ip status: 200") ||
            lower.contains("tunnels established") ||
            lower.contains("connected server")

    fun remainingBudgetMs(nowMs: Long): Long {
        if (!waitingForUp || timerStartedAtMs <= 0L) return 0L
        return (currentTimeoutMs - (nowMs - timerStartedAtMs)).coerceAtLeast(0L)
    }

    fun onTimerExpired(nowMs: Long = timerStartedAtMs + currentTimeoutMs): HandshakeWatchdogAction {
        if (!waitingForUp || helperUp) return HandshakeWatchdogAction.NONE
        if (nowMs - timerStartedAtMs < currentTimeoutMs) return HandshakeWatchdogAction.NONE
        waitingForUp = false
        return HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
    }

    fun reset() {
        timerStartedAtMs = 0L
        currentTimeoutMs = initialTimeoutMs
        extendedOnCanLeaveFrom = false
        extendedOnProgress = false
        waitingForUp = false
        helperUp = false
    }

    fun elapsedSinceStart(nowMs: Long): Long? =
        if (timerStartedAtMs > 0L && nowMs >= timerStartedAtMs) nowMs - timerStartedAtMs else null
}

/**
 * E4: Tracks recent Psiphon startup durations ("psiphon ... is up") per network key.
 * Keeps the median of the last 5 samples. When median > 8 s, reports Psiphon as slow
 * so the ladder can prefer H2+Psiphon ahead of H3+via if H2+Psiphon is faster.
 */
object PsiphonHealthTracker {
    const val MAX_SAMPLES = 5
    const val SLOW_THRESHOLD_MS = 8_000L

    private val startupsByNetwork = java.util.concurrent.ConcurrentHashMap<String, ArrayDeque<Long>>()

    private fun scopedKey(networkKey: String, country: String): String {
        val net = networkKey.trim().lowercase().ifEmpty { "default" }
        val cc = country.trim().uppercase().ifEmpty { "NONE" }
        return "$net|$cc"
    }

    fun recordStartupMs(networkKey: String, durationMs: Long) {
        if (durationMs <= 0L) return
        val key = networkKey.trim().lowercase().ifEmpty { "default" }
        synchronized(startupsByNetwork) {
            val deque = startupsByNetwork.getOrPut(key) { ArrayDeque() }
            deque.addLast(durationMs)
            while (deque.size > MAX_SAMPLES) {
                deque.removeFirst()
            }
        }
    }

    fun recordStartupMs(networkKey: String, country: String, durationMs: Long) {
        if (durationMs <= 0L) return
        recordStartupMs(scopedKey(networkKey, country), durationMs)
        recordStartupMs(networkKey, durationMs)
    }

    fun medianStartupMs(networkKey: String): Long? {
        val key = networkKey.trim().lowercase().ifEmpty { "default" }
        val samples = synchronized(startupsByNetwork) {
            startupsByNetwork[key]?.toList().orEmpty()
        }
        if (samples.isEmpty()) return null
        val sorted = samples.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2L
    }

    fun medianStartupMs(networkKey: String, country: String): Long? =
        medianStartupMs(scopedKey(networkKey, country))

    fun isSlow(networkKey: String): Boolean {
        val median = medianStartupMs(networkKey) ?: return false
        return median > SLOW_THRESHOLD_MS
    }

    fun isSlow(networkKey: String, country: String): Boolean {
        val median = medianStartupMs(networkKey, country) ?: return false
        return median > SLOW_THRESHOLD_MS
    }

    /**
     * E4: When Psiphon median startup exceeds 8 s and a country is requested,
     * prefer H2+Psiphon over H3+via if H2+Psiphon has a faster measured connect time.
     */
    fun shouldPreferH2PsiphonOverH3Via(
        networkKey: String,
        h2PsiphonMedianMs: Long?,
        h3ViaMedianMs: Long?,
        country: String = ""
    ): Boolean {
        val slow = if (country.isNotBlank()) isSlow(networkKey, country) else isSlow(networkKey)
        if (!slow) return false
        if (h2PsiphonMedianMs == null || h2PsiphonMedianMs <= 0L) return false
        if (h3ViaMedianMs == null || h3ViaMedianMs <= 0L) return true
        return h2PsiphonMedianMs < h3ViaMedianMs
    }

    internal fun clearForTests() {
        startupsByNetwork.clear()
    }
}
