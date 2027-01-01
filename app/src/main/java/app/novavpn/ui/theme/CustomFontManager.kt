package app.novavpn.ui.theme

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.text.font.FontFamily
import java.io.File

data class ImportedCustomFont(
    val path: String,
    val displayName: String
)

/**
 * T4 Custom Font manager: validates TTF/OTF files (<= 10 MB), copies them into app private filesDir,
 * and builds Compose [FontFamily] instances safely.
 */
object CustomFontManager {
    const val MAX_FONT_BYTES = 10L * 1024L * 1024L
    private const val DIR_NAME = "custom_fonts"

    private fun validateFontHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val tag = "${b0.toChar()}${b1.toChar()}${b2.toChar()}${b3.toChar()}"
        val isTtf = (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) || tag == "true"
        val isOtf = tag == "OTTO"
        val isTtc = tag == "ttcf"
        return isTtf || isOtf || isTtc
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        val raw = (queried ?: uri.lastPathSegment ?: "custom_font.ttf").substringAfterLast('/')
        return raw.ifBlank { "custom_font.ttf" }
    }

    fun importFont(context: Context, uri: Uri): Result<ImportedCustomFont> = runCatching {
        val displayName = resolveDisplayName(context, uri)
        val lower = displayName.lowercase()
        val ext = when {
            lower.endsWith(".otf") -> "otf"
            lower.endsWith(".ttf") -> "ttf"
            else -> throw IllegalArgumentException("Unsupported font format (select .ttf or .otf)")
        }

        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        // Clean previous custom font files so storage stays bounded
        dir.listFiles()?.forEach { runCatching { it.delete() } }

        val target = File(dir, "active_font.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            var headerChecked = false
            target.outputStream().use { out ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    if (!headerChecked) {
                        headerChecked = true
                        if (!validateFontHeader(buf.copyOfRange(0, read))) {
                            throw IllegalArgumentException("Invalid TTF/OTF font file")
                        }
                    }
                    total += read
                    if (total > MAX_FONT_BYTES) {
                        throw IllegalArgumentException("Font exceeds 10 MB limit")
                    }
                    out.write(buf, 0, read)
                }
            }
            if (!headerChecked || total <= 0L) {
                throw IllegalArgumentException("Font file is empty")
            }
        } ?: throw IllegalStateException("Cannot open selected font file")

        // Verify Android Typeface can actually parse the font file
        val tf = Typeface.createFromFile(target)
        if (tf == null || tf === Typeface.DEFAULT) {
            runCatching { target.delete() }
            throw IllegalArgumentException("Failed to load font typeface")
        }

        ImportedCustomFont(
            path = target.absolutePath,
            displayName = displayName
        )
    }

    fun loadFontFamily(path: String): FontFamily? {
        if (path.isBlank()) return null
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_FONT_BYTES) {
            return null
        }
        return runCatching {
            val tf = Typeface.createFromFile(file)
            FontFamily(tf)
        }.getOrNull()
    }

    fun deleteCustomFont(context: Context, path: String) {
        if (path.isNotBlank()) {
            runCatching { File(path).delete() }
        }
        val dir = File(context.filesDir, DIR_NAME)
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }
}
