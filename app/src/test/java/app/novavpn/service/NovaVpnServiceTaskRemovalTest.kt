package app.novavpn.service

import app.novavpn.domain.model.VpnState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NovaVpnServiceTaskRemovalTest {

    private fun locateRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("../..", relativePath)
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from working dir ${File(".").absolutePath}")
    }

    @Test
    fun `keeps VPN alive when task is removed in any active or paused state`() {
        val activeStates = listOf(
            VpnState.CONNECTING,
            VpnState.CONNECTED,
            VpnState.RECONNECTING,
            VpnState.RECOVERING,
            VpnState.PAUSED
        )
        for (state in activeStates) {
            assertTrue(
                "Expected VPN to stay alive on task removal when state=$state",
                NovaVpnService.shouldKeepAliveOnTaskRemoved(state, isUserStopping = false)
            )
            assertFalse(
                "Expected VPN not to stay alive when user is stopping even if state=$state",
                NovaVpnService.shouldKeepAliveOnTaskRemoved(state, isUserStopping = true)
            )
        }

        assertFalse(
            NovaVpnService.shouldKeepAliveOnTaskRemoved(VpnState.DISCONNECTED, isUserStopping = false)
        )
        assertFalse(
            NovaVpnService.shouldKeepAliveOnTaskRemoved(VpnState.ERROR, isUserStopping = false)
        )
    }

    @Test
    fun `manifest sets stopWithTask false and service does not initiate stop onTaskRemoved`() {
        val manifest = locateRepoFile("app/src/main/AndroidManifest.xml").readText()
        assertTrue(
            "NovaVpnService must declare android:stopWithTask=\"false\"",
            manifest.contains("android:stopWithTask=\"false\"")
        )

        val serviceSrc = locateRepoFile("app/src/main/java/app/novavpn/service/NovaVpnService.kt").readText()
        val taskRemovedSection = serviceSrc.substringAfter("override fun onTaskRemoved(")
            .substringBefore("override fun onDestroy(")
        assertFalse(
            "onTaskRemoved must NOT tear down active VPN via initiateIntentionalStop",
            taskRemovedSection.contains("initiateIntentionalStop")
        )
    }
}
