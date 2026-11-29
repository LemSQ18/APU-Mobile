package com.autopots.ultimate.capture

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import com.autopots.ultimate.model.RgbColor
import com.autopots.ultimate.model.ScreenPoint

/**
 * Lightweight real-time dual-pixel reader powered by Android's MediaProjection API.
 *
 * Reads both HP1 (Low-HP Trigger) and HP2 (Full-HP Stop) from the same Image frame,
 * and supports dynamic portrait <-> landscape resizing via VirtualDisplay.resize().
 */
class ScreenPixelMonitor(
    private val mediaProjection: MediaProjection,
    private var screenWidth: Int,
    private var screenHeight: Int,
    private var screenDensityDpi: Int,
    private val onProjectionStopped: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("AutoPotsPixelThread", Process.THREAD_PRIORITY_BACKGROUND)
    private val captureHandler: Handler

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    @Volatile
    private var isMonitoring = false

    private var targetPoint1: ScreenPoint = ScreenPoint(screenWidth / 4, screenHeight / 8)
    private var targetPoint2: ScreenPoint = ScreenPoint(screenWidth / 3, screenHeight / 8)
    private var healthyColor1: RgbColor? = null
    private var healthyColor2: RgbColor? = null
    private var monitorListener:
        ((live1: RgbColor, isHp1Dropped: Boolean, live2: RgbColor, isHp2Full: Boolean) -> Unit)? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopMonitoring()
            mainHandler.post { onProjectionStopped() }
        }
    }

    init {
        captureThread.start()
        captureHandler = Handler(captureThread.looper)
        setupVirtualDisplay()
    }

    private fun setupVirtualDisplay() {
        mediaProjection.registerCallback(projectionCallback, captureHandler)
        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "AutoPotsScreenReader",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )
    }

    fun resize(newWidth: Int, newHeight: Int, newDensityDpi: Int) {
        if (newWidth <= 0 || newHeight <= 0) return
        if (newWidth == screenWidth && newHeight == screenHeight && newDensityDpi == screenDensityDpi) {
            return
        }

        captureHandler.post {
            screenWidth = newWidth
            screenHeight = newHeight
            screenDensityDpi = newDensityDpi

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(newWidth, newHeight, PixelFormat.RGBA_8888, 2)
            imageReader = newReader

            virtualDisplay?.resize(newWidth, newHeight, newDensityDpi)
            virtualDisplay?.surface = newReader.surface
            oldReader?.close()
        }
    }

    /**
     * Samples both HP1 and HP2 pixels from the latest VirtualDisplay frame.
     */
    fun sampleDualPixelsOnce(
        point1: ScreenPoint,
        point2: ScreenPoint,
        callback: (RgbColor?, RgbColor?) -> Unit
    ) {
        targetPoint1 = point1
        targetPoint2 = point2
        sampleDualWithRetry(point1, point2, attemptsRemaining = 6, callback = callback)
    }

    private fun sampleDualWithRetry(
        point1: ScreenPoint,
        point2: ScreenPoint,
        attemptsRemaining: Int,
        callback: (RgbColor?, RgbColor?) -> Unit
    ) {
        captureHandler.post {
            val pair = readTwoPixelsAt(point1, point2)
            if (pair != null || attemptsRemaining <= 1) {
                mainHandler.post { callback(pair?.first, pair?.second) }
            } else {
                captureHandler.postDelayed({
                    sampleDualWithRetry(point1, point2, attemptsRemaining - 1, callback)
                }, 45L)
            }
        }
    }

    fun startMonitoring(
        point1: ScreenPoint,
        expectedHealthyColor1: RgbColor,
        point2: ScreenPoint,
        expectedHealthyColor2: RgbColor,
        listener: (live1: RgbColor, isHp1Dropped: Boolean, live2: RgbColor, isHp2Full: Boolean) -> Unit
    ) {
        targetPoint1 = point1
        healthyColor1 = expectedHealthyColor1
        targetPoint2 = point2
        healthyColor2 = expectedHealthyColor2
        monitorListener = listener

        if (isMonitoring) return
        isMonitoring = true
        captureHandler.removeCallbacks(scanRunnable)
        captureHandler.post(scanRunnable)
    }

    fun stopMonitoring() {
        isMonitoring = false
        captureHandler.removeCallbacks(scanRunnable)
    }

    fun release() {
        stopMonitoring()
        try {
            mediaProjection.unregisterCallback(projectionCallback)
        } catch (_: IllegalStateException) {
        }
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection.stop()
        captureThread.quitSafely()
    }

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isMonitoring) return

            val expected1 = healthyColor1
            val expected2 = healthyColor2
            if (expected1 != null && expected2 != null) {
                val pair = readTwoPixelsAt(targetPoint1, targetPoint2)
                if (pair != null) {
                    val (live1, live2) = pair
                    val hp1Dropped = !live1.matches(expected1, CHANNEL_TOLERANCE)
                    val hp2Full = live2.matches(expected2, CHANNEL_TOLERANCE)
                    mainHandler.post {
                        if (isMonitoring) {
                            monitorListener?.invoke(live1, hp1Dropped, live2, hp2Full)
                        }
                    }
                }
            }

            if (isMonitoring) {
                captureHandler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        }
    }

    private fun readTwoPixelsAt(p1: ScreenPoint, p2: ScreenPoint): Pair<RgbColor, RgbColor>? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return null

        return try {
            val c1 = readPixelFromImage(image, p1.x, p1.y) ?: return null
            val c2 = readPixelFromImage(image, p2.x, p2.y) ?: return null
            c1 to c2
        } finally {
            image.close()
        }
    }

    private fun readPixelFromImage(image: Image, rawX: Int, rawY: Int): RgbColor? {
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride

        val clampedX = rawX.coerceIn(0, image.width - 1)
        val clampedY = rawY.coerceIn(0, image.height - 1)
        val offset = clampedY * rowStride + clampedX * pixelStride

        if (offset + 2 >= buffer.capacity()) return null

        val r = buffer.get(offset).toInt() and 0xFF
        val g = buffer.get(offset + 1).toInt() and 0xFF
        val b = buffer.get(offset + 2).toInt() and 0xFF
        return RgbColor(r, g, b)
    }

    companion object {
        const val SCAN_INTERVAL_MS = 100L
        const val CHANNEL_TOLERANCE = 28
    }
}
