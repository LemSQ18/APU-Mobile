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
 * Non-rooted AccessibilityService that injects fast touch bursts using dispatchGesture.
 *
 * Simultaneous mode sends all enabled taps inside a single 12ms multi-stroke GestureDescription
 * so Android only briefly touches the screen once per heal cycle instead of cancelling
 * player joystick/skill touches multiple times in a row.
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
     * Dispatches [loopCount] rapid tap bursts across [points].
     * Each loop fires either a single 8ms simultaneous multi-touch burst or fast sequential taps,
     * separated by [delayBetweenLoopsMs] so rapid potion batches finish quickly without locking skills.
     */
    fun performTapBurst(
        points: List<ScreenPoint>,
        simultaneous: Boolean = true,
        loopCount: Int = 1,
        delayBetweenTapsMs: Long = DEFAULT_TAP_DELAY_MS,
        delayBetweenLoopsMs: Long = DEFAULT_LOOP_GAP_MS,
        shouldContinue: () -> Boolean = { true },
        onSequenceFinished: ((tapsSent: Int) -> Unit)? = null
    ) {
        if (points.isEmpty() || loopCount <= 0) {
            onSequenceFinished?.invoke(0)
            return
        }
        if (!isDispatchingSequence.compareAndSet(false, true)) return

        serviceScope.launch {
            var tapsSent = 0
            try {
                for (loopIdx in 0 until loopCount) {
                    if (!shouldContinue()) break

                    if (simultaneous) {
                        tapsSent += dispatchSimultaneousBurst(points)
                    } else {
                        for (idx in points.indices) {
                            if (!shouldContinue()) break
                            val point = points[idx]
                            if (dispatchSingleTap(point.x.toFloat(), point.y.toFloat())) {
                                tapsSent++
                            }
                            if (idx < points.lastIndex) {
                                delay(delayBetweenTapsMs)
                            }
                        }
                    }

                    if (loopIdx < loopCount - 1 && shouldContinue()) {
                        delay(delayBetweenLoopsMs)
                    }
                }
            } finally {
                isDispatchingSequence.set(false)
                onSequenceFinished?.invoke(tapsSent)
            }
        }
    }

    private suspend fun dispatchSimultaneousBurst(points: List<ScreenPoint>): Int {
        val maxStrokes = GestureDescription.getMaxStrokeCount().coerceAtLeast(1)
        val targets = points.take(maxStrokes)
        if (targets.isEmpty()) return 0

        val builder = GestureDescription.Builder()
        targets.forEachIndexed { idx, point ->
            // Tiny 2px nudge only if multiple taps sit on the exact same pixel
            val offset = if (idx > 0 && targets.take(idx).any {
                    kotlin.math.abs(it.x - point.x) < 4 && kotlin.math.abs(it.y - point.y) < 4
                }
            ) idx * 2f else 0f
            val tapPath = Path().apply {
                moveTo((point.x + offset).coerceAtLeast(0f), (point.y + offset).coerceAtLeast(0f))
            }
            builder.addStroke(
                GestureDescription.StrokeDescription(tapPath, 0L, TAP_STROKE_DURATION_MS)
            )
        }

        val ok = awaitGestureDispatch(builder.build())
        return if (ok) targets.size else 0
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
        const val DEFAULT_TAP_DELAY_MS = 25L
        const val DEFAULT_LOOP_GAP_MS = 25L
        private const val TAP_STROKE_DURATION_MS = 8L
        private const val GESTURE_CALLBACK_TIMEOUT_MS = 450L

        @Volatile
        var instance: AutoTapAccessibilityService? = null
            private set
    }
}
