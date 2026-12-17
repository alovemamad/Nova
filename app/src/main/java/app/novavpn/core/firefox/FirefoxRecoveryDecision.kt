package app.novavpn.core.firefox

enum class FirefoxRecoveryAction {
    NONE,
    RESTART_FXCORE_ONLY,
    FULL_CHAIN_RESTART
}

object FirefoxRecoveryDecision {
    const val FULL_CHAIN_MIN_INTERVAL_SEC: Long = 120L

    fun decide(
        aetherAlive: Boolean,
        fxcoreOk: Boolean,
        secondsSinceLastRestart: Long
    ): FirefoxRecoveryAction = when {
        !aetherAlive -> if (secondsSinceLastRestart >= FULL_CHAIN_MIN_INTERVAL_SEC) {
            FirefoxRecoveryAction.FULL_CHAIN_RESTART
        } else {
            FirefoxRecoveryAction.NONE
        }
        !fxcoreOk -> FirefoxRecoveryAction.RESTART_FXCORE_ONLY
        else -> FirefoxRecoveryAction.NONE
    }
}
