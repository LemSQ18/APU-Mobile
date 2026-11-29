package com.autopots.ultimate.ui

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.autopots.ultimate.R
import com.autopots.ultimate.data.PrefsManager
import com.autopots.ultimate.databinding.ActivityMainBinding
import com.autopots.ultimate.service.AutoTapAccessibilityService
import com.autopots.ultimate.service.OverlayControlService
import java.util.Locale

/**
 * Main launcher screen that guides the user through the required non-rooted Android permissions:
 * 1. SYSTEM_ALERT_WINDOW (Floating Control Panel & Crosshairs)
 * 2. AccessibilityService (dispatchGesture multi-tap injection)
 * 3. POST_NOTIFICATIONS (API 33+ foreground service notification)
 * 4. MediaProjection (Real-time HP pixel monitoring)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: PrefsManager
    private var hasPromptedInitialPermissions = false

    private val overlayPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionStatuses()
        }

    private val accessibilitySettingsLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshPermissionStatuses()
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshPermissionStatuses()
        }

    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, OverlayControlService::class.java).apply {
                    putExtra(OverlayControlService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(OverlayControlService.EXTRA_MEDIA_DATA, result.data)
                }
                ContextCompat.startForegroundService(this, serviceIntent)
                moveTaskToBack(true)
            } else {
                Toast.makeText(
                    this,
                    "Screen capture consent is required to monitor your HP bar.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = PrefsManager(this)
        setupClickHandlers()
        setupScaleSlider()
        setupPotControls()
    }

    private fun setupScaleSlider() {
        val currentScale = prefs.getCrosshairScale()
        val initialProgress = ((currentScale - PrefsManager.MIN_SCALE) * 100f).toInt().coerceIn(0, 105)
        binding.seekMainCrosshairScale.progress = initialProgress
        binding.tvMainScaleValue.text = "${(currentScale * 100).toInt()}%"

        binding.seekMainCrosshairScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val scale = PrefsManager.MIN_SCALE + (progress / 100f)
                binding.tvMainScaleValue.text = "${(scale * 100).toInt()}%"
                if (fromUser) {
                    prefs.saveCrosshairScale(scale)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
    }

    private fun setupPotControls() {
        val currentLoops = prefs.getBatchLoops()
        binding.seekMainBatchLoops.progress = (currentLoops - PrefsManager.MIN_BATCH_LOOPS).coerceIn(0, 9)
        binding.tvMainBatchLoopsValue.text = "${currentLoops}x"
        binding.seekMainBatchLoops.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val loops = (PrefsManager.MIN_BATCH_LOOPS + progress)
                    .coerceIn(PrefsManager.MIN_BATCH_LOOPS, PrefsManager.MAX_BATCH_LOOPS)
                binding.tvMainBatchLoopsValue.text = "${loops}x"
                if (fromUser) {
                    prefs.saveBatchLoops(loops)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        val currentDelayMs = prefs.getPotCooldownMs()
        binding.seekMainPotDelay.progress =
            ((currentDelayMs - PrefsManager.MIN_COOLDOWN_MS) / 50L).toInt().coerceIn(0, 58)
        binding.tvMainPotDelayValue.text = String.format(Locale.US, "%.2fs", currentDelayMs / 1000f)

        binding.seekMainPotDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val delayMs = PrefsManager.MIN_COOLDOWN_MS + (progress * 50L)
                binding.tvMainPotDelayValue.text = String.format(Locale.US, "%.2fs", delayMs / 1000f)
                if (fromUser) {
                    prefs.savePotCooldownMs(delayMs)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })

        binding.cbMainSimultaneous.isChecked = prefs.isSimultaneousTapMode()
        binding.cbMainSimultaneous.setOnCheckedChangeListener { _, isChecked ->
            prefs.setSimultaneousTapMode(isChecked)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatuses()
        requestMissingLaunchPermissionsIfNeeded()
    }

    private fun setupClickHandlers() {
        binding.btnGrantOverlay.setOnClickListener {
            requestOverlayPermission()
        }

        binding.btnGrantAccessibility.setOnClickListener {
            accessibilitySettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnGrantNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        binding.btnLaunchOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Grant Floating Overlay permission first.", Toast.LENGTH_SHORT)
                    .show()
                requestOverlayPermission()
                return@setOnClickListener
            }

            if (!isAccessibilityServiceEnabled()) {
                Toast.makeText(
                    this,
                    "Enable AutoPots Accessibility Service first.",
                    Toast.LENGTH_SHORT
                ).show()
                accessibilitySettingsLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return@setOnClickListener
            }

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                projectionManager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                projectionManager.createScreenCaptureIntent()
            }
            mediaProjectionLauncher.launch(captureIntent)
        }
    }

    private fun requestMissingLaunchPermissionsIfNeeded() {
        if (hasPromptedInitialPermissions) return
        hasPromptedInitialPermissions = true

        // Prompt runtime notification permission automatically on API 33+ launch
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !hasNotificationPermission()
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        // If overlay permission isn't granted yet, guide user on launch
        if (!Settings.canDrawOverlays(this)) {
            requestOverlayPermission()
        }
    }

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        overlayPermissionLauncher.launch(intent)
    }

    private fun refreshPermissionStatuses() {
        val overlayGranted = Settings.canDrawOverlays(this)
        binding.tvOverlayStatus.text = if (overlayGranted) "Granted" else "Permission required"
        binding.tvOverlayStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (overlayGranted) R.color.accent_emerald else R.color.accent_amber
            )
        )
        binding.btnGrantOverlay.isEnabled = !overlayGranted

        val accessibilityEnabled = isAccessibilityServiceEnabled()
        binding.tvAccessibilityStatus.text =
            if (accessibilityEnabled) "Enabled" else "Service disabled"
        binding.tvAccessibilityStatus.setTextColor(
            ContextCompat.getColor(
                this,
                if (accessibilityEnabled) R.color.accent_emerald else R.color.accent_amber
            )
        )
        binding.btnGrantAccessibility.isEnabled = !accessibilityEnabled

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.rowNotifications.visibility = View.VISIBLE
            val notifGranted = hasNotificationPermission()
            binding.tvNotificationsStatus.text =
                if (notifGranted) "Granted" else "Permission required"
            binding.tvNotificationsStatus.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (notifGranted) R.color.accent_emerald else R.color.accent_amber
                )
            )
            binding.btnGrantNotifications.isEnabled = !notifGranted
        } else {
            binding.rowNotifications.visibility = View.GONE
        }

        binding.btnLaunchOverlay.isEnabled = overlayGranted && accessibilityEnabled
        val savedScale = prefs.getCrosshairScale()
        binding.seekMainCrosshairScale.progress =
            ((savedScale - PrefsManager.MIN_SCALE) * 100f).toInt().coerceIn(0, 105)
        binding.tvMainScaleValue.text = "${(savedScale * 100).toInt()}%"

        val savedLoops = prefs.getBatchLoops()
        binding.seekMainBatchLoops.progress = (savedLoops - PrefsManager.MIN_BATCH_LOOPS).coerceIn(0, 9)
        binding.tvMainBatchLoopsValue.text = "${savedLoops}x"

        val savedDelayMs = prefs.getPotCooldownMs()
        binding.seekMainPotDelay.progress =
            ((savedDelayMs - PrefsManager.MIN_COOLDOWN_MS) / 50L).toInt().coerceIn(0, 58)
        binding.tvMainPotDelayValue.text = String.format(Locale.US, "%.2fs", savedDelayMs / 1000f)
        binding.cbMainSimultaneous.isChecked = prefs.isSimultaneousTapMode()

        updateSavedCoordinatesSummary()
    }

    private fun updateSavedCoordinatesSummary() {
        val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
        val hp = prefs.getHpPoint(width / 4, height / 8)
        val targets = prefs.getAllTapTargets(width, height)
        val colorLabel = prefs.getHealthyColor()?.formatLabel() ?: "Not sampled"

        binding.tvSavedSummary.text = buildString {
            appendLine("HP Detector : (${hp.x}, ${hp.y}) · $colorLabel")
            targets.forEach { t ->
                val state = if (t.enabled) "ON" else "OFF"
                appendLine("Tap Target ${t.index}: (${t.point.x}, ${t.point.y}) [$state]")
            }
        }.trimEnd()
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (AutoTapAccessibilityService.instance != null) return true

        val expectedComponent = ComponentName(this, AutoTapAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentName = ComponentName.unflattenFromString(splitter.next())
            if (componentName == expectedComponent) return true
        }
        return false
    }
}
