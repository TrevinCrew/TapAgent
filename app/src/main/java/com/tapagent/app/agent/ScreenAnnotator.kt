package com.tapagent.app.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.Base64
import com.tapagent.app.data.CoordinateMapper
import com.tapagent.app.data.TaughtTarget
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Prepares screenshots for Vision LLMs: downscales to keep latency low,
 * optionally overlays a 0..1000 coordinate grid and taught target markers,
 * and encodes to base64 JPEG.
 */
object ScreenAnnotator {

    fun encodeForVision(
        source: Bitmap,
        targets: List<TaughtTarget>,
        drawGrid: Boolean,
        maxDimension: Int = 960
    ): String {
        val bytes = encodeJpegBytes(source, targets, drawGrid, maxDimension)
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun encodeJpegBytes(
        source: Bitmap,
        targets: List<TaughtTarget>,
        drawGrid: Boolean,
        maxDimension: Int = 960
    ): ByteArray {
        val scale = maxDimension.toFloat() / max(source.width, source.height).toFloat()
        val working = if (scale < 1f) {
            val w = (source.width * scale).roundToInt().coerceAtLeast(1)
            val h = (source.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(source, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        val canvas = Canvas(working)
        val w = working.width
        val h = working.height

        if (drawGrid) {
            val linePaint = Paint().apply {
                color = Color.argb(95, 34, 211, 238)
                strokeWidth = 1.5f
                style = Paint.Style.STROKE
            }
            val labelBgPaint = Paint().apply {
                color = Color.argb(150, 15, 17, 23)
                style = Paint.Style.FILL
            }
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(34, 211, 238)
                textSize = max(14f, w * 0.022f)
            }

            for (step in 100..900 step 100) {
                val x = CoordinateMapper.toPixel(step, w)
                val y = CoordinateMapper.toPixel(step, h)
                canvas.drawLine(x, 0f, x, h.toFloat(), linePaint)
                canvas.drawLine(0f, y, w.toFloat(), y, linePaint)

                val xLabel = step.toString()
                val xTw = labelPaint.measureText(xLabel)
                canvas.drawRect(x + 2f, 4f, x + xTw + 8f, labelPaint.textSize + 8f, labelBgPaint)
                canvas.drawText(xLabel, x + 4f, labelPaint.textSize + 4f, labelPaint)

                val yLabel = step.toString()
                val yTw = labelPaint.measureText(yLabel)
                canvas.drawRect(4f, y + 2f, yTw + 10f, y + labelPaint.textSize + 8f, labelBgPaint)
                canvas.drawText(yLabel, 6f, y + labelPaint.textSize + 4f, labelPaint)
            }
        }

        // Draw taught target markers so the AI can visually confirm their positions
        if (targets.isNotEmpty()) {
            val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(250, 204, 21)
                strokeWidth = 3f
                style = Paint.Style.STROKE
            }
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(180, 15, 17, 23)
                style = Paint.Style.FILL
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(250, 204, 21)
                textSize = max(15f, w * 0.024f)
            }

            for (t in targets) {
                val tx = CoordinateMapper.toPixel(t.normX, w)
                val ty = CoordinateMapper.toPixel(t.normY, h)
                canvas.drawCircle(tx, ty, 12f, ringPaint)
                val tag = t.name.take(18)
                val tw = textPaint.measureText(tag)
                val rect = RectF(tx + 14f, ty - textPaint.textSize, tx + 22f + tw, ty + 6f)
                canvas.drawRoundRect(rect, 6f, 6f, fillPaint)
                canvas.drawText(tag, tx + 18f, ty, textPaint)
            }
        }

        val out = ByteArrayOutputStream()
        working.compress(Bitmap.CompressFormat.JPEG, 78, out)
        working.recycle()
        return out.toByteArray()
    }
}
