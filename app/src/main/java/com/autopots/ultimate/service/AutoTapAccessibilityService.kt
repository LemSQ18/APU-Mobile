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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Non-rooted AccessibilityService that executes looped tap cycles using dispatchGesture:
 * Tap 1 -> [potDelayMs] -> Tap 2 -> [potDelayMs] -> Tap 3 (1 Loop) -> [potDelayMs] -> next loop.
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
     * Dispatches [loopCount] loops across [points].
     * Waits [potDelayMs] after every single tap (including between the end of one loop
     * and the start of the next loop).
     */
    fun performTapBatch(
        points: List<ScreenPoint>,
        loopCount: Int = 1,
        potDelayMs: Long = DEFAULT_POT_DELAY_MS,
        shouldContinue: () -> Boolean = { true },
        onTapDispatched: ((loopNumber: Int, totalLoops: Int, tapNumber: Int) -> Unit)? = null,
        onSequenceFinished: ((tapsSent: Int) -> Unit)? = null
    ) {
        if (points.isEmpty() || loopCount <= 0) {
            onSequenceFinished?.invoke(0)
            return
        }
        if (!isDispatchingSequence.compareAndSet(false, true)) return

        serviceScope.launch {
            var tapsSent = 0
            val totalSteps = loopCount * points.size
            try {
                var stepIndex = 0
                for (loopIdx in 0 until loopCount) {
                    for (pointIdx in points.indices) {
                        if (!shouldContinue()) break

                        val point = points[pointIdx]
                        onTapDispatched?.invoke(loopIdx + 1, loopCount, pointIdx + 1)
                        if (dispatchSingleTap(point.x.toFloat(), point.y.toFloat())) {
                            tapsSent++
                        }

                        stepIndex++
                        if (stepIndex < totalSteps && shouldContinue()) {
                            delayWhileActive(potDelayMs, shouldContinue)
                        }
                    }
                    if (!shouldContinue()) break
                }
            } finally {
                isDispatchingSequence.set(false)
                onSequenceFinished?.invoke(tapsSent)
            }
        }
    }

    private suspend fun delayWhileActive(durationMs: Long, shouldContinue: () -> Boolean) {
        var remaining = durationMs
        while (remaining > 0L && shouldContinue()) {
            val chunk = minOf(remaining, 50L)
            delay(chunk)
            remaining -= chunk
        }
    }

    private suspend fun dispatchSingleTap(x: Float, y: Float): Boolean {
        val tapPath = Path().apply {
            moveTo(x, y)
        }
        val stroke = GestureDescription.StrokeDescription(tapPath, 0L, TAP_STROKE_DURATION_MS)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()
        return awaitGestureDispatch(gesture)
    }

    private suspend fun awaitGestureDispatch(gesture: GestureDescription): Boolean {
        val completed = withTimeoutOrNull(GESTURE_CALLBACK_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val accepted = dispatchGesture(gesture, callback, null)
                if (!accepted && cont.isActive) {
                    cont.resume(false)
                }
            }
        }
        return completed == true
    }

    companion object {
        const val DEFAULT_POT_DELAY_MS = 1000L
        private const val TAP_STROKE_DURATION_MS = 8L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 450L

        @Volatile
        var instance: AutoTapAccessibilityService? = null
            private set
    }
}
