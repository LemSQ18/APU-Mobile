package com.autopots.ultimate.capture

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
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
 * Supports dynamic portrait <-> landscape resizing via VirtualDisplay.resize()
 * so orientation switches into landscape games never produce letterboxed black pixels.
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

    private var targetPoint: ScreenPoint = ScreenPoint(screenWidth / 2, screenHeight / 2)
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

    /**
     * Resizes the VirtualDisplay and swaps in a matching ImageReader when the device
     * rotates between portrait (launcher) and landscape (game).
     */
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
     * Samples a single pixel from the latest VirtualDisplay frame at [point],
     * retrying briefly if the VirtualDisplay has not pushed a fresh frame yet.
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
            val sampled = readSinglePixelAt(point.x, point.y)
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
                val live = readSinglePixelAt(targetPoint.x, targetPoint.y)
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

    private fun readSinglePixelAt(rawX: Int, rawY: Int): RgbColor? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: IllegalStateException) {
            null
        } ?: return null

        return try {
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
            RgbColor(r, g, b)
        } finally {
            image.close()
        }
    }

    companion object {
        const val SCAN_INTERVAL_MS = 150L
        const val CHANNEL_TOLERANCE = 28
    }
}
