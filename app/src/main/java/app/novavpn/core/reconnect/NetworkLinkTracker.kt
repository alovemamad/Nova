package app.novavpn.core.reconnect

/**
 * Pure state machine tracking physical network link capability transitions:
 * - Detects suspended or unvalidated link drops with debounce (>= 1500ms)
 * - Detects link recovery after being down for >= 2500ms
 * - Safely handles API < 28 where NET_CAPABILITY_NOT_SUSPENDED is unavailable
 */
class NetworkLinkTracker(
    private val debounceDownMs: Long = 1_500L,
    private val minDownForRecoveryMs: Long = 2_500L,
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    sealed class Event {
        data object None : Event()
        data class LinkDown(val reason: String) : Event()
        data class LinkRecovered(val downForMs: Long, val reason: String) : Event()
    }

    private var isDown: Boolean = false
    private var downStartedAtMs: Long? = null
    private var lastHandle: Long? = null
    private var pendingDownReason: String? = null
    private var pendingDownSinceMs: Long? = null

    val isCurrentlyDown: Boolean
        get() = isDown

    fun onCapabilities(
        handle: Long?,
        validated: Boolean,
        notSuspended: Boolean,
        atMs: Long = nowMs()
    ): Event {
        val linkHealthy = validated && notSuspended
        val handleChanged = lastHandle != null && handle != null && lastHandle != handle
        lastHandle = handle ?: lastHandle

        if (linkHealthy) {
            pendingDownReason = null
            pendingDownSinceMs = null
            if (isDown) {
                val downStart = downStartedAtMs ?: atMs
                val downDuration = (atMs - downStart).coerceAtLeast(0L)
                isDown = false
                downStartedAtMs = null
                if (downDuration >= minDownForRecoveryMs || handleChanged) {
                    val reason = if (handleChanged) "handle_changed_on_recovery" else "link_validated_and_unsuspended"
                    return Event.LinkRecovered(downDuration, reason)
                }
            } else if (handleChanged && downStartedAtMs != null) {
                val downStart = downStartedAtMs!!
                val downDuration = (atMs - downStart).coerceAtLeast(0L)
                downStartedAtMs = null
                return Event.LinkRecovered(downDuration, "network_switch")
            }
            return Event.None
        } else {
            val reason = if (!notSuspended) "SUSPENDED" else "UNVALIDATED"
            if (!isDown) {
                val pStart = pendingDownSinceMs ?: atMs.also { pendingDownSinceMs = it }
                pendingDownReason = reason
                if ((atMs - pStart) >= debounceDownMs) {
                    isDown = true
                    downStartedAtMs = pStart
                    pendingDownSinceMs = null
                    return Event.LinkDown(reason)
                }
            }
            return Event.None
        }
    }

    fun onLost(handle: Long?, atMs: Long = nowMs()): Event {
        if (handle != null) {
            lastHandle = handle
        }
        pendingDownReason = null
        pendingDownSinceMs = null
        if (!isDown) {
            isDown = true
            downStartedAtMs = atMs
            return Event.LinkDown("LOST")
        }
        return Event.None
    }

    fun reset() {
        isDown = false
        downStartedAtMs = null
        lastHandle = null
        pendingDownReason = null
        pendingDownSinceMs = null
    }
}
