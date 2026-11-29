package com.autopots.ultimate.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import com.autopots.ultimate.model.ScreenPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Non-rooted AccessibilityService that injects sequential multi-tap gestures
 * (Tap 1 -> Tap 2 -> Tap 3 with a 50ms stagger) using dispatchGesture.
 */
class AutoTapAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val isDispatchingSequence = AtomicBoolean(false)

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No window event scraping needed; gestures are triggered on demand by OverlayControlService.
    }

    override fun onInterrupt() {
        isDispatchingSequence.set(false)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) {
            instance = null
        }
        serviceScope.cancel()
    }

    /**
     * Dispatches fast single-finger taps across [points] in strict order
     * with [delayBetweenTapsMs] (default 50ms) between consecutive taps.
     */
    fun performSequentialTaps(
        points: List<ScreenPoint>,
        delayBetweenTapsMs: Long = DEFAULT_TAP_DELAY_MS,
        onSequenceFinished: ((tapsSent: Int) -> Unit)? = null
    ) {
        if (points.isEmpty()) return
        if (!isDispatchingSequence.compareAndSet(false, true)) return

        serviceScope.launch {
            var tapsSent = 0
            try {
                points.forEachIndexed { idx, point ->
                    dispatchSingleTap(point.x.toFloat(), point.y.toFloat())
                    tapsSent++
                    if (idx < points.lastIndex) {
                        delay(delayBetweenTapsMs)
                    }
                }
                // Brief settling cooldown before allowing the next 150ms scan trigger
                delay(POST_SEQUENCE_COOLDOWN_MS)
            } finally {
                isDispatchingSequence.set(false)
                onSequenceFinished?.invoke(tapsSent)
            }
        }
    }

    private fun dispatchSingleTap(x: Float, y: Float) {
        val tapPath = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(tapPath, 0L, TAP_STROKE_DURATION_MS)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        dispatchGesture(gesture, null, null)
    }

    companion object {
        const val DEFAULT_TAP_DELAY_MS = 50L
        private const val TAP_STROKE_DURATION_MS = 25L
        private const val POST_SEQUENCE_COOLDOWN_MS = 180L

        @Volatile
        var instance: AutoTapAccessibilityService? = null
            private set
    }
}
