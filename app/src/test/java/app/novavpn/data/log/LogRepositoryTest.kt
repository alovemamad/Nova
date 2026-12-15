package app.novavpn.data.log

import app.novavpn.domain.model.LogLevel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRepositoryTest {

    @Test
    fun `CRITICAL_TAGS contains all required dead-tunnel and watchdog tags`() {
        assertTrue(LogRepository.CRITICAL_TAGS.containsAll(listOf("TunPath", "CoreEvent", "NetEvent", "Watchdog")))
    }

    @Test
    fun `pinned critical tags survive heavy standard info log spam and merge chronologically`() {
        var now = 1_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = BufferedLogStore(
                maxStandardEntries = 5,
                maxPinnedEntries = 10,
                throttleMs = 0L,
                nowWallMs = { now },
                scope = scope
            )
            store.log(LogLevel.INFO, "TunPath", "vote=bad")
            now += 10L
            store.log(LogLevel.INFO, "CoreEvent", "MASQUE tunnel ended -> moved to this line")
            now += 10L
            store.log(LogLevel.INFO, "NetEvent", "onLinkPropertiesChanged wlan0")
            now += 10L
            store.log(LogLevel.INFO, "Watchdog", "Zero-RX safety net triggered")

            // Flood standard ring buffer well past its capacity of 5
            repeat(25) { idx ->
                now += 10L
                store.log(LogLevel.INFO, "NoiseTag", "info spam #$idx")
            }

            store.flushNow()
            val lines = store.lastLines(maxLines = 50)
            val joined = lines.joinToString("\n")
            assertTrue(joined.contains("[INFO/TunPath]"))
            assertTrue(joined.contains("[INFO/CoreEvent]"))
            assertTrue(joined.contains("[INFO/NetEvent]"))
            assertTrue(joined.contains("[INFO/Watchdog]"))

            // Verify chronological ordering from two-pointer merge
            val snapshot = store.logs.value
            for (i in 1 until snapshot.size) {
                assertTrue(snapshot[i - 1].timestampMs <= snapshot[i].timestampMs)
            }
            // Standard buffer kept only the last 5 non-critical logs
            val noiseCount = snapshot.count { it.tag == "NoiseTag" }
            assertEquals(5, noiseCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `isLibboxSpam filters per-connection chatter using precompiled regex while preserving warns`() {
        assertTrue(BufferedLogStore.isLibboxSpam("libbox", "inbound/tun: inbound connection from 10.0.0.1"))
        assertTrue(BufferedLogStore.isLibboxSpam("sing-box", "dns: exchanged example.com A [12ms]"))
        assertFalse(BufferedLogStore.isLibboxSpam("TunPath", "probe [12ms]"))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val store = BufferedLogStore(maxStandardEntries = 20, maxPinnedEntries = 20, throttleMs = 0L, scope = scope)
            store.log(LogLevel.INFO, "libbox", "outbound connection to 1.1.1.1:443 [15ms]")
            store.log(LogLevel.WARN, "libbox", "outbound connection warning [15ms]")
            store.flushNow()
            assertEquals(1, store.logs.value.size)
            assertEquals(LogLevel.WARN, store.logs.value.first().level)
        } finally {
            scope.cancel()
        }
    }
}
