package com.tapagent.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Accessibility service that performs gestures (tap, long press, swipe, back, home)
 * and captures screenshots on Android 11+ without requiring root.
 */
class TapAgentAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TapAgentAccessibilityService? = null
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set

        fun isRunning(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg.isNotBlank() && pkg != packageName && pkg != "com.android.systemui") {
            currentForegroundPackage = pkg
        }
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    suspend fun tap(x: Float, y: Float, durationMs: Long = 70L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchPath(path, durationMs.coerceIn(30L, 500L))
    }

    suspend fun longPress(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return dispatchPath(path, durationMs.coerceIn(300L, 5000L))
    }

    suspend fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 320L
    ): Boolean {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        return dispatchPath(path, durationMs.coerceIn(80L, 3000L))
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    private suspend fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val deferred = CompletableDeferred<Boolean>()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    deferred.complete(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    deferred.complete(false)
                }
            },
            null
        )
        if (!dispatched) return false
        return withTimeoutOrNull(durationMs + 2500L) { deferred.await() } ?: false
    }

    /**
     * Captures the current screen using AccessibilityService.takeScreenshot on Android 11+,
     * falling back to MediaProjection (ScreenCaptureManager) if available.
     */
    suspend fun captureScreen(): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val deferred = CompletableDeferred<Bitmap?>()
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        val bitmap = try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            val swBitmap = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap?.recycle()
                            swBitmap
                        } catch (_: Throwable) {
                            null
                        } finally {
                            buffer.close()
                        }
                        deferred.complete(bitmap)
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(null)
                    }
                }
            )
            val result = withTimeoutOrNull(4000L) { deferred.await() }
            if (result != null) return result
        }
        return ScreenCaptureManager.captureOnce()
    }

    /**
     * Extracts visible, clickable/labeled UI elements from the active window
     * with exact normalized (0..1000) center coordinates for Set-of-Mark prompting.
     */
    fun dumpScreenElements(screenWidth: Int, screenHeight: Int, maxCount: Int = 28): List<com.tapagent.app.data.UiElement> {
        if (screenWidth <= 0 || screenHeight <= 0) return emptyList()
        val root = rootInActiveWindow ?: return emptyList()
        val raw = mutableListOf<com.tapagent.app.data.UiElement>()
        val rect = android.graphics.Rect()

        fun traverse(node: android.view.accessibility.AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18 || raw.size >= maxCount * 2) return
            if (!node.isVisibleToUser) return

            node.getBoundsInScreen(rect)
            val w = rect.width()
            val h = rect.height()
            val inBounds = w in 16..(screenWidth - 4) &&
                h in 16..(screenHeight - 4) &&
                rect.centerX() in 0..screenWidth &&
                rect.centerY() in 0..screenHeight

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val resId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            val label = when {
                text.isNotBlank() -> text
                desc.isNotBlank() -> desc
                node.isClickable && resId.isNotBlank() -> resId
                else -> ""
            }.take(36)

            if (inBounds && (node.isClickable || label.isNotBlank())) {
                val nx = com.tapagent.app.data.CoordinateMapper.toNormalized(rect.centerX().toFloat(), screenWidth)
                val ny = com.tapagent.app.data.CoordinateMapper.toNormalized(rect.centerY().toFloat(), screenHeight)
                // Avoid duplicate overlapping points
                val duplicate = raw.any {
                    kotlin.math.abs(it.normX - nx) < 28 && kotlin.math.abs(it.normY - ny) < 22
                }
                if (!duplicate && (label.isNotBlank() || node.isClickable)) {
                    raw.add(
                        com.tapagent.app.data.UiElement(
                            id = raw.size + 1,
                            label = label.ifBlank { "button" },
                            normX = nx,
                            normY = ny,
                            clickable = node.isClickable
                        )
                    )
                }
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i), depth + 1)
            }
        }

        runCatching { traverse(root, 0) }
        // Prioritize clickable/labeled items and re-index 1..N
        return raw
            .sortedByDescending { (if (it.clickable) 2 else 0) + (if (it.label != "button") 1 else 0) }
            .take(maxCount)
            .mapIndexed { idx, el -> el.copy(id = idx + 1) }
    }
}
