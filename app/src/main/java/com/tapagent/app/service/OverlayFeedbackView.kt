package com.tapagent.app.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.tapagent.app.data.CoordinateMapper
import com.tapagent.app.data.TaughtTarget

/**
 * Non-touchable full-screen overlay that draws live visual feedback:
 * - Animated tap crosshairs when the agent clicks
 * - Glowing arrows when the agent swipes
 * - Optional persistent pins for all taught targets
 */
class OverlayFeedbackView(context: Context) : View(context) {

    private data class TapFlash(
        val normX: Int,
        val normY: Int,
        val label: String,
        val expiresAt: Long
    )

    private data class SwipeFlash(
        val sx: Int,
        val sy: Int,
        val ex: Int,
        val ey: Int,
        val expiresAt: Long
    )

    private var tapFlash: TapFlash? = null
    private var swipeFlash: SwipeFlash? = null
    private var showPins: Boolean = false
    private var pins: List<TaughtTarget> = emptyList()

    private val tapRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D3EE")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val tapFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 34, 211, 238)
        style = Paint.Style.FILL
    }

    private val swipePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#A855F7")
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
    }

    private val pinRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FACC15")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 15, 17, 23)
        style = Paint.Style.FILL
    }

    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
    }

    fun showTap(normX: Int, normY: Int, label: String, durationMs: Long = 950L) {
        tapFlash = TapFlash(normX, normY, label, System.currentTimeMillis() + durationMs)
        invalidate()
        postDelayed({
            if (tapFlash != null && System.currentTimeMillis() >= (tapFlash?.expiresAt ?: 0L)) {
                tapFlash = null
                invalidate()
            }
        }, durationMs + 50L)
    }

    fun showSwipe(sx: Int, sy: Int, ex: Int, ey: Int, durationMs: Long = 1000L) {
        swipeFlash = SwipeFlash(sx, sy, ex, ey, System.currentTimeMillis() + durationMs)
        invalidate()
        postDelayed({
            if (swipeFlash != null && System.currentTimeMillis() >= (swipeFlash?.expiresAt ?: 0L)) {
                swipeFlash = null
                invalidate()
            }
        }, durationMs + 50L)
    }

    fun setPins(visible: Boolean, targets: List<TaughtTarget>) {
        showPins = visible
        pins = targets
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        if (showPins) {
            for (t in pins) {
                val x = CoordinateMapper.toPixel(t.normX, w)
                val y = CoordinateMapper.toPixel(t.normY, h)
                canvas.drawCircle(x, y, 22f, pinRingPaint)
                canvas.drawCircle(x, y, 5f, pinRingPaint)
                drawLabel(canvas, x + 26f, y + 10f, t.name)
            }
        }

        val tf = tapFlash
        if (tf != null && now < tf.expiresAt) {
            val x = CoordinateMapper.toPixel(tf.normX, w)
            val y = CoordinateMapper.toPixel(tf.normY, h)
            canvas.drawCircle(x, y, 42f, tapFillPaint)
            canvas.drawCircle(x, y, 42f, tapRingPaint)
            canvas.drawLine(x - 54f, y, x + 54f, y, tapRingPaint)
            canvas.drawLine(x, y - 54f, x, y + 54f, tapRingPaint)
            if (tf.label.isNotBlank()) {
                drawLabel(canvas, x + 48f, y - 16f, tf.label)
            }
        }

        val sf = swipeFlash
        if (sf != null && now < sf.expiresAt) {
            val sx = CoordinateMapper.toPixel(sf.sx, w)
            val sy = CoordinateMapper.toPixel(sf.sy, h)
            val ex = CoordinateMapper.toPixel(sf.ex, w)
            val ey = CoordinateMapper.toPixel(sf.ey, h)
            canvas.drawLine(sx, sy, ex, ey, swipePaint)
            canvas.drawCircle(sx, sy, 16f, tapRingPaint)
            canvas.drawCircle(ex, ey, 24f, swipePaint)
        }
    }

    private fun drawLabel(canvas: Canvas, x: Float, y: Float, text: String) {
        val tw = labelTextPaint.measureText(text)
        val rect = RectF(x - 8f, y - labelTextPaint.textSize - 4f, x + tw + 12f, y + 10f)
        canvas.drawRoundRect(rect, 10f, 10f, labelBgPaint)
        canvas.drawText(text, x, y, labelTextPaint)
    }
}
