package app.novavpn.ui.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

enum class WallpaperImportFailure {
    TOO_LARGE,
    INVALID_IMAGE,
    IO_ERROR
}

class WallpaperImportException(
    val failure: WallpaperImportFailure,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/**
 * Private-storage catalog and OOM-safe decoder for user-selected wallpapers stored under
 * filesDir/wallpapers/user_<epochMillis>.webp (ID format: "user:<fileName>").
 */
object WallpaperCatalog {
    private const val WALLPAPERS_DIR_NAME = "wallpapers"
    const val USER_WALLPAPER_PREFIX = "user:"
    const val MAX_SAVED_WALLPAPERS = 8
    const val MAX_IMPORT_BYTES = 30L * 1024L * 1024L
    private const val MAX_WALLPAPER_LONG_SIDE_PX = 1600
    private const val WEBP_COMPRESS_QUALITY = 85
    private const val STALE_TEMP_MS = 60L * 60L * 1000L

    private val USER_WALLPAPER_FILENAME_REGEX = Regex("^user_\\d+\\.webp$")
    private val catalogLock = Any()

    fun wallpapersDir(context: Context): File =
        File(context.applicationContext.filesDir, WALLPAPERS_DIR_NAME)

    fun isValidUserWallpaperId(id: String): Boolean = sanitizeWallpaperId(id) != null

    fun listIds(context: Context): List<String> {
        val dir = wallpapersDir(context)
        if (!dir.isDirectory) return emptyList()
        pruneStaleTempFiles(dir)
        val files = dir.listFiles() ?: return emptyList()
        return files
            .asSequence()
            .filter { it.isFile && it.length() > 0L && USER_WALLPAPER_FILENAME_REGEX.matches(it.name) }
            .sortedWith(
                compareByDescending<File> { parseEpochFromFileName(it.name) }
                    .thenByDescending { it.name }
            )
            .map { "$USER_WALLPAPER_PREFIX${it.name}" }
            .toList()
    }

    fun resolveFile(context: Context, id: String): File? {
        val cleanId = sanitizeWallpaperId(id) ?: return null
        val fileName = cleanId.removePrefix(USER_WALLPAPER_PREFIX)
        val dir = wallpapersDir(context)
        val dirCanon = runCatching { dir.canonicalFile }.getOrNull() ?: return null
        val candidateCanon = runCatching { File(dirCanon, fileName).canonicalFile }.getOrNull() ?: return null
        if (candidateCanon.parentFile != dirCanon || candidateCanon.name != fileName) {
            return null
        }
        return if (candidateCanon.isFile && candidateCanon.length() > 0L) candidateCanon else null
    }

    fun resolveAssetPath(context: Context, id: String): String? =
        resolveFile(context, id)?.absolutePath

    suspend fun importFromUri(context: Context, uri: Uri): Result<String> {
        val appContext = context.applicationContext
        return withContext(Dispatchers.IO) {
            runCatching {
                val dir = wallpapersDir(appContext)
                if (!dir.exists() && !dir.mkdirs()) {
                    throw WallpaperImportException(
                        WallpaperImportFailure.IO_ERROR,
                        "Could not create wallpaper directory"
                    )
                }
                pruneStaleTempFiles(dir)

                val reportedSize = queryOpenableSize(appContext, uri)
                if (reportedSize != null && reportedSize > MAX_IMPORT_BYTES) {
                    throw WallpaperImportException(
                        WallpaperImportFailure.TOO_LARGE,
                        "Selected image exceeds 30 MB limit ($reportedSize bytes)"
                    )
                }

                val tempInput = File(dir, "import_tmp_${System.nanoTime()}.bin")
                try {
                    val copiedBytes = copyUriCapped(appContext, uri, tempInput, MAX_IMPORT_BYTES)
                    if (copiedBytes <= 0L) {
                        throw WallpaperImportException(
                            WallpaperImportFailure.INVALID_IMAGE,
                            "Selected image is empty or unreadable"
                        )
                    }

                    val exifOrientation = readExifOrientation(tempInput)
                    val decoded = decodeFileCapped(tempInput, MAX_WALLPAPER_LONG_SIDE_PX)
                        ?: throw WallpaperImportException(
                            WallpaperImportFailure.INVALID_IMAGE,
                            "Could not decode selected image"
                        )

                    var oriented: Bitmap? = null
                    var finalBitmap: Bitmap? = null
                    try {
                        oriented = applyExifOrientation(decoded, exifOrientation)
                        if (oriented !== decoded && !decoded.isRecycled) {
                            decoded.recycle()
                        }
                        finalBitmap = scaleDownToLongSide(oriented, MAX_WALLPAPER_LONG_SIDE_PX)
                        if (finalBitmap !== oriented && !oriented.isRecycled) {
                            oriented.recycle()
                        }

                        val (destFile, newId) = synchronized(catalogLock) {
                            val name = allocateUniqueFileName(dir)
                            val target = File(dir, name)
                            val tmpOut = File(dir, "$name.tmp")
                            writeWebpFile(finalBitmap, tmpOut, target)
                            trimOldWallpapersLocked(appContext, dir, keepMax = MAX_SAVED_WALLPAPERS)
                            target to "$USER_WALLPAPER_PREFIX$name"
                        }
                        if (!destFile.isFile || destFile.length() <= 0L) {
                            throw WallpaperImportException(
                                WallpaperImportFailure.IO_ERROR,
                                "Saved wallpaper file is empty"
                            )
                        }
                        newId
                    } finally {
                        if (finalBitmap != null && !finalBitmap.isRecycled) {
                            finalBitmap.recycle()
                        }
                        if (oriented != null && oriented !== finalBitmap && !oriented.isRecycled) {
                            oriented.recycle()
                        }
                        if (!decoded.isRecycled && decoded !== oriented && decoded !== finalBitmap) {
                            decoded.recycle()
                        }
                    }
                } finally {
                    runCatching { tempInput.delete() }
                }
            }
        }
    }

    fun deleteWallpaper(context: Context, id: String): Boolean {
        val cleanId = sanitizeWallpaperId(id) ?: return false
        val appContext = context.applicationContext
        val deleted = synchronized(catalogLock) {
            val file = resolveFile(appContext, cleanId)
            val removed = file?.delete() ?: false
            evictWallpaperCaches(appContext, cleanId)
            removed
        }
        return deleted
    }

    private fun allocateUniqueFileName(dir: File): String {
        var ts = System.currentTimeMillis()
        while (true) {
            val candidateName = "user_${ts}.webp"
            val candidateFile = File(dir, candidateName)
            val tmpFile = File(dir, "$candidateName.tmp")
            if (!candidateFile.exists() && !tmpFile.exists()) {
                return candidateName
            }
            ts += 1L
        }
    }

    private fun writeWebpFile(bitmap: Bitmap, tmpOut: File, target: File) {
        try {
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val compressed = FileOutputStream(tmpOut).use { fos ->
                bitmap.compress(format, WEBP_COMPRESS_QUALITY, fos)
            }
            if (!compressed || !tmpOut.isFile || tmpOut.length() <= 0L) {
                throw WallpaperImportException(
                    WallpaperImportFailure.IO_ERROR,
                    "Failed to encode WebP wallpaper"
                )
            }
            if (!tmpOut.renameTo(target)) {
                tmpOut.copyTo(target, overwrite = true)
                tmpOut.delete()
            }
        } catch (t: WallpaperImportException) {
            runCatching { tmpOut.delete() }
            throw t
        } catch (t: Throwable) {
            runCatching { tmpOut.delete() }
            throw WallpaperImportException(
                WallpaperImportFailure.IO_ERROR,
                t.message ?: "Failed to save wallpaper",
                t
            )
        }
    }

    private fun trimOldWallpapersLocked(context: Context, dir: File, keepMax: Int) {
        val files = dir.listFiles()
            ?.filter { it.isFile && USER_WALLPAPER_FILENAME_REGEX.matches(it.name) }
            ?.sortedWith(
                compareBy<File> { parseEpochFromFileName(it.name) }
                    .thenBy { it.name }
            )
            ?: return
        val excess = files.size - keepMax
        if (excess <= 0) return
        for (i in 0 until excess) {
            val victim = files[i]
            val victimId = "$USER_WALLPAPER_PREFIX${victim.name}"
            runCatching { victim.delete() }
            evictWallpaperCaches(context, victimId)
        }
    }

    private fun pruneStaleTempFiles(dir: File) {
        val cutoff = System.currentTimeMillis() - STALE_TEMP_MS
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val isTemp = file.name.startsWith("import_tmp_") || file.name.endsWith(".tmp")
            if (isTemp && file.lastModified() in 1 until cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    private fun queryOpenableSize(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (idx >= 0 && cursor.moveToFirst() && !cursor.isNull(idx)) {
                cursor.getLong(idx).takeIf { it >= 0L }
            } else {
                null
            }
        }
    }.getOrNull()

    private fun copyUriCapped(context: Context, uri: Uri, dest: File, maxBytes: Long): Long {
        val stream = try {
            context.contentResolver.openInputStream(uri)
        } catch (t: Throwable) {
            throw WallpaperImportException(
                WallpaperImportFailure.IO_ERROR,
                t.message ?: "Unable to open selected file",
                t
            )
        } ?: throw WallpaperImportException(
            WallpaperImportFailure.INVALID_IMAGE,
            "Selected image stream unavailable"
        )

        var total = 0L
        val buffer = ByteArray(16 * 1024)
        stream.use { input ->
            FileOutputStream(dest).use { output ->
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) {
                        throw WallpaperImportException(
                            WallpaperImportFailure.TOO_LARGE,
                            "Selected image exceeds 30 MB limit"
                        )
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
        return total
    }

    private fun readExifOrientation(file: File): Int = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun parseEpochFromFileName(fileName: String): Long =
        fileName.removePrefix("user_").removeSuffix(".webp").toLongOrNull() ?: 0L
}

internal fun sanitizeWallpaperId(rawId: String): String? {
    val trimmed = rawId.trim()
    if (!trimmed.startsWith(WallpaperCatalog.USER_WALLPAPER_PREFIX)) return null
    val fileName = trimmed.removePrefix(WallpaperCatalog.USER_WALLPAPER_PREFIX)
    if (fileName.isEmpty() || '/' in fileName || '\\' in fileName || ".." in fileName) {
        return null
    }
    return if (USER_WALLPAPER_FILE_PATTERN.matches(fileName)) {
        "${WallpaperCatalog.USER_WALLPAPER_PREFIX}$fileName"
    } else {
        null
    }
}

private val USER_WALLPAPER_FILE_PATTERN = Regex("^user_\\d+\\.webp$")

private const val MAX_WALLPAPER_DECODE_SIDE_PX = 1600
private const val FULL_CACHE_MAX_KB = 24 * 1024
private const val THUMB_CACHE_MAX_KB = 4 * 1024

private val wallpaperBitmapCache = object : LruCache<String, ImageBitmap>(FULL_CACHE_MAX_KB) {
    override fun sizeOf(key: String, value: ImageBitmap): Int {
        val kb = (value.width.toLong() * value.height.toLong() * 4L) / 1024L
        return kb.coerceIn(1L, FULL_CACHE_MAX_KB.toLong()).toInt()
    }
}

private val wallpaperThumbCache = object : LruCache<String, ImageBitmap>(THUMB_CACHE_MAX_KB) {
    override fun sizeOf(key: String, value: ImageBitmap): Int {
        val kb = (value.width.toLong() * value.height.toLong() * 4L) / 1024L
        return kb.coerceIn(1L, THUMB_CACHE_MAX_KB.toLong()).toInt()
    }
}

private fun fullCacheKey(id: String, maxLongSide: Int): String = "$id@$maxLongSide"

private fun evictWallpaperCaches(context: Context, id: String) {
    val prefix = "$id@"
    wallpaperBitmapCache.snapshot().keys.forEach { k ->
        if (k.startsWith(prefix)) wallpaperBitmapCache.remove(k)
    }
    wallpaperThumbCache.snapshot().keys.forEach { k ->
        if (k.startsWith(prefix)) wallpaperThumbCache.remove(k)
    }
    WallpaperPaletteCache.remove(context, id)
}

fun peekCachedWallpaper(id: String, targetWidthPx: Int, targetHeightPx: Int): ImageBitmap? {
    val cleanId = sanitizeWallpaperId(id) ?: return null
    val maxLongSide = computeTargetMaxLongSide(targetWidthPx, targetHeightPx)
    return wallpaperBitmapCache.get(fullCacheKey(cleanId, maxLongSide))
}

fun peekCachedWallpaperThumbnail(id: String, maxSizePx: Int = 240): ImageBitmap? {
    val cleanId = sanitizeWallpaperId(id) ?: return null
    val safeMax = maxSizePx.coerceIn(64, 480)
    return wallpaperThumbCache.get("$cleanId@$safeMax")
}

private fun computeTargetMaxLongSide(targetWidthPx: Int, targetHeightPx: Int): Int {
    val raw = max(targetWidthPx, targetHeightPx)
    return if (raw <= 0) 1280 else raw.coerceIn(480, MAX_WALLPAPER_DECODE_SIDE_PX)
}

suspend fun loadWallpaper(
    context: Context,
    id: String,
    targetWidthPx: Int,
    targetHeightPx: Int
): ImageBitmap? {
    val cleanId = sanitizeWallpaperId(id) ?: return null
    val maxLongSide = computeTargetMaxLongSide(targetWidthPx, targetHeightPx)
    val key = fullCacheKey(cleanId, maxLongSide)
    wallpaperBitmapCache.get(key)?.let { return it }

    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        wallpaperBitmapCache.get(key)?.let { return@withContext it }
        val file = WallpaperCatalog.resolveFile(appContext, cleanId) ?: return@withContext null
        val bitmap = decodeFileCapped(file, maxLongSide) ?: return@withContext null
        val imageBitmap = bitmap.asImageBitmap()
        wallpaperBitmapCache.put(key, imageBitmap)
        imageBitmap
    }
}

suspend fun loadWallpaperThumbnail(
    context: Context,
    id: String,
    maxSizePx: Int = 240
): ImageBitmap? {
    val cleanId = sanitizeWallpaperId(id) ?: return null
    val safeMax = maxSizePx.coerceIn(64, 480)
    val key = "$cleanId@$safeMax"
    wallpaperThumbCache.get(key)?.let { return it }

    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        wallpaperThumbCache.get(key)?.let { return@withContext it }
        val file = WallpaperCatalog.resolveFile(appContext, cleanId) ?: return@withContext null
        val bitmap = decodeFileCapped(file, safeMax) ?: return@withContext null
        val imageBitmap = bitmap.asImageBitmap()
        wallpaperThumbCache.put(key, imageBitmap)
        imageBitmap
    }
}

suspend fun loadWallpaperSamplePixels(context: Context, id: String): IntArray? {
    val cleanId = sanitizeWallpaperId(id) ?: return null
    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        val file = WallpaperCatalog.resolveFile(appContext, cleanId) ?: return@withContext null
        val decoded = decodeFileCapped(file, 128) ?: return@withContext null
        var scaled: Bitmap? = null
        try {
            scaled = Bitmap.createScaledBitmap(decoded, 64, 64, true)
            val pixels = IntArray(64 * 64)
            scaled.getPixels(pixels, 0, 64, 0, 0, 64, 64)
            pixels
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (!decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }
}

private fun decodeFileCapped(file: File, maxLongSidePx: Int): Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return null

        val sampleSize = calculateInSampleSize(outW, outH, maxLongSidePx)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return null
        val scaled = scaleDownToLongSide(decoded, maxLongSidePx)
        if (scaled !== decoded && !decoded.isRecycled) {
            decoded.recycle()
        }
        scaled
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Throwable) {
        null
    }
}

private fun scaleDownToLongSide(bitmap: Bitmap, maxLongSidePx: Int): Bitmap {
    val currentLong = max(bitmap.width, bitmap.height)
    if (currentLong <= maxLongSidePx || currentLong <= 0) {
        return bitmap
    }
    val scale = maxLongSidePx.toFloat() / currentLong.toFloat()
    val targetW = (bitmap.width * scale).toInt().coerceAtLeast(1)
    val targetH = (bitmap.height * scale).toInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
}

private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
            matrix.setRotate(180f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            matrix.setRotate(90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            matrix.setRotate(-90f)
            matrix.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        else -> return bitmap
    }
    return try {
        Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    } catch (_: OutOfMemoryError) {
        bitmap
    }
}

internal fun calculateInSampleSize(width: Int, height: Int, maxLongSidePx: Int): Int {
    if (width <= 0 || height <= 0 || maxLongSidePx <= 0) return 1
    var inSampleSize = 1
    val longSide = max(width, height)
    // Allow slight oversampling up to 1.5x target so final filtered downscale stays crisp
    val threshold = (maxLongSidePx.toLong() * 3L) / 2L
    while ((longSide.toLong() / inSampleSize.toLong()) > threshold) {
        inSampleSize *= 2
    }
    return inSampleSize
}
