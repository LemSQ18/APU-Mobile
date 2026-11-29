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
 * Lightweight real-time pixel reader powered by Android's MediaProjection API.
 *
 * Reads only the single RGBA pixel beneath the HP crosshair (never captures bitmaps/PNGs),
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

    private var targetPoint: ScreenPoint = ScreenPoint(screenWidth / 4, screenHeight / 8)
    private var healthyColor: RgbColor? = null
    private var monitorListener: ((liveColor: RgbColor, isHpDropped: Boolean) -> Unit)? = null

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
     * Samples the pixel beneath [point] once (retries briefly if VirtualDisplay is warming up).
     */
    fun samplePixelOnce(point: ScreenPoint, callback: (RgbColor?) -> Unit) {
        targetPoint = point
        sampleWithRetry(point, attemptsRemaining = 6, callback = callback)
    }

    private fun sampleWithRetry(
        point: ScreenPoint,
        attemptsRemaining: Int,
        callback: (RgbColor?) -> Unit
    ) {
        captureHandler.post {
            val sampled = readSinglePixelAt(point)
            if (sampled != null || attemptsRemaining <= 1) {
                mainHandler.post { callback(sampled) }
            } else {
                captureHandler.postDelayed({
                    sampleWithRetry(point, attemptsRemaining - 1, callback)
                }, 45L)
            }
        }
    }

    fun startMonitoring(
        point: ScreenPoint,
        expectedHealthyColor: RgbColor,
        listener: (liveColor: RgbColor, isHpDropped: Boolean) -> Unit
    ) {
        targetPoint = point
        healthyColor = expectedHealthyColor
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

            val expected = healthyColor
            if (expected != null) {
                val live = readSinglePixelAt(targetPoint)
                if (live != null) {
                    val dropped = !live.matches(expected, CHANNEL_TOLERANCE)
                    mainHandler.post {
                        if (isMonitoring) {
                            monitorListener?.invoke(live, dropped)
                        }
                    }
                }
            }

            if (isMonitoring) {
                captureHandler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        }
    }

    private fun readSinglePixelAt(point: ScreenPoint): RgbColor? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return null

        return try {
            readPixelFromImage(image, point.x, point.y)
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
