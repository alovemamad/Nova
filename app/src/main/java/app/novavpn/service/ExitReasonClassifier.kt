package app.novavpn.service

import app.novavpn.domain.model.VpnState

enum class ClassifiedExitCategory {
    USER_STOP,
    SYSTEM_KILLED,
    CRASH,
    VPN_REVOKED,
    NETWORK_LOST
}

data class ClassifiedExitReason(
    val category: ClassifiedExitCategory,
    val exitCode: Int?,
    val signalName: String?,
    val summary: String
)

object ExitReasonClassifier {
    fun signalNameForExitCode(code: Int): String? = when (code) {
        129 -> "SIGHUP"
        134 -> "SIGABRT"
        135 -> "SIGBUS"
        136 -> "SIGFPE"
        137 -> "SIGKILL"
        139 -> "SIGSEGV"
        141 -> "SIGPIPE"
        143 -> "SIGTERM"
        else -> null
    }

    fun classify(
        exitCode: Int? = null,
        intentionalStop: Boolean = false,
        permissionRevoked: Boolean = false,
        networkLost: Boolean = false,
        processName: String = "core"
    ): ClassifiedExitReason {
        val sig = exitCode?.let { signalNameForExitCode(it) }
        return when {
            permissionRevoked -> ClassifiedExitReason(
                category = ClassifiedExitCategory.VPN_REVOKED,
                exitCode = exitCode,
                signalName = sig,
                summary = "VPN permission revoked"
            )
            intentionalStop -> ClassifiedExitReason(
                category = ClassifiedExitCategory.USER_STOP,
                exitCode = exitCode,
                signalName = sig,
                summary = if (exitCode != null) {
                    "User stop ($processName code=$exitCode${sig?.let { "/$it" } ?: ""})"
                } else {
                    "User stop"
                }
            )
            networkLost -> ClassifiedExitReason(
                category = ClassifiedExitCategory.NETWORK_LOST,
                exitCode = exitCode,
                signalName = sig,
                summary = "Network lost"
            )
            exitCode == 137 -> ClassifiedExitReason(
                category = ClassifiedExitCategory.SYSTEM_KILLED,
                exitCode = 137,
                signalName = "SIGKILL",
                summary = "Killed by system ($processName 137/SIGKILL, OOM/phantom-process killer)"
            )
            exitCode == 143 -> ClassifiedExitReason(
                category = ClassifiedExitCategory.SYSTEM_KILLED,
                exitCode = 143,
                signalName = "SIGTERM",
                summary = "Killed by system ($processName 143/SIGTERM)"
            )
            exitCode != null -> {
                val sigLabel = sig?.let { "/$it" } ?: ""
                ClassifiedExitReason(
                    category = ClassifiedExitCategory.CRASH,
                    exitCode = exitCode,
                    signalName = sig,
                    summary = "Crash ($processName exited code=$exitCode$sigLabel)"
                )
            }
            else -> ClassifiedExitReason(
                category = ClassifiedExitCategory.CRASH,
                exitCode = null,
                signalName = null,
                summary = "Unexpected drop ($processName unavailable)"
            )
        }
    }
}

enum class TunnelConsistencyAction {
    NO_OP,
    ENSURE_RECOVERING_NOTIFICATION,
    TEARDOWN_WITH_NOTICE
}

object TunnelConsistencyEvaluator {
    const val CORE_DEAD_GRACE_MS = 8_000L

    fun evaluate(
        state: VpnState,
        isUserStopping: Boolean,
        isPaused: Boolean,
        coreDeadDurationMs: Long,
        tunEngineRunning: Boolean,
        hasTunInterface: Boolean,
        isRecoveryLadderActive: Boolean
    ): TunnelConsistencyAction {
        if (isUserStopping ||
            state == VpnState.DISCONNECTED ||
            state == VpnState.ERROR ||
            state == VpnState.CONNECTING ||
            state == VpnState.VALIDATING ||
            state == VpnState.DISCONNECTING
        ) {
            return TunnelConsistencyAction.NO_OP
        }
        if (isPaused || state == VpnState.PAUSED) {
            return if (coreDeadDurationMs > CORE_DEAD_GRACE_MS) {
                TunnelConsistencyAction.TEARDOWN_WITH_NOTICE
            } else {
                TunnelConsistencyAction.NO_OP
            }
        }

        // state is CONNECTED, DEGRADED, RECONNECTING, or RECOVERING
        val broken = coreDeadDurationMs > CORE_DEAD_GRACE_MS || !tunEngineRunning || !hasTunInterface
        if (!broken) {
            return TunnelConsistencyAction.NO_OP
        }
        return if (isRecoveryLadderActive && (state == VpnState.RECOVERING || state == VpnState.RECONNECTING)) {
            TunnelConsistencyAction.ENSURE_RECOVERING_NOTIFICATION
        } else {
            TunnelConsistencyAction.TEARDOWN_WITH_NOTICE
        }
    }
}
