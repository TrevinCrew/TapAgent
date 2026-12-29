package com.tapagent.app.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.delay

/**
 * Optional MediaProjection screen capture fallback (useful for Android 10 or
 * devices where AccessibilityService.takeScreenshot is unavailable).
 */
object ScreenCaptureManager {
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var width: Int = 0
    private var height: Int = 0

    val isActive: Boolean
        get() = mediaProjection != null && imageReader != null

    fun start(context: Context, resultCode: Int, data: Intent) {
        stop()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data) ?: return

        val metrics = context.resources.displayMetrics
        width = metrics.widthPixels
        height = metrics.heightPixels
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val display = projection.createVirtualDisplay(
            "TapAgentCapture",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            Handler(Looper.getMainLooper())
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
    }

    suspend fun captureOnce(): Bitmap? {
        val reader = imageReader ?: return null
        repeat(5) {
            val image = reader.acquireLatestImage()
            if (image != null) {
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val paddedWidth = width + rowPadding / pixelStride
                    val full = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                    full.copyPixelsFromBuffer(buffer)
                    val cropped = Bitmap.createBitmap(full, 0, 0, width, height)
                    if (cropped !== full) full.recycle()
                    return cropped
                } finally {
                    image.close()
                }
            }
            delay(80L)
        }
        return null
    }

    fun stop() {
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { mediaProjection?.stop() }
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
    }
}
