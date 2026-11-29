package com.autopots.ultimate.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.autopots.ultimate.R
import com.autopots.ultimate.capture.ScreenPixelMonitor
import com.autopots.ultimate.data.PrefsManager
import com.autopots.ultimate.model.RgbColor
import com.autopots.ultimate.model.ScreenPoint
import com.autopots.ultimate.ui.MainActivity
import kotlin.math.abs

/**
 * Foreground service hosting:
 * 1. The collapsible dark-mode Floating Control Panel (SYSTEM_ALERT_WINDOW).
 * 2. Four draggable screen crosshairs (1 HP Detector + 3 numbered Tap targets).
 * 3. The MediaProjection ScreenPixelMonitor loop wired to AutoTapAccessibilityService.
 */
class OverlayControlService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: PrefsManager

    private var screenWidth = 1080
    private var screenHeight = 2400

    private var pixelMonitor: ScreenPixelMonitor? = null

    // Floating control panel views
    private lateinit var panelView: View
    private lateinit var panelParams: WindowManager.LayoutParams
    private lateinit var panelBody: LinearLayout
    private lateinit var btnCollapse: Button
    private lateinit var btnMasterToggle: Button
    private lateinit var btnToggleTargets: Button
    private lateinit var cbTarget1: CheckBox
    private lateinit var cbTarget2: CheckBox
    private lateinit var cbTarget3: CheckBox
    private lateinit var viewHealthySwatch: View
    private lateinit var tvStatusSummary: TextView

    // 4 draggable crosshair views & WindowManager params
    private lateinit var hpCrosshairView: View
    private lateinit var hpParams: WindowManager.LayoutParams
    private val tapCrosshairViews = mutableListOf<View>()
    private val tapParamsList = mutableListOf<WindowManager.LayoutParams>()

    private var isCollapsed = false
    private var areTargetsVisible = true
    private var isMonitoringActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = PrefsManager(this)

        val bounds = windowManager.currentWindowMetrics.bounds
        screenWidth = bounds.width()
        screenHeight = bounds.height()

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14 (API 34) requires startForeground with FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        // BEFORE calling MediaProjectionManager.getMediaProjection().
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val mediaData = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_MEDIA_DATA, Intent::class.java)
        }

        if (pixelMonitor == null && resultCode != Int.MIN_VALUE && mediaData != null) {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, mediaData)
            if (projection != null) {
                pixelMonitor = ScreenPixelMonitor(
                    mediaProjection = projection,
                    screenWidth = screenWidth,
                    screenHeight = screenHeight,
                    screenDensityDpi = resources.displayMetrics.densityDpi,
                    onProjectionStopped = {
                        setMonitoringState(false)
                        tvStatusSummary.text = "Screen capture revoked"
                    }
                )
            }
        }

        if (!::panelView.isInitialized) {
            attachCrosshairs()
            attachFloatingPanel()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        setMonitoringState(false)
        pixelMonitor?.release()
        pixelMonitor = null

        if (::panelView.isInitialized && panelView.isAttachedToWindow) {
            windowManager.removeView(panelView)
        }
        if (::hpCrosshairView.isInitialized && hpCrosshairView.isAttachedToWindow) {
            windowManager.removeView(hpCrosshairView)
        }
        tapCrosshairViews.forEach { view ->
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
        }
        tapCrosshairViews.clear()
        tapParamsList.clear()
    }

    private fun attachFloatingPanel() {
        val inflater = LayoutInflater.from(this)
        panelView = inflater.inflate(R.layout.layout_floating_panel, null)

        panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth * 0.06f).toInt()
            y = (screenHeight * 0.14f).toInt()
        }

        val panelHeader = panelView.findViewById<View>(R.id.panelHeader)
        panelBody = panelView.findViewById(R.id.panelBody)
        btnCollapse = panelView.findViewById(R.id.btnCollapse)
        val btnClosePanel = panelView.findViewById<Button>(R.id.btnClosePanel)
        btnMasterToggle = panelView.findViewById(R.id.btnMasterToggle)
        btnToggleTargets = panelView.findViewById(R.id.btnToggleTargets)
        cbTarget1 = panelView.findViewById(R.id.cbTarget1)
        cbTarget2 = panelView.findViewById(R.id.cbTarget2)
        cbTarget3 = panelView.findViewById(R.id.cbTarget3)
        viewHealthySwatch = panelView.findViewById(R.id.viewHealthySwatch)
        tvStatusSummary = panelView.findViewById(R.id.tvStatusSummary)

        // Restore checkbox states
        cbTarget1.isChecked = prefs.isTapEnabled(1)
        cbTarget2.isChecked = prefs.isTapEnabled(2)
        cbTarget3.isChecked = prefs.isTapEnabled(3)

        cbTarget1.setOnCheckedChangeListener { _, checked -> prefs.setTapEnabled(1, checked) }
        cbTarget2.setOnCheckedChangeListener { _, checked -> prefs.setTapEnabled(2, checked) }
        cbTarget3.setOnCheckedChangeListener { _, checked -> prefs.setTapEnabled(3, checked) }

        prefs.getHealthyColor()?.let { saved ->
            viewHealthySwatch.setBackgroundColor(saved.toAndroidColor())
            tvStatusSummary.text = "Locked · ${saved.formatLabel()}"
        }

        makeDraggable(panelHeader, panelView, panelParams)

        btnCollapse.setOnClickListener {
            isCollapsed = !isCollapsed
            panelBody.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            btnCollapse.text = if (isCollapsed) "+" else "−"
        }

        btnClosePanel.setOnClickListener {
            stopSelf()
        }

        btnToggleTargets.setOnClickListener {
            toggleTargetsVisibilityAndLock()
        }

        btnMasterToggle.setOnClickListener {
            setMonitoringState(!isMonitoringActive)
        }

        windowManager.addView(panelView, panelParams)
    }

    @SuppressLint("InflateParams")
    private fun attachCrosshairs() {
        val inflater = LayoutInflater.from(this)

        // 1. HP Detector Crosshair
        hpCrosshairView = inflater.inflate(R.layout.layout_crosshair_hp, null)
        val hpSizePx = dpToPx(52)
        val defaultHp = prefs.getHpPoint(
            defaultX = (screenWidth * 0.28f).toInt(),
            defaultY = (screenHeight * 0.12f).toInt()
        )
        hpParams = createCrosshairParams(
            x = defaultHp.x - hpSizePx / 2,
            y = defaultHp.y - hpSizePx / 2
        )
        makeDraggable(hpCrosshairView, hpCrosshairView, hpParams) {
            saveCurrentCrosshairCoordinates()
        }
        windowManager.addView(hpCrosshairView, hpParams)

        // 2. Tap Crosshairs 1, 2, 3
        val tapSizePx = dpToPx(42)
        val savedTargets = prefs.getAllTapTargets(screenWidth, screenHeight)
        savedTargets.forEach { target ->
            val tapView = inflater.inflate(R.layout.layout_crosshair_tap, null)
            tapView.findViewById<TextView>(R.id.tvTapNumber).text = target.index.toString()

            val params = createCrosshairParams(
                x = target.point.x - tapSizePx / 2,
                y = target.point.y - tapSizePx / 2
            )
            makeDraggable(tapView, tapView, params) {
                saveCurrentCrosshairCoordinates()
            }

            tapCrosshairViews.add(tapView)
            tapParamsList.add(params)
            windowManager.addView(tapView, params)
        }
    }

    private fun createCrosshairParams(x: Int, y: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            this.x = x
            this.y = y
        }
    }

    /**
     * Toggles crosshair visibility. When hiding/locking targets, persists all 4 (X, Y) coordinates
     * and samples the current HP bar pixel as the 'healthy/full' RGB reference color.
     */
    private fun toggleTargetsVisibilityAndLock() {
        if (areTargetsVisible) {
            lockAndSampleHealthyColor {
                areTargetsVisible = false
                setCrosshairsVisibility(View.GONE)
                btnToggleTargets.text = "Show Targets"
            }
        } else {
            areTargetsVisible = true
            setCrosshairsVisibility(View.VISIBLE)
            btnToggleTargets.text = "Hide & Lock Targets"
            tvStatusSummary.text = "Drag markers to calibrate"
        }
    }

    private fun setCrosshairsVisibility(visibility: Int) {
        hpCrosshairView.visibility = visibility
        tapCrosshairViews.forEach { it.visibility = visibility }
    }

    private fun saveCurrentCrosshairCoordinates(): ScreenPoint {
        val hpCenter = getViewCenterPoint(hpCrosshairView, hpParams, dpToPx(52))
        prefs.saveHpPoint(hpCenter)

        tapCrosshairViews.forEachIndexed { idx, view ->
            val tapCenter = getViewCenterPoint(view, tapParamsList[idx], dpToPx(42))
            prefs.saveTapPoint(idx + 1, tapCenter)
        }
        return hpCenter
    }

    private fun lockAndSampleHealthyColor(onLocked: (RgbColor?) -> Unit) {
        val hpPoint = saveCurrentCrosshairCoordinates()
        val monitor = pixelMonitor
        if (monitor == null) {
            onLocked(null)
            return
        }

        monitor.samplePixelOnce(hpPoint) { sampled ->
            if (sampled != null) {
                prefs.saveHealthyColor(sampled)
                viewHealthySwatch.setBackgroundColor(sampled.toAndroidColor())
                tvStatusSummary.text = "Locked · ${sampled.formatLabel()}"
            }
            onLocked(sampled)
        }
    }

    private fun setMonitoringState(enable: Boolean) {
        if (!enable) {
            isMonitoringActive = false
            pixelMonitor?.stopMonitoring()
            btnMasterToggle.text = "Start"
            btnMasterToggle.backgroundTintList =
                ContextCompat.getColorStateList(this, R.color.accent_emerald)
            tvStatusSummary.text = prefs.getHealthyColor()?.let {
                "Paused · ${it.formatLabel()}"
            } ?: "Idle · Drag targets"
            return
        }

        val accessibility = AutoTapAccessibilityService.instance
        if (accessibility == null) {
            Toast.makeText(
                this,
                "Enable AutoPots Accessibility Service in Settings first.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val monitor = pixelMonitor
        if (monitor == null) {
            Toast.makeText(this, "Screen capture permission is not active.", Toast.LENGTH_SHORT).show()
            return
        }

        // Automatically lock targets & sample healthy RGB if targets are still unlocked/visible
        if (areTargetsVisible || prefs.getHealthyColor() == null) {
            lockAndSampleHealthyColor { sampled ->
                val color = sampled ?: prefs.getHealthyColor()
                if (color != null) {
                    areTargetsVisible = false
                    setCrosshairsVisibility(View.GONE)
                    btnToggleTargets.text = "Show Targets"
                    beginMonitoringLoop(monitor, color)
                }
            }
        } else {
            val savedColor = prefs.getHealthyColor() ?: return
            beginMonitoringLoop(monitor, savedColor)
        }
    }

    private fun beginMonitoringLoop(monitor: ScreenPixelMonitor, healthyColor: RgbColor) {
        val hpPoint = saveCurrentCrosshairCoordinates()
        isMonitoringActive = true
        btnMasterToggle.text = "Stop"
        btnMasterToggle.backgroundTintList =
            ContextCompat.getColorStateList(this, R.color.accent_crimson)
        tvStatusSummary.text = "Active · 150ms scan"

        monitor.startMonitoring(hpPoint, healthyColor) { liveColor, isHpDropped ->
            if (!isMonitoringActive) return@startMonitoring

            if (isHpDropped) {
                val enabledPoints = buildEnabledTapSequence()
                if (enabledPoints.isNotEmpty()) {
                    tvStatusSummary.text = "Healing · ${liveColor.formatLabel()}"
                    AutoTapAccessibilityService.instance?.performSequentialTaps(
                        points = enabledPoints,
                        delayBetweenTapsMs = AutoTapAccessibilityService.DEFAULT_TAP_DELAY_MS
                    )
                } else {
                    tvStatusSummary.text = "HP Low · No targets enabled"
                }
            } else {
                tvStatusSummary.text = "Healthy · ${liveColor.formatLabel()}"
            }
        }
    }

    private fun buildEnabledTapSequence(): List<ScreenPoint> {
        val enabled = mutableListOf<ScreenPoint>()
        if (cbTarget1.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[0], tapParamsList[0], dpToPx(42)))
        }
        if (cbTarget2.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[1], tapParamsList[1], dpToPx(42)))
        }
        if (cbTarget3.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[2], tapParamsList[2], dpToPx(42)))
        }
        return enabled
    }

    private fun getViewCenterPoint(
        view: View,
        params: WindowManager.LayoutParams,
        fallbackSizePx: Int
    ): ScreenPoint {
        val width = if (view.width > 0) view.width else fallbackSizePx
        val height = if (view.height > 0) view.height else fallbackSizePx
        return ScreenPoint(
            x = (params.x + width / 2).coerceIn(0, screenWidth - 1),
            y = (params.y + height / 2).coerceIn(0, screenHeight - 1)
        )
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun makeDraggable(
        touchTarget: View,
        rootOverlayView: View,
        params: WindowManager.LayoutParams,
        onDragEnded: (() -> Unit)? = null
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        touchTarget.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        isDragging = true
                    }
                    params.x = (initialX + dx).coerceIn(-40, screenWidth - 40)
                    params.y = (initialY + dy).coerceIn(-40, screenHeight - 40)
                    if (rootOverlayView.isAttachedToWindow) {
                        windowManager.updateViewLayout(rootOverlayView, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        onDragEnded?.invoke()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).toInt()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_MEDIA_DATA = "extra_media_data"
        private const val CHANNEL_ID = "autopots_overlay_channel"
        private const val NOTIFICATION_ID = 3001
    }
}
