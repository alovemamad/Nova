package app.novavpn.ui.glass

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.graphics.toArgb
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

const val WALLPAPER_PALETTE_ALGORITHM_VERSION = 1

@Immutable
data class WallpaperPalette(
    val accent: Color,
    val secondary: Color,
    val avgLuminance: Float,
    val brightLuminance: Float,
    val darkLuminance: Float,
    val avgColor: Color,
    val colorfulness: Float
)

/**
 * Analytical luminance/palette metadata for procedural [app.novavpn.domain.model.GlassWallpaper]
 * presets (M4). Guarantees BLACK reports pure-dark luminance so text/icons stay crisp and light.
 */
fun proceduralWallpaperPalette(
    wallpaper: app.novavpn.domain.model.GlassWallpaper,
    isDark: Boolean
): WallpaperPalette {
    val stops = wallpaperStops(wallpaper = wallpaper, isDark = isDark)
    val avgR = stops.map { it.red }.average().toFloat()
    val avgG = stops.map { it.green }.average().toFloat()
    val avgB = stops.map { it.blue }.average().toFloat()
    val lums = stops.map { wcagRelativeLuminance(it.red, it.green, it.blue) }
    val avgLum = lums.average().toFloat().coerceIn(0f, 1f)
    return WallpaperPalette(
        accent = Color.Unspecified,
        secondary = Color.Unspecified,
        avgLuminance = if (wallpaper == app.novavpn.domain.model.GlassWallpaper.BLACK && isDark) 0f else avgLum,
        brightLuminance = (lums.maxOrNull() ?: avgLum).coerceIn(0f, 1f),
        darkLuminance = (lums.minOrNull() ?: avgLum).coerceIn(0f, 1f),
        avgColor = Color(avgR, avgG, avgB, 1f),
        colorfulness = 0f
    )
}

/**
 * Pure Kotlin palette & luminance extraction for wallpaper thumbnails/samples.
 * Accepts ARGB pixels (e.g. from a 64x64 scaled sample) with zero android.graphics calls
 * so unit tests can exercise it directly on the JVM.
 */
