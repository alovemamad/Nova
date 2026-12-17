package app.novavpn.core.firefox

import org.junit.Assert.assertEquals
import org.junit.Test

class FirefoxRecoveryDecisionTest {

    @Test
    fun `rates-limit full chain restart to at most once every 2 minutes when aether is dead`() {
        assertEquals(
            FirefoxRecoveryAction.FULL_CHAIN_RESTART,
            FirefoxRecoveryDecision.decide(
                aetherAlive = false,
                fxcoreOk = false,
                secondsSinceLastRestart = 120L
            )
        )
        assertEquals(
            FirefoxRecoveryAction.NONE,
            FirefoxRecoveryDecision.decide(
                aetherAlive = false,
                fxcoreOk = false,
                secondsSinceLastRestart = 119L
            )
        )
    }

    @Test
    fun `restarts fxcore only when aether is alive and fxcore failed`() {
        assertEquals(
            FirefoxRecoveryAction.RESTART_FXCORE_ONLY,
            FirefoxRecoveryDecision.decide(
                aetherAlive = true,
                fxcoreOk = false,
                secondsSinceLastRestart = 5L
            )
        )
    }

    @Test
    fun `returns NONE when both aether and fxcore are healthy`() {
        assertEquals(
            FirefoxRecoveryAction.NONE,
            FirefoxRecoveryDecision.decide(
                aetherAlive = true,
                fxcoreOk = true,
                secondsSinceLastRestart = 300L
            )
        )
    }
}
