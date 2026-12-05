package app.novavpn.service

import app.novavpn.domain.model.LogEntry
import app.novavpn.domain.model.LogLevel
import app.novavpn.domain.model.RouteChain
import app.novavpn.domain.model.TunEngineType
import app.novavpn.domain.model.VpnRuntimeStatus
import app.novavpn.domain.model.VpnState
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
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
    fun `manifest isolates NovaVpnService in vpn process and sets stopWithTask false`() {
        val manifest = locateRepoFile("app/src/main/AndroidManifest.xml").readText()
        val vpnServiceBlock = manifest.substringAfter("app.novavpn.service.NovaVpnService")
            .substringBefore("</service>")
        assertTrue(
            "NovaVpnService must declare android:process=\":vpn\" so closing main UI task cannot kill tunnel",
            vpnServiceBlock.contains("android:process=\":vpn\"")
        )
        assertTrue(
            "NovaVpnService must declare android:stopWithTask=\"false\"",
            vpnServiceBlock.contains("android:stopWithTask=\"false\"")
        )

        val serviceSrc = locateRepoFile("app/src/main/java/app/novavpn/service/NovaVpnService.kt").readText()
        val taskRemovedSection = serviceSrc.substringAfter("override fun onTaskRemoved(")
            .substringBefore("override fun onDestroy(")
        assertFalse(
            "onTaskRemoved must NOT tear down active VPN via initiateIntentionalStop",
            taskRemovedSection.contains("initiateIntentionalStop")
        )
        assertTrue(
            "onTaskRemoved must honor startCommandPending during initial startup window",
            taskRemovedSection.contains("startCommandPending")
        )

        val nullActionSection = serviceSrc.substringAfter("null -> {")
            .substringBefore("return START_STICKY")
        val fgIndex = nullActionSection.indexOf("startForegroundCompat(")
        val launchIndex = nullActionSection.indexOf("serviceScope.launch")
        assertTrue(
            "START_STICKY null-intent restart must call startForegroundCompat synchronously before serviceScope.launch",
            fgIndex in 0 until launchIndex
        )
    }

    @Test
    fun `ipc protocol round trips runtime status and log entries`() {
        val status = VpnRuntimeStatus(
            state = VpnState.CONNECTED,
            activeProfileName = "IR-MCI",
            activeRoute = RouteChain.AETHER,
            activeTunEngine = TunEngineType.SING_BOX_LIBBOX,
            socksPort = 10808,
            exitIp = "1.2.3.4",
            pingMs = 84
        )
        val decodedStatus = VpnIpcProtocol.json.decodeFromString<VpnRuntimeStatus>(
            VpnIpcProtocol.json.encodeToString(status)
        )
        assertEquals(status, decodedStatus)

        val snapshot = VpnRuntimeSnapshot(vpnPid = 4321, updatedAtMs = 99_000L, status = status)
        val decodedSnapshot = VpnIpcProtocol.json.decodeFromString<VpnRuntimeSnapshot>(
            VpnIpcProtocol.json.encodeToString(snapshot)
        )
        assertEquals(snapshot, decodedSnapshot)

        val log = LogEntry(timestampMs = 123456L, level = LogLevel.INFO, tag = "VPN", message = "ready")
        val decodedLog = VpnIpcProtocol.json.decodeFromString<LogEntry>(
            VpnIpcProtocol.json.encodeToString(log)
        )
        assertEquals(log, decodedLog)
    }
}
