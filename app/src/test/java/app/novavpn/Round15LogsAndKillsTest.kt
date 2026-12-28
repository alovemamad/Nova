package app.novavpn

import android.app.ApplicationExitInfo
import app.novavpn.core.ProcessExitTracker
import app.novavpn.data.log.BufferedLogStore
import app.novavpn.data.log.LogShareHelper
import app.novavpn.data.log.RollingLogFileWriter
import app.novavpn.domain.model.LogLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.charset.StandardCharsets

class Round15LogsAndKillsTest {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun `z1 large exportText writes full cache file, keeps last 5, caps EXTRA_TEXT summary and clipboard`() {
        val cacheDir = tempDir.newFolder("cache")
        val bigLine = "2026-12-28 01:00:00.000 [INFO/Tunnel] " + "x".repeat(180)
        val bigContent = buildString {
            repeat(10_500) { i ->
                append(i).append(' ').append(bigLine).append('\n')
            }
        }
        val rawBytes = bigContent.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Expected test export > 2MB, got $rawBytes", rawBytes > 2 * 1024 * 1024)

        var lastFile = LogShareHelper.writeShareLogFile(cacheDir, "old", nowMs = 1_000L)
        for (idx in 2..7) {
            lastFile = LogShareHelper.writeShareLogFile(
                cacheDir = cacheDir,
                content = if (idx == 7) bigContent else "sample-$idx",
                nowMs = idx * 1_000L
            )
        }

        val logsFolder = java.io.File(cacheDir, LogShareHelper.CACHE_SUBDIR)
        val keptFiles = logsFolder.listFiles { f -> f.isFile && f.name.endsWith(".txt") }.orEmpty()
        assertEquals(LogShareHelper.MAX_CACHE_FILES, keptFiles.size)
        assertTrue(lastFile.exists())
        assertEquals(rawBytes.toLong(), lastFile.length())

        val summary = LogShareHelper.buildShareSummary(bigContent, label = "Nova VPN Logs")
        val summaryBytes = summary.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("EXTRA_TEXT summary must be <= 2048 bytes, got $summaryBytes", summaryBytes <= LogShareHelper.MAX_SUMMARY_BYTES)
        assertTrue(summary.contains("Nova VPN Logs"))

        val clipped = LogShareHelper.truncateForClipboard(bigContent)
        val clippedBytes = clipped.toByteArray(StandardCharsets.UTF_8).size
        assertTrue("Clipboard copy must be <= 400KB, got $clippedBytes", clippedBytes <= LogShareHelper.MAX_CLIPBOARD_BYTES)
        assertTrue(clipped.endsWith(bigContent.takeLast(120)))
    }

    @Test
    fun `z2 rolling log rotates at cap and restart export starts with previous process logs`() {
        val logsDir = tempDir.newFolder("files_logs")
        val capBytes = 4_096L

        val store1 = BufferedLogStore(
            maxStandardEntries = 200,
            maxPinnedEntries = 50,
            throttleMs = 0L,
            nowWallMs = { 1_760_000_000_000L }
        )
        store1.attachPersistence(logsDir = logsDir, maxFileBytes = capBytes, batchSize = 1000, flushIntervalMs = 60_000L)

        // Log DEBUG (must NOT persist to file) and enough INFO lines to exceed cap and rotate.
        store1.log(LogLevel.DEBUG, "DbgOnly", "should-not-persist")
        repeat(60) { i ->
            store1.log(LogLevel.INFO, "TunnelStart", "line-$i " + "A".repeat(120))
        }
        store1.flushPersistentNow()

        val currentFile = java.io.File(logsDir, RollingLogFileWriter.CURRENT_LOG_NAME)
        val previousFile = java.io.File(logsDir, RollingLogFileWriter.PREVIOUS_LOG_NAME)
        assertTrue("current.log must exist", currentFile.exists())
        assertTrue("previous.log must exist after rotation", previousFile.exists())
        assertTrue("current.log must stay <= cap ($capBytes), was ${currentFile.length()}", currentFile.length() <= capBytes)
        assertTrue("DEBUG entry must not be written to rolling log", !previousFile.readText().contains("should-not-persist"))
        assertTrue("DEBUG entry must not be written to current.log", !currentFile.readText().contains("should-not-persist"))

        // Simulated process restart reading same directory.
        val store2 = BufferedLogStore(
            maxStandardEntries = 200,
            maxPinnedEntries = 50,
            throttleMs = 0L,
            nowWallMs = { 1_760_000_010_000L }
        )
        store2.attachPersistence(logsDir = logsDir, maxFileBytes = capBytes, batchSize = 1000, flushIntervalMs = 60_000L)
        store2.log(LogLevel.INFO, "NovaVpnApp", "new-process-started")

        val exported = store2.exportText()
        val sepIdx = exported.indexOf(RollingLogFileWriter.PREVIOUS_PROCESS_SEPARATOR)
        assertTrue("Export must contain previous process separator", sepIdx > 0)
        assertTrue("Export must start with previous process logs", exported.substring(0, sepIdx).contains("TunnelStart"))
        assertTrue("New process entry must appear after separator", exported.substring(sepIdx).contains("new-process-started"))
    }

