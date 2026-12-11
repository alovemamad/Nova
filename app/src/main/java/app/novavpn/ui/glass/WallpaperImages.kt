package app.novavpn.ui.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.max

/**
 * Runtime discovery and OOM-safe decoding of bundled wallpaper photos under assets/wallpapers/.
 * Intentionally avoids any compile-time R.drawable.* references so builds succeed even when
 * the folder is empty.
 */
object WallpaperCatalog {
    private const val ASSET_FOLDER = "wallpapers"
    private val ALLOWED_EXTENSIONS = setOf("webp", "jpg", "jpeg", "png")

    @Volatile
    private var cachedEntries: List<Pair<String, String>>? = null

    fun listIds(context: Context): List<String> = discoverEntries(context).map { it.first }

    fun resolveAssetPath(context: Context, id: String): String? {
        if (id.isBlank()) return null
        return discoverEntries(context).firstOrNull { it.first == id }?.second
    }

    private fun discoverEntries(context: Context): List<Pair<String, String>> {
        cachedEntries?.let { return it }
        synchronized(this) {
            cachedEntries?.let { return it }
            val files = runCatching { context.assets.list(ASSET_FOLDER) }.getOrNull()
            if (files.isNullOrEmpty()) {
                cachedEntries = emptyList()
                return emptyList()
            }
            val map = linkedMapOf<String, String>()
            files.sorted().forEach { name ->
                val dot = name.lastIndexOf('.')
                if (dot <= 0 || dot >= name.length - 1) return@forEach
                val ext = name.substring(dot + 1).lowercase(Locale.ROOT)
                if (ext !in ALLOWED_EXTENSIONS) return@forEach
                val id = name.substring(0, dot)
                if (id.isNotBlank() && id !in map) {
                    map[id] = "$ASSET_FOLDER/$name"
                }
            }
            val list = map.entries.map { it.key to it.value }.sortedBy { it.first }
            cachedEntries = list
            return list
        }
    }
}

private const val MAX_WALLPAPER_LONG_SIDE_PX = 1600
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

fun peekCachedWallpaper(id: String, targetWidthPx: Int, targetHeightPx: Int): ImageBitmap? {
    if (id.isBlank()) return null
    val maxLongSide = computeTargetMaxLongSide(targetWidthPx, targetHeightPx)
    return wallpaperBitmapCache.get(fullCacheKey(id, maxLongSide))
}

fun peekCachedWallpaperThumbnail(id: String, maxSizePx: Int = 240): ImageBitmap? {
    if (id.isBlank()) return null
    return wallpaperThumbCache.get("$id@$maxSizePx")
}

private fun computeTargetMaxLongSide(targetWidthPx: Int, targetHeightPx: Int): Int {
    val raw = max(targetWidthPx, targetHeightPx)
    return if (raw <= 0) 1280 else raw.coerceIn(480, MAX_WALLPAPER_LONG_SIDE_PX)
}

suspend fun loadWallpaper(
    context: Context,
    id: String,
    targetWidthPx: Int,
    targetHeightPx: Int
): ImageBitmap? {
    if (id.isBlank()) return null
    val maxLongSide = computeTargetMaxLongSide(targetWidthPx, targetHeightPx)
    val key = fullCacheKey(id, maxLongSide)
    wallpaperBitmapCache.get(key)?.let { return it }

    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        wallpaperBitmapCache.get(key)?.let { return@withContext it }
        val assetPath = WallpaperCatalog.resolveAssetPath(appContext, id) ?: return@withContext null
        val bitmap = decodeAssetBitmapCapped(appContext, assetPath, maxLongSide) ?: return@withContext null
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
    if (id.isBlank()) return null
    val safeMax = maxSizePx.coerceIn(64, 480)
    val key = "$id@$safeMax"
    wallpaperThumbCache.get(key)?.let { return it }

    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        wallpaperThumbCache.get(key)?.let { return@withContext it }
        val assetPath = WallpaperCatalog.resolveAssetPath(appContext, id) ?: return@withContext null
        val bitmap = decodeAssetBitmapCapped(appContext, assetPath, safeMax) ?: return@withContext null
        val imageBitmap = bitmap.asImageBitmap()
        wallpaperThumbCache.put(key, imageBitmap)
        imageBitmap
    }
}

suspend fun loadWallpaperSamplePixels(context: Context, id: String): IntArray? {
    if (id.isBlank()) return null
    val appContext = context.applicationContext
    return withContext(Dispatchers.IO) {
        val assetPath = WallpaperCatalog.resolveAssetPath(appContext, id) ?: return@withContext null
        val decoded = decodeAssetBitmapCapped(appContext, assetPath, 128) ?: return@withContext null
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

private fun decodeAssetBitmapCapped(
    context: Context,
    assetPath: String,
    maxLongSidePx: Int
): Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        }
        val outW = bounds.outWidth
        val outH = bounds.outHeight
        if (outW <= 0 || outH <= 0) return null

        val sampleSize = calculateInSampleSize(outW, outH, maxLongSidePx)
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = context.assets.open(assetPath).use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null

        val currentLong = max(decoded.width, decoded.height)
        if (currentLong <= maxLongSidePx) {
            return decoded
        }

        val scale = maxLongSidePx.toFloat() / currentLong.toFloat()
        val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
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

private fun calculateInSampleSize(width: Int, height: Int, maxLongSidePx: Int): Int {
    var inSampleSize = 1
    var longSide = max(width, height)
    // Allow slight oversampling up to 1.5x target so final filtered downscale stays crisp
    val threshold = (maxLongSidePx * 3) / 2
    while (longSide / inSampleSize > threshold) {
        inSampleSize *= 2
    }
    return inSampleSize
}
