package app.novavpn.domain.model

import app.novavpn.data.log.LogRepository
import java.util.Locale

/**
 * C1: Identifies the exact origin of every VPN/proxy stop request so logs can distinguish
 * intentional user stops from notification/tile/widget/diagnostics/system stops.
 */
enum class StopSource {
    UI_BUTTON,
    NOTIFICATION,
    TILE,
    WIDGET,
    PROXY_SERVICE,
    DIAGNOSTICS,
    BATCH_TEST,
    SETTINGS_CHANGE,
    MODE_SWITCH,
    REVOKE,
    SYSTEM_UNKNOWN;

    companion object {
        const val EARLY_STOP_WINDOW_MS: Long = 10L * 60_000L
        const val RECENT_UI_INTERACTION_WINDOW_MS: Long = 60_000L

        @Volatile
        private var lastUiInteractionMs: Long = 0L

        fun fromExtra(raw: String?): StopSource {
            if (raw.isNullOrBlank()) return SYSTEM_UNKNOWN
            val normalized = raw.trim().uppercase(Locale.US)
            return entries.firstOrNull { it.name == normalized } ?: SYSTEM_UNKNOWN
        }

        fun recordUiInteraction(nowMs: Long = System.currentTimeMillis()) {
            lastUiInteractionMs = nowMs
        }

        fun resetUiInteractionForTests() {
            lastUiInteractionMs = 0L
        }

        fun hasRecentUiInteraction(nowMs: Long = System.currentTimeMillis()): Boolean {
            val last = lastUiInteractionMs
            if (last <= 0L) return false
            return (nowMs - last) in 0L..RECENT_UI_INTERACTION_WINDOW_MS
        }

        /**
         * Only explicit user-facing stop origins trigger the 10-minute auto-connect cooldown.
         * Diagnostics, batch tests, settings changes, and mode switches never block auto-reconnect.
         */
        fun isExplicitUserDisconnect(source: StopSource): Boolean = when (source) {
            UI_BUTTON, NOTIFICATION, TILE, WIDGET, PROXY_SERVICE -> true
            DIAGNOSTICS, BATCH_TEST, SETTINGS_CHANGE, MODE_SWITCH, REVOKE, SYSTEM_UNKNOWN -> false
        }

        /**
         * Emits a WARN when a stop happens during the first 10 minutes of a connection
         * without any UI interaction recorded within the preceding 60 seconds.
         */
        fun shouldWarnEarlyUnattendedStop(
            connectedForMs: Long,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            return connectedForMs in 1L..EARLY_STOP_WINDOW_MS && !hasRecentUiInteraction(nowMs)
        }

        fun formatStopRequestLog(
            source: StopSource,
            caller: String,
            state: VpnState,
            connectedForMs: Long
        ): String {
            val safeCaller = caller.ifBlank { "unknown" }
            val safeConnected = connectedForMs.coerceAtLeast(0L)
            return "StopRequest source=${source.name} caller=$safeCaller state=${state.name} connectedForMs=$safeConnected"
        }

        fun logStopRequest(
            source: StopSource,
            caller: String,
            state: VpnState,
            connectedForMs: Long,
            nowMs: Long = System.currentTimeMillis(),
            tag: String = "StopSource"
        ) {
            val msg = formatStopRequestLog(source, caller, state, connectedForMs)
            if (shouldWarnEarlyUnattendedStop(connectedForMs, nowMs)) {
                LogRepository.w(tag, "$msg warning=early_stop_without_recent_ui")
            } else {
                LogRepository.i(tag, msg)
            }
        }
    }
}
