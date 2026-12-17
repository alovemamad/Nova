package app.novavpn.core.process

enum class HandshakeWatchdogAction {
    NONE,
    START_TIMER,
    CANCEL_TIMER,
    TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
}

/**
 * Pure state machine tracking the Psiphon handshake helper startup logs:
 * - Line containing "[handoff] starting psiphon in" starts a 15 s timer.
 * - Line containing "psiphon in" and "is up on" cancels the timer.
 * - If timer expires or "failed to fetch common remote server list" appears before "is up":
 *   triggers immediate retry of the same carrier without `--handshake-via`.
 */
class PsiphonHandshakeWatchdog(
    private val timeoutMs: Long = 15_000L
) {
    private var timerStartedAtMs: Long = 0L
    private var waitingForUp: Boolean = false
    private var helperUp: Boolean = false

    fun onLine(line: String, nowMs: Long): HandshakeWatchdogAction {
        val lower = line.lowercase()
        if (lower.contains("[handoff] starting psiphon in")) {
            timerStartedAtMs = nowMs
            waitingForUp = true
            helperUp = false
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

            if (nowMs - timerStartedAtMs >= timeoutMs) {
                waitingForUp = false
                return HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
            }
        }
        return HandshakeWatchdogAction.NONE
    }

    fun onTimerExpired(): HandshakeWatchdogAction {
        return if (waitingForUp && !helperUp) {
            waitingForUp = false
            HandshakeWatchdogAction.TRIGGER_RETRY_WITHOUT_HANDSHAKE_VIA
        } else {
            HandshakeWatchdogAction.NONE
        }
    }

    fun reset() {
        timerStartedAtMs = 0L
        waitingForUp = false
        helperUp = false
    }
}
