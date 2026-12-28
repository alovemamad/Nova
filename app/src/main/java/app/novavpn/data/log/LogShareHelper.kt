package app.novavpn.data.log

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import app.novavpn.core.DevicePlatform
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Z1: File-based log & diagnostic sharing helper.
 *
 * Avoids passing large text blobs over Binder (`Intent.EXTRA_TEXT` ~1MB shared limit / MIUI crashes)
 * by writing to `cacheDir/logs/<prefix>-<ts>.txt` (retaining last 5 files), sharing via
 * [NovaLogFileProvider] (`EXTRA_STREAM`), and falling back to MediaStore Downloads if no share target opens.
 */
object LogShareHelper {
    const val CACHE_SUBDIR = "logs"
    const val MAX_CACHE_FILES = 5
    const val MAX_SUMMARY_BYTES = 2048
    const val MAX_CLIPBOARD_BYTES = 400 * 1024

    fun authority(context: Context): String = "${context.packageName}.logprovider"

    /**
     * Writes [content] to `<cacheDir>/logs/<prefix>-<nowMs>.txt` and prunes older files,
     * keeping at most [maxFiles] newest files.
     */
    fun writeShareLogFile(
        cacheDir: File,
        content: String,
        prefix: String = "nova-log",
        nowMs: Long = System.currentTimeMillis(),
        maxFiles: Int = MAX_CACHE_FILES
    ): File {
        val dir = File(cacheDir, CACHE_SUBDIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "-").ifBlank { "nova-log" }
        val target = File(dir, "$safePrefix-$nowMs.txt")
        target.writeText(content, StandardCharsets.UTF_8)

        val keep = maxFiles.coerceAtLeast(1)
        val existing = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .orEmpty()
        if (existing.size > keep) {
            existing.drop(keep).forEach { old -> runCatching { old.delete() } }
        }
        return target
    }

    /**
     * Builds a short summary strictly capped at [maxBytes] UTF-8 bytes for `Intent.EXTRA_TEXT`.
     */
    fun buildShareSummary(
        content: String,
        label: String = "Nova VPN Logs",
        maxBytes: Int = MAX_SUMMARY_BYTES
    ): String {
        val byteLen = content.toByteArray(StandardCharsets.UTF_8).size
        val lineCount = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
        val header = "$label (${lineCount} lines, ${byteLen} bytes attached as file)"
        if (maxBytes <= 0) return ""
        val headerBytes = header.toByteArray(StandardCharsets.UTF_8)
        if (headerBytes.size >= maxBytes) {
            return takeUtf8Prefix(header, maxBytes)
        }
        if (content.isBlank()) return header
        val tailBudget = (maxBytes - headerBytes.size - 2).coerceAtLeast(0)
        if (tailBudget < 24) return header
        val snippet = takeUtf8Suffix(content.trim(), tailBudget)
        return "$header\n\n$snippet"
    }

    /**
     * Truncates [content] for clipboard copy: if UTF-8 size exceeds [maxBytes] (default 400KB),
     * keeps only the trailing [maxBytes] bytes aligned cleanly to a line start when possible.
     */
    fun truncateForClipboard(
        content: String,
        maxBytes: Int = MAX_CLIPBOARD_BYTES
    ): String {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return content
        val tail = takeUtf8Suffix(content, maxBytes)
        val firstNewline = tail.indexOf('\n')
        return if (firstNewline in 1 until (tail.length / 4)) {
            tail.substring(firstNewline + 1)
        } else {
            tail
        }
    }

    fun buildShareIntent(
        context: Context,
        content: String,
        prefix: String = "nova-log",
        label: String = "Nova VPN Logs"
    ): Intent {
        val file = writeShareLogFile(
            cacheDir = context.cacheDir,
            content = content,
            prefix = prefix
        )
        val uri = FileProvider.getUriForFile(context, authority(context), file)
        val summary = buildShareSummary(content = content, label = label)
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TEXT, summary)
            putExtra(Intent.EXTRA_SUBJECT, label)
            clipData = ClipData.newUri(context.contentResolver, label, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Saves [content] to Downloads using MediaStore on API 29+ (zero permissions required),
     * falling back to app-specific external Downloads dir on older APIs.
     */
    fun saveToDownloads(
        context: Context,
        content: String,
        prefix: String = "nova-log",
        nowMs: Long = System.currentTimeMillis()
    ): Result<String> = runCatching {
        val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "-").ifBlank { "nova-log" }
        val fileName = "$safePrefix-$nowMs.txt"
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("MediaStore insert returned null")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: error("Failed to open Downloads output stream")
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                "Downloads/$fileName"
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw t
            }
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, "downloads")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, fileName)
            outFile.writeBytes(bytes)
            outFile.absolutePath
        }
    }

    /**
     * Shares [content] via file stream; if starting the chooser fails, automatically saves to
     * Downloads and reports the saved path via [onMessage].
     */
    suspend fun shareOrFallbackToDownloads(
        context: Context,
        content: String,
        chooserTitle: String,
        prefix: String = "nova-log",
        label: String = "Nova VPN Logs",
        onMessage: (String) -> Unit
    ) {
        val shareIntentResult = withContext(Dispatchers.IO) {
            runCatching {
                buildShareIntent(
                    context = context,
                    content = content,
                    prefix = prefix,
                    label = label
                )
            }
        }
        val launched = shareIntentResult.getOrNull()?.let { intent ->
            val chooser = Intent.createChooser(intent, chooserTitle).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            DevicePlatform.safeStartActivity(context, chooser)
        } ?: false

        if (!launched) {
            val saved = withContext(Dispatchers.IO) {
                saveToDownloads(context = context, content = content, prefix = prefix)
            }
            saved.onSuccess { path ->
                onMessage(context.getString(R.string.msg_log_share_fallback_saved, path))
            }.onFailure {
                onMessage(context.getString(R.string.msg_no_app_available))
            }
        }
    }

    private fun takeUtf8Prefix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        var used = 0
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charLen = Character.charCount(cp)
            val pieceBytes = utf8ByteCount(cp)
            if (used + pieceBytes > maxBytes) break
            sb.appendCodePoint(cp)
            used += pieceBytes
            i += charLen
        }
        return sb.toString()
    }

    private fun takeUtf8Suffix(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        var used = 0
        var startIdx = text.length
        while (startIdx > 0) {
            val cp = text.codePointBefore(startIdx)
            val pieceBytes = utf8ByteCount(cp)
            if (used + pieceBytes > maxBytes) break
            used += pieceBytes
            startIdx -= Character.charCount(cp)
        }
        return text.substring(startIdx)
    }

    private fun utf8ByteCount(codePoint: Int): Int = when {
        codePoint <= 0x7F -> 1
        codePoint <= 0x7FF -> 2
        codePoint <= 0xFFFF -> 3
        else -> 4
    }
}