    @Test
    fun `z3 formats exit info line and decides notice vs autoreconnect with 10m cooldown`() {
        val snap = ProcessExitTracker.ProcessExitSnapshot(
            reasonCode = ApplicationExitInfo.REASON_LOW_MEMORY,
            reasonName = ProcessExitTracker.mapExitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY),
            status = 0,
            importance = 125,
            timestampMs = 1_760_000_123_456L,
            pssKb = 184320L,
            description = "lmk kill"
        )
        assertEquals(
            "PreviousExit reason=LOW_MEMORY status=0 importance=125 ts=1760000123456 pss=184320 desc=lmk kill",
            ProcessExitTracker.formatExitLogLine(snap)
        )

        val t0 = 1_760_000_000_000L
        // User requested exit -> NONE even if VPN was active and autoConnect is on.
        assertEquals(
            ProcessExitTracker.RestartAction.NONE,
            ProcessExitTracker.decideRestartAction("USER_REQUESTED", vpnWasActive = true, autoConnectEnabled = true, lastAutoReconnectAtMs = 0L, nowMs = t0)
        )
        // System kill, VPN was NOT active -> NONE.
        assertEquals(
            ProcessExitTracker.RestartAction.NONE,
            ProcessExitTracker.decideRestartAction("LOW_MEMORY", vpnWasActive = false, autoConnectEnabled = true, lastAutoReconnectAtMs = 0L, nowMs = t0)
        )
        // System kill, VPN active, autoConnect OFF -> NOTICE.
        assertEquals(
            ProcessExitTracker.RestartAction.NOTICE,
            ProcessExitTracker.decideRestartAction("SIGNALED", vpnWasActive = true, autoConnectEnabled = false, lastAutoReconnectAtMs = 0L, nowMs = t0)
        )
        // System kill, VPN active, autoConnect ON, outside cooldown -> AUTO_RECONNECT.
        assertEquals(
            ProcessExitTracker.RestartAction.AUTO_RECONNECT,
            ProcessExitTracker.decideRestartAction("EXCESSIVE_RESOURCE_USAGE", vpnWasActive = true, autoConnectEnabled = true, lastAutoReconnectAtMs = 0L, nowMs = t0)
        )
        // System kill, VPN active, autoConnect ON, inside 10m cooldown -> NOTICE (no loop).
        assertEquals(
            ProcessExitTracker.RestartAction.NOTICE,
            ProcessExitTracker.decideRestartAction(
                "OTHER",
                vpnWasActive = true,
                autoConnectEnabled = true,
                lastAutoReconnectAtMs = t0 - 60_000L,
                nowMs = t0
            )
        )
        // After 10m cooldown elapses -> AUTO_RECONNECT allowed again.
        assertEquals(
            ProcessExitTracker.RestartAction.AUTO_RECONNECT,
            ProcessExitTracker.decideRestartAction(
                "LOW_MEMORY",
                vpnWasActive = true,
                autoConnectEnabled = true,
                lastAutoReconnectAtMs = t0 - ProcessExitTracker.AUTO_RECONNECT_COOLDOWN_MS,
                nowMs = t0
            )
        )
    }
}
