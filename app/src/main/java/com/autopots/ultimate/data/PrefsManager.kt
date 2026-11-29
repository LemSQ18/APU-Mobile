package com.autopots.ultimate.data

import android.content.Context
import com.autopots.ultimate.model.RgbColor
import com.autopots.ultimate.model.ScreenPoint
import com.autopots.ultimate.model.TapTarget

/**
 * Persists calibrated crosshair screen coordinates, individual Tap Target toggles,
 * and the sampled 'healthy/full' HP pixel RGB color in SharedPreferences.
 */
class PrefsManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveHpPoint(point: ScreenPoint) {
        prefs.edit()
            .putInt(KEY_HP_X, point.x)
            .putInt(KEY_HP_Y, point.y)
            .apply()
    }

    fun getHpPoint(defaultX: Int, defaultY: Int): ScreenPoint {
        return ScreenPoint(
            x = prefs.getInt(KEY_HP_X, defaultX),
            y = prefs.getInt(KEY_HP_Y, defaultY)
        )
    }

    fun saveHealthyColor(color: RgbColor) {
        prefs.edit()
            .putInt(KEY_HP_R, color.r)
            .putInt(KEY_HP_G, color.g)
            .putInt(KEY_HP_B, color.b)
            .putBoolean(KEY_HP_COLOR_CALIBRATED, true)
            .apply()
    }

    fun getHealthyColor(): RgbColor? {
        if (!prefs.getBoolean(KEY_HP_COLOR_CALIBRATED, false)) return null
        return RgbColor(
            r = prefs.getInt(KEY_HP_R, 34),
            g = prefs.getInt(KEY_HP_G, 197),
            b = prefs.getInt(KEY_HP_B, 94)
        )
    }

    fun clearHealthyColor() {
        prefs.edit()
            .remove(KEY_HP_R)
            .remove(KEY_HP_G)
            .remove(KEY_HP_B)
            .putBoolean(KEY_HP_COLOR_CALIBRATED, false)
            .apply()
    }

    fun saveTapPoint(index: Int, point: ScreenPoint) {
        prefs.edit()
            .putInt("${KEY_TAP_X_PREFIX}$index", point.x)
            .putInt("${KEY_TAP_Y_PREFIX}$index", point.y)
            .apply()
    }

    fun getTapPoint(index: Int, defaultX: Int, defaultY: Int): ScreenPoint {
        return ScreenPoint(
            x = prefs.getInt("${KEY_TAP_X_PREFIX}$index", defaultX),
            y = prefs.getInt("${KEY_TAP_Y_PREFIX}$index", defaultY)
        )
    }

    fun setTapEnabled(index: Int, enabled: Boolean) {
        prefs.edit()
            .putBoolean("${KEY_TAP_ENABLED_PREFIX}$index", enabled)
            .apply()
    }

    fun isTapEnabled(index: Int): Boolean {
        return prefs.getBoolean("${KEY_TAP_ENABLED_PREFIX}$index", true)
    }

    fun getAllTapTargets(screenWidth: Int, screenHeight: Int): List<TapTarget> {
        val baseY = (screenHeight * 0.28f).toInt()
        val spacing = (screenWidth * 0.10f).toInt()
        val startX = (screenWidth * 0.44f).toInt()

        return (1..3).map { index ->
            val defaultX = (startX + (index - 1) * spacing).coerceIn(60, (screenWidth - 60).coerceAtLeast(60))
            TapTarget(
                index = index,
                point = getTapPoint(index, defaultX, baseY),
                enabled = isTapEnabled(index)
            )
        }
    }

    fun saveCrosshairScale(scale: Float) {
        prefs.edit()
            .putFloat(KEY_CROSSHAIR_SCALE, scale.coerceIn(MIN_SCALE, MAX_SCALE))
            .apply()
    }

    fun getCrosshairScale(): Float {
        return prefs.getFloat(KEY_CROSSHAIR_SCALE, DEFAULT_SCALE).coerceIn(MIN_SCALE, MAX_SCALE)
    }

    fun savePotCooldownMs(cooldownMs: Long) {
        prefs.edit()
            .putLong(KEY_POT_COOLDOWN_MS, cooldownMs.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS))
            .apply()
    }

    fun getPotCooldownMs(): Long {
        return prefs.getLong(KEY_POT_COOLDOWN_MS, DEFAULT_COOLDOWN_MS)
            .coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS)
    }

    fun saveBatchLoops(loops: Int) {
        prefs.edit()
            .putInt(KEY_BATCH_LOOPS, loops.coerceIn(MIN_BATCH_LOOPS, MAX_BATCH_LOOPS))
            .apply()
    }

    fun getBatchLoops(): Int {
        return prefs.getInt(KEY_BATCH_LOOPS, DEFAULT_BATCH_LOOPS)
            .coerceIn(MIN_BATCH_LOOPS, MAX_BATCH_LOOPS)
    }

    fun setSimultaneousTapMode(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_SIMULTANEOUS_TAP_MODE, enabled)
            .apply()
    }

    fun isSimultaneousTapMode(): Boolean {
        return prefs.getBoolean(KEY_SIMULTANEOUS_TAP_MODE, true)
    }

    companion object {
        private const val PREFS_NAME = "autopots_ultimate_prefs"
        private const val KEY_HP_X = "hp_x"
        private const val KEY_HP_Y = "hp_y"
        private const val KEY_HP_R = "hp_r"
        private const val KEY_HP_G = "hp_g"
        private const val KEY_HP_B = "hp_b"
        private const val KEY_HP_COLOR_CALIBRATED = "hp_color_calibrated"
        private const val KEY_TAP_X_PREFIX = "tap_x_"
        private const val KEY_TAP_Y_PREFIX = "tap_y_"
        private const val KEY_TAP_ENABLED_PREFIX = "tap_enabled_"
        private const val KEY_CROSSHAIR_SCALE = "crosshair_scale"
        private const val KEY_POT_COOLDOWN_MS = "pot_cooldown_ms"
        private const val KEY_BATCH_LOOPS = "batch_loops"
        private const val KEY_SIMULTANEOUS_TAP_MODE = "simultaneous_tap_mode"
        const val MIN_SCALE = 0.75f
        const val MAX_SCALE = 1.80f
        const val DEFAULT_SCALE = 1.25f
        const val MIN_COOLDOWN_MS = 100L
        const val MAX_COOLDOWN_MS = 3000L
        const val DEFAULT_COOLDOWN_MS = 450L
        const val MIN_BATCH_LOOPS = 1
        const val MAX_BATCH_LOOPS = 10
        const val DEFAULT_BATCH_LOOPS = 5
    }
}
