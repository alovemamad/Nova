package app.novavpn.service

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader

data class SparklineGeometry(
    val downPoints: List<Pair<Float, Float>>,
    val upPoints: List<Pair<Float, Float>>,
    val isFlatBaseline: Boolean,
    val peakBps: Long
)

object WidgetSparkline {
    const val DEFAULT_WIDTH_PX = 480
    const val DEFAULT_HEIGHT_PX = 120
    const val MAX_SAFE_BITMAP_BYTES = 512 * 1024 // 0.5 MB RemoteViews safety cap

    fun estimateBitmapByteCount(
        widthPx: Int = DEFAULT_WIDTH_PX,
        heightPx: Int = DEFAULT_HEIGHT_PX
    ): Int = widthPx.coerceAtLeast(1) * heightPx.coerceAtLeast(1) * 4

    /**
     * Pure Kotlin point-projection helper so sparkline geometry can be unit-tested on the JVM
     * without an Android Canvas/Bitmap runtime.
     */
    fun computeGeometry(
        history: List<Pair<Long, Long>>,
        widthPx: Int = DEFAULT_WIDTH_PX,
        heightPx: Int = DEFAULT_HEIGHT_PX,
        paddingPx: Float = 8f
    ): SparklineGeometry {
        val w = widthPx.coerceAtLeast(16).toFloat()
        val h = heightPx.coerceAtLeast(16).toFloat()
        val pad = paddingPx.coerceIn(0f, minOf(w, h) * 0.25f)
        val usableW = (w - pad * 2f).coerceAtLeast(1f)
        val usableH = (h - pad * 2f).coerceAtLeast(1f)
        val baselineY = h - pad

        if (history.isEmpty()) {
            val flat = listOf(pad to baselineY, (w - pad) to baselineY)
            return SparklineGeometry(
                downPoints = flat,
                upPoints = flat,
                isFlatBaseline = true,
                peakBps = 0L
            )
        }

        val samples = history.takeLast(30)
        val peak = samples.maxOfOrNull { maxOf(it.first.coerceAtLeast(0L), it.second.coerceAtLeast(0L)) } ?: 0L
        if (peak <= 0L) {
            val flat = listOf(pad to baselineY, (w - pad) to baselineY)
            return SparklineGeometry(
                downPoints = flat,
                upPoints = flat,
                isFlatBaseline = true,
                peakBps = 0L
            )
        }

        val normalizedSamples = if (samples.size == 1) {
            listOf(samples.first(), samples.first())
        } else {
            samples
        }

        val count = normalizedSamples.size
        val downPts = ArrayList<Pair<Float, Float>>(count)
        val upPts = ArrayList<Pair<Float, Float>>(count)
        val denominator = (count - 1).coerceAtLeast(1).toFloat()

        normalizedSamples.forEachIndexed { idx, (downRaw, upRaw) ->
            val x = pad + (idx / denominator) * usableW
            val downRatio = (downRaw.coerceAtLeast(0L).toDouble() / peak.toDouble()).toFloat().coerceIn(0f, 1f)
            val upRatio = (upRaw.coerceAtLeast(0L).toDouble() / peak.toDouble()).toFloat().coerceIn(0f, 1f)
            downPts.add(x to (baselineY - downRatio * usableH))
            upPts.add(x to (baselineY - upRatio * usableH))
        }

        return SparklineGeometry(
            downPoints = downPts,
            upPoints = upPts,
            isFlatBaseline = false,
            peakBps = peak
        )
    }

    fun renderBitmap(
        history: List<Pair<Long, Long>>,
        kind: WidgetKind,
        widthPx: Int = DEFAULT_WIDTH_PX,
        heightPx: Int = DEFAULT_HEIGHT_PX
    ): Bitmap {
        val safeW = widthPx.coerceIn(64, 520)
        val safeH = heightPx.coerceIn(32, 160)
        val bitmap = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val geo = computeGeometry(history, safeW, safeH)

        val downColor = when (kind) {
            WidgetKind.NOVA -> 0xFF00E5CC.toInt()
            WidgetKind.FIREFOX -> 0xFFFF9230.toInt()
        }
        val upColor = when (kind) {
            WidgetKind.NOVA -> 0xFF60A5FA.toInt()
            WidgetKind.FIREFOX -> 0xFFFF4F87.toInt()
        }

        // Subtle baseline guide
        val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x2EFFFFFF
            strokeWidth = 2f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val baseY = safeH - 8f
        canvas.drawLine(8f, baseY, safeW - 8f, baseY, baselinePaint)

        if (geo.isFlatBaseline) {
            return bitmap
        }

        drawSeries(canvas, geo.upPoints, baseY, upColor, strokeWidth = 2.6f, fillAlphaTop = 0x36)
        drawSeries(canvas, geo.downPoints, baseY, downColor, strokeWidth = 3.2f, fillAlphaTop = 0x4D)
        return bitmap
    }

    private fun drawSeries(
        canvas: Canvas,
        points: List<Pair<Float, Float>>,
        baselineY: Float,
        lineColor: Int,
        strokeWidth: Float,
        fillAlphaTop: Int
    ) {
        if (points.size < 2) return
        val linePath = Path().apply {
            moveTo(points.first().first, points.first().second)
            for (i in 1 until points.size) {
                lineTo(points[i].first, points[i].second)
            }
        }
        val fillPath = Path(linePath).apply {
            lineTo(points.last().first, baselineY)
            lineTo(points.first().first, baselineY)
            close()
        }

        val rgb = lineColor and 0x00FFFFFF
        val topFill = (fillAlphaTop shl 24) or rgb
        val bottomFill = rgb // 0 alpha

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                0f,
                0f,
                0f,
                baselineY,
                topFill,
                bottomFill,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(fillPath, fillPaint)

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = lineColor
            this.strokeWidth = strokeWidth
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(linePath, linePaint)
    }
}