fun computeWallpaperPalette(pixels: IntArray): WallpaperPalette {
    if (pixels.isEmpty()) {
        return WallpaperPalette(
            accent = Color.Unspecified,
            secondary = Color.Unspecified,
            avgLuminance = 0.5f,
            brightLuminance = 0.5f,
            darkLuminance = 0.5f,
            avgColor = Color(0xFF808080),
            colorfulness = 0f
        )
    }

    val luminances = FloatArray(pixels.size)
    var opaqueCount = 0

    var rSum = 0.0
    var gSum = 0.0
    var bSum = 0.0
    var lumSum = 0.0
    var satSum = 0.0

    val bucketScores = DoubleArray(36)
    val bucketR = DoubleArray(36)
    val bucketG = DoubleArray(36)
    val bucketB = DoubleArray(36)
    val bucketWeightSum = DoubleArray(36)

    for (argb in pixels) {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 128) continue

        val r = ((argb ushr 16) and 0xFF) / 255f
        val g = ((argb ushr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f

        val lum = wcagRelativeLuminance(r, g, b)
        luminances[opaqueCount++] = lum
        lumSum += lum
        rSum += r
        gSum += g
        bSum += b

        val (h, s, v) = rgbToHsv(r, g, b)
        if (v >= 0.08f) {
            satSum += s
        }

        val weight = when {
            v < 0.15f || s < 0.12f -> 0.001f
            v > 0.97f && s < 0.25f -> 0.001f
            else -> s.pow(1.5f) * (1f - abs(v - 0.60f) * 0.25f).coerceAtLeast(0.5f)
        }

        val bucket = ((h / 10f).toInt()).coerceIn(0, 35)
        val w = weight.toDouble()
        bucketScores[bucket] += w
        bucketWeightSum[bucket] += w
        bucketR[bucket] += r * w
        bucketG[bucket] += g * w
        bucketB[bucket] += b * w
    }

    if (opaqueCount == 0) {
        return WallpaperPalette(
            accent = Color.Unspecified,
            secondary = Color.Unspecified,
            avgLuminance = 0.5f,
            brightLuminance = 0.5f,
            darkLuminance = 0.5f,
            avgColor = Color(0xFF808080),
            colorfulness = 0f
        )
    }

    val validLuminances = luminances.copyOf(opaqueCount)
    validLuminances.sort()
    val darkIdx = ((opaqueCount - 1) * 10 / 100).coerceIn(0, opaqueCount - 1)
    val brightIdx = ((opaqueCount - 1) * 90 / 100).coerceIn(0, opaqueCount - 1)

    val avgLuminance = (lumSum / opaqueCount).toFloat().coerceIn(0f, 1f)
    val darkLuminance = validLuminances[darkIdx].coerceIn(0f, 1f)
    val brightLuminance = validLuminances[brightIdx].coerceIn(0f, 1f)
    val avgColor = Color(
        red = (rSum / opaqueCount).toFloat().coerceIn(0f, 1f),
        green = (gSum / opaqueCount).toFloat().coerceIn(0f, 1f),
        blue = (bSum / opaqueCount).toFloat().coerceIn(0f, 1f),
        alpha = 1f
    )
    val colorfulness = (satSum / opaqueCount).toFloat().coerceIn(0f, 1f)

    if (colorfulness < 0.10f) {
        return WallpaperPalette(
            accent = Color.Unspecified,
            secondary = Color.Unspecified,
            avgLuminance = avgLuminance,
            brightLuminance = brightLuminance,
            darkLuminance = darkLuminance,
            avgColor = avgColor,
            colorfulness = colorfulness
        )
    }

    var bestBucket = -1
    var bestScore = -1.0
    for (i in 0 until 36) {
        if (bucketScores[i] > bestScore) {
            bestScore = bucketScores[i]
            bestBucket = i
        }
    }

    if (bestBucket < 0 || bestScore <= 0.01) {
        return WallpaperPalette(
            accent = Color.Unspecified,
            secondary = Color.Unspecified,
            avgLuminance = avgLuminance,
            brightLuminance = brightLuminance,
            darkLuminance = darkLuminance,
            avgColor = avgColor,
            colorfulness = colorfulness
        )
    }

    val accent = bucketAverageColor(bucketR[bestBucket], bucketG[bestBucket], bucketB[bestBucket], bucketWeightSum[bestBucket])
    val (accentHue, accentSat, accentVal) = rgbToHsv(accent.red, accent.green, accent.blue)

    var secondBucket = -1
    var secondScore = 0.05 // Require real chromatic signal before accepting another bucket
    for (i in 0 until 36) {
        if (i == bestBucket || bucketWeightSum[i] <= 0.0) continue
        val candidate = bucketAverageColor(bucketR[i], bucketG[i], bucketB[i], bucketWeightSum[i])
        val (candHue, candSat, candVal) = rgbToHsv(candidate.red, candidate.green, candidate.blue)
        if (candSat >= 0.12f && candVal >= 0.15f &&
            hueDistanceDeg(candHue, accentHue) >= 40f &&
            bucketScores[i] > secondScore
        ) {
            secondScore = bucketScores[i]
            secondBucket = i
        }
    }

    val secondary = if (secondBucket >= 0) {
        bucketAverageColor(
            bucketR[secondBucket],
            bucketG[secondBucket],
            bucketB[secondBucket],
            bucketWeightSum[secondBucket]
        )
    } else {
        val shiftedHue = (accentHue + 30f) % 360f
        val shiftedVal = if (accentVal > 0.65f) {
            (accentVal - 0.14f).coerceAtLeast(0.35f)
        } else {
            (accentVal + 0.14f).coerceAtMost(0.95f)
        }
        hsvToColor(shiftedHue, accentSat.coerceAtLeast(0.30f), shiftedVal)
    }

    return WallpaperPalette(
        accent = accent,
        secondary = secondary,
        avgLuminance = avgLuminance,
        brightLuminance = brightLuminance,
        darkLuminance = darkLuminance,
        avgColor = avgColor,
        colorfulness = colorfulness
    )
}

private fun bucketAverageColor(rSum: Double, gSum: Double, bSum: Double, weightSum: Double): Color {
    if (weightSum <= 0.0) return Color(0xFF808080)
    return Color(
        red = (rSum / weightSum).toFloat().coerceIn(0f, 1f),
        green = (gSum / weightSum).toFloat().coerceIn(0f, 1f),
        blue = (bSum / weightSum).toFloat().coerceIn(0f, 1f),
        alpha = 1f
    )
}

internal fun wcagRelativeLuminance(r: Float, g: Float, b: Float): Float {
    val lr = linearizeSrgbChannel(r)
    val lg = linearizeSrgbChannel(g)
    val lb = linearizeSrgbChannel(b)
    return (0.2126f * lr + 0.7152f * lg + 0.0722f * lb).coerceIn(0f, 1f)
}

internal fun linearizeSrgbChannel(c: Float): Float {
    val clamped = c.coerceIn(0f, 1f)
    return if (clamped <= 0.04045f) {
        clamped / 12.92f
    } else {
        ((clamped + 0.055f) / 1.055f).pow(2.4f)
    }
}

internal fun delinearizeSrgbChannel(lin: Float): Float {
    val clamped = lin.coerceIn(0f, 1f)
    return if (clamped <= 0.0031308f) {
        clamped * 12.92f
    } else {
        1.055f * clamped.pow(1f / 2.4f) - 0.055f
    }
}

internal fun hueDistanceDeg(a: Float, b: Float): Float {
    val diff = abs(a - b) % 360f
    return if (diff > 180f) 360f - diff else diff
}

internal fun rgbToHsv(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
    val maxC = max(r, max(g, b))
    val minC = min(r, min(g, b))
    val delta = maxC - minC

    val h = when {
        delta <= 1e-6f -> 0f
        maxC == r -> 60f * (((g - b) / delta) % 6f)
        maxC == g -> 60f * (((b - r) / delta) + 2f)
        else -> 60f * (((r - g) / delta) + 4f)
    }.let { if (it < 0f) it + 360f else it }

    val s = if (maxC <= 1e-6f) 0f else delta / maxC
    return Triple(h, s, maxC)
}

internal fun hsvToColor(h: Float, s: Float, v: Float, alpha: Float = 1f): Color {
    val hue = ((h % 360f) + 360f) % 360f
    val sat = s.coerceIn(0f, 1f)
    val value = v.coerceIn(0f, 1f)

    val c = value * sat
    val x = c * (1f - abs((hue / 60f) % 2f - 1f))
    val m = value - c

    val (rp, gp, bp) = when {
        hue < 60f -> Triple(c, x, 0f)
        hue < 120f -> Triple(x, c, 0f)
        hue < 180f -> Triple(0f, c, x)
        hue < 240f -> Triple(0f, x, c)
        hue < 300f -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(
        red = (rp + m).coerceIn(0f, 1f),
        green = (gp + m).coerceIn(0f, 1f),
        blue = (bp + m).coerceIn(0f, 1f),
        alpha = alpha.coerceIn(0f, 1f)
    )
}

/**
 * Persists extracted WallpaperPalette values by (id + algorithmVersion) so restarts
 * immediately recover exact synced theme colors on frame 1 without re-decoding the asset.
 */
object WallpaperPaletteCache {
    private const val PREFS_NAME = "nova_wallpaper_palette_cache"
    private val memory = ConcurrentHashMap<String, WallpaperPalette>()

    private fun cacheKey(id: String): String = "${id}_v$WALLPAPER_PALETTE_ALGORITHM_VERSION"

    fun peekMemory(id: String): WallpaperPalette? {
        if (id.isBlank()) return null
        return memory[cacheKey(id)]
    }

    fun getOrLoadPersisted(context: Context, id: String): WallpaperPalette? {
        if (id.isBlank()) return null
        val key = cacheKey(id)
        memory[key]?.let { return it }

        val raw = runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, null)
        }.getOrNull() ?: return null

        val parsed = decode(raw) ?: return null
        memory[key] = parsed
        return parsed
    }

    fun put(context: Context, id: String, palette: WallpaperPalette) {
        if (id.isBlank()) return
        val key = cacheKey(id)
        memory[key] = palette
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(key, encode(palette))
                .apply()
        }
    }

    fun remove(context: Context, id: String) {
        if (id.isBlank()) return
        val key = cacheKey(id)
        memory.remove(key)
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(key)
                .apply()
        }
    }

    private fun encode(palette: WallpaperPalette): String {
        val accentStr = if (palette.accent.isSpecified) palette.accent.toArgb().toString() else "none"
        val secondaryStr = if (palette.secondary.isSpecified) palette.secondary.toArgb().toString() else "none"
        return listOf(
            accentStr,
            secondaryStr,
            palette.avgLuminance.toString(),
            palette.brightLuminance.toString(),
            palette.darkLuminance.toString(),
            palette.avgColor.toArgb().toString(),
            palette.colorfulness.toString()
        ).joinToString("|")
    }

    private fun decode(raw: String): WallpaperPalette? {
        val parts = raw.split("|")
        if (parts.size != 7) return null
        return runCatching {
            val accent = if (parts[0] == "none") Color.Unspecified else Color(parts[0].toInt())
            val secondary = if (parts[1] == "none") Color.Unspecified else Color(parts[1].toInt())
            WallpaperPalette(
                accent = accent,
                secondary = secondary,
                avgLuminance = parts[2].toFloat().coerceIn(0f, 1f),
                brightLuminance = parts[3].toFloat().coerceIn(0f, 1f),
                darkLuminance = parts[4].toFloat().coerceIn(0f, 1f),
                avgColor = Color(parts[5].toInt()),
                colorfulness = parts[6].toFloat().coerceIn(0f, 1f)
            )
        }.getOrNull()
    }
}
