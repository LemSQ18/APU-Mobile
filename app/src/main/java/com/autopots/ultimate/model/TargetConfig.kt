package com.autopots.ultimate.model

import android.graphics.Color
import kotlin.math.abs

/**
 * Represents an exact pixel coordinate on the physical display.
 */
data class ScreenPoint(
    val x: Int,
    val y: Int
)

/**
 * Represents an RGB pixel color sampled from the game's HP bar.
 */
data class RgbColor(
    val r: Int,
    val g: Int,
    val b: Int
) {
    fun toAndroidColor(): Int = Color.rgb(r, g, b)

    fun formatLabel(): String = "RGB($r, $g, $b)"

    /**
     * Returns true when this live pixel color still matches the saved healthy color
     * within [channelTolerance] per RGB channel (handles subtle UI anti-aliasing).
     */
    fun matches(other: RgbColor, channelTolerance: Int = 28): Boolean {
        return abs(r - other.r) <= channelTolerance &&
            abs(g - other.g) <= channelTolerance &&
            abs(b - other.b) <= channelTolerance
    }
}

/**
 * Configuration for one of the 3 numbered tap targets (Tap 1, Tap 2, Tap 3).
 */
data class TapTarget(
    val index: Int,
    val point: ScreenPoint,
    val enabled: Boolean
)
