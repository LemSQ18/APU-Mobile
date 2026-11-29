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
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.SeekBar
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
import java.util.Locale
import kotlin.math.abs

/**
 * Foreground service hosting:
 * 1. The collapsible dark-mode Floating Control Panel (SYSTEM_ALERT_WINDOW).
 * 2. Four draggable screen crosshairs (1 HP Detector + 3 numbered Tap targets).
 * 3. Dynamic portrait <-> landscape screen resizing so MediaProjection and crosshairs
 *    always stay aligned and visible on screen.
 */
class OverlayControlService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var prefs: PrefsManager

    private var screenWidth = 1080
    private var screenHeight = 2400

    private var pixelMonitor: ScreenPixelMonitor? = null

    private lateinit var panelView: View
    private lateinit var panelParams: WindowManager.LayoutParams
    private lateinit var panelBody: LinearLayout
    private lateinit var panelMainPage: LinearLayout
    private lateinit var panelSettingsPage: LinearLayout
    private lateinit var btnCollapse: Button
    private lateinit var btnQuickToggle: Button
    private lateinit var btnMasterToggle: Button
    private lateinit var btnToggleTargets: Button
    private lateinit var btnResetHp: Button
    private lateinit var btnResetTargets: Button
    private lateinit var btnSaveAll: Button
    private lateinit var btnOpenSettings: Button
    private lateinit var btnSettingsBack: Button
    private lateinit var cbTarget1: CheckBox
    private lateinit var cbTarget2: CheckBox
    private lateinit var cbTarget3: CheckBox
    private lateinit var seekCrosshairScale: SeekBar
    private lateinit var tvScaleLabel: TextView
    private lateinit var seekBatchLoops: SeekBar
    private lateinit var tvBatchLoopsLabel: TextView
    private lateinit var seekPotDelay: SeekBar
    private lateinit var tvPotDelayLabel: TextView
    private lateinit var viewHealthySwatch: View
    private lateinit var viewHealthySwatch2: View
    private lateinit var tvStatusSummary: TextView

    private lateinit var hpCrosshairView: View
    private lateinit var hpParams: WindowManager.LayoutParams
    private lateinit var hp2CrosshairView: View
    private lateinit var hp2Params: WindowManager.LayoutParams
    private val tapCrosshairViews = mutableListOf<View>()
    private val tapParamsList = mutableListOf<WindowManager.LayoutParams>()

    private var crosshairScale = PrefsManager.DEFAULT_SCALE
    private var batchLoops = PrefsManager.DEFAULT_BATCH_LOOPS
    private var potCooldownMs = PrefsManager.DEFAULT_COOLDOWN_MS
    private var isHealingCycleActive = false
    private var isBatchInProgress = false
    private var batchProgressLabel = "Healing"
    private var lastBatchFinishedMs = 0L
    private var isCollapsed = false
    private var areTargetsVisible = true
    private var isMonitoringActive = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = PrefsManager(this)
        crosshairScale = prefs.getCrosshairScale()
        batchLoops = prefs.getBatchLoops()
        potCooldownMs = prefs.getPotCooldownMs()

        val (w, h) = resolvePhysicalScreenSize()
        screenWidth = w
        screenHeight = h

        createNotificationChannel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (w, h) = resolvePhysicalScreenSize()
        if (w == screenWidth && h == screenHeight) return

        screenWidth = w
        screenHeight = h
        pixelMonitor?.resize(screenWidth, screenHeight, resources.displayMetrics.densityDpi)
        clampAllOverlaysIntoVisibleBounds()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            serviceType
        )

        val (w, h) = resolvePhysicalScreenSize()
        screenWidth = w
        screenHeight = h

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
        } else {
            pixelMonitor?.resize(screenWidth, screenHeight, resources.displayMetrics.densityDpi)
            clampAllOverlaysIntoVisibleBounds()
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        setMonitoringState(false)
        if (::hpCrosshairView.isInitialized && ::hp2CrosshairView.isInitialized && tapCrosshairViews.size == 3) {
            saveCurrentCrosshairCoordinates()
        }
        if (::panelParams.isInitialized) {
            prefs.savePanelPoint(ScreenPoint(panelParams.x, panelParams.y))
        }
        pixelMonitor?.release()
        pixelMonitor = null

        if (::panelView.isInitialized && panelView.isAttachedToWindow) {
            windowManager.removeView(panelView)
        }
        if (::hpCrosshairView.isInitialized && hpCrosshairView.isAttachedToWindow) {
            windowManager.removeView(hpCrosshairView)
        }
        if (::hp2CrosshairView.isInitialized && hp2CrosshairView.isAttachedToWindow) {
            windowManager.removeView(hp2CrosshairView)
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

        val savedPanelPos = prefs.getPanelPoint(
            defaultX = (screenWidth * 0.04f).toInt(),
            defaultY = (screenHeight * 0.20f).toInt()
        )
        val panelFallbackW = dpToPx(216)
        val panelFallbackH = dpToPx(240)

        panelParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedPanelPos.x.coerceIn(0, (screenWidth - panelFallbackW).coerceAtLeast(0))
            y = savedPanelPos.y.coerceIn(0, (screenHeight - panelFallbackH).coerceAtLeast(0))
        }

        val panelHeader = panelView.findViewById<View>(R.id.panelHeader)
        panelBody = panelView.findViewById(R.id.panelBody)
        panelMainPage = panelView.findViewById(R.id.panelMainPage)
        panelSettingsPage = panelView.findViewById(R.id.panelSettingsPage)
        btnCollapse = panelView.findViewById(R.id.btnCollapse)
        btnQuickToggle = panelView.findViewById(R.id.btnQuickToggle)
        val btnClosePanel = panelView.findViewById<Button>(R.id.btnClosePanel)
        btnMasterToggle = panelView.findViewById(R.id.btnMasterToggle)
        btnToggleTargets = panelView.findViewById(R.id.btnToggleTargets)
        btnResetHp = panelView.findViewById(R.id.btnResetHp)
        btnResetTargets = panelView.findViewById(R.id.btnResetTargets)
        btnSaveAll = panelView.findViewById(R.id.btnSaveAll)
        btnOpenSettings = panelView.findViewById(R.id.btnOpenSettings)
        btnSettingsBack = panelView.findViewById(R.id.btnSettingsBack)
        cbTarget1 = panelView.findViewById(R.id.cbTarget1)
        cbTarget2 = panelView.findViewById(R.id.cbTarget2)
        cbTarget3 = panelView.findViewById(R.id.cbTarget3)
        seekCrosshairScale = panelView.findViewById(R.id.seekCrosshairScale)
        tvScaleLabel = panelView.findViewById(R.id.tvScaleLabel)
        seekBatchLoops = panelView.findViewById(R.id.seekBatchLoops)
        tvBatchLoopsLabel = panelView.findViewById(R.id.tvBatchLoopsLabel)
        seekPotDelay = panelView.findViewById(R.id.seekPotDelay)
        tvPotDelayLabel = panelView.findViewById(R.id.tvPotDelayLabel)
        viewHealthySwatch = panelView.findViewById(R.id.viewHealthySwatch)
        viewHealthySwatch2 = panelView.findViewById(R.id.viewHealthySwatch2)
        tvStatusSummary = panelView.findViewById(R.id.tvStatusSummary)

        cbTarget1.isChecked = prefs.isTapEnabled(1)
        cbTarget2.isChecked = prefs.isTapEnabled(2)
        cbTarget3.isChecked = prefs.isTapEnabled(3)
        syncTapCrosshairOpacity()

        seekCrosshairScale.progress =
            ((crosshairScale - PrefsManager.MIN_SCALE) * 100f).toInt().coerceIn(0, 145)
        tvScaleLabel.text = "${(crosshairScale * 100).toInt()}%"
        seekCrosshairScale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val nextScale = PrefsManager.MIN_SCALE + (progress / 100f)
                tvScaleLabel.text = "${(nextScale * 100).toInt()}%"
                if (fromUser) {
                    applyCrosshairScale(nextScale)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.saveCrosshairScale(crosshairScale)
            }
        })

        seekBatchLoops.progress = (batchLoops - PrefsManager.MIN_BATCH_LOOPS).coerceIn(0, 9)
        tvBatchLoopsLabel.text = "${batchLoops}x"
        seekBatchLoops.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                batchLoops = (PrefsManager.MIN_BATCH_LOOPS + progress)
                    .coerceIn(PrefsManager.MIN_BATCH_LOOPS, PrefsManager.MAX_BATCH_LOOPS)
                tvBatchLoopsLabel.text = "${batchLoops}x"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.saveBatchLoops(batchLoops)
            }
        })

        seekPotDelay.progress =
            ((potCooldownMs - PrefsManager.MIN_COOLDOWN_MS) / 50L).toInt().coerceIn(0, 58)
        tvPotDelayLabel.text = formatDelayLabel(potCooldownMs)
        seekPotDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val nextMs = PrefsManager.MIN_COOLDOWN_MS + (progress * 50L)
                potCooldownMs = nextMs.coerceIn(PrefsManager.MIN_COOLDOWN_MS, PrefsManager.MAX_COOLDOWN_MS)
                tvPotDelayLabel.text = formatDelayLabel(potCooldownMs)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                prefs.savePotCooldownMs(potCooldownMs)
            }
        })

        cbTarget1.setOnCheckedChangeListener { _, checked ->
            prefs.setTapEnabled(1, checked)
            syncTapCrosshairOpacity()
        }
        cbTarget2.setOnCheckedChangeListener { _, checked ->
            prefs.setTapEnabled(2, checked)
            syncTapCrosshairOpacity()
        }
        cbTarget3.setOnCheckedChangeListener { _, checked ->
            prefs.setTapEnabled(3, checked)
            syncTapCrosshairOpacity()
        }

        prefs.getHealthyColor()?.let { saved1 ->
            viewHealthySwatch.setBackgroundColor(saved1.toAndroidColor())
            tvStatusSummary.text = "Locked · ${saved1.formatLabel()}"
        }
        prefs.getHealthyColor2()?.let { saved2 ->
            viewHealthySwatch2.setBackgroundColor(saved2.toAndroidColor())
        }

        makeDraggable(panelHeader, panelView, panelParams) {
            prefs.savePanelPoint(ScreenPoint(panelParams.x, panelParams.y))
        }

        btnCollapse.setOnClickListener {
            isCollapsed = !isCollapsed
            panelBody.visibility = if (isCollapsed) View.GONE else View.VISIBLE
            btnCollapse.text = if (isCollapsed) "+" else "−"
            panelView.post { clampAllOverlaysIntoVisibleBounds() }
        }

        btnOpenSettings.setOnClickListener {
            panelMainPage.visibility = View.GONE
            panelSettingsPage.visibility = View.VISIBLE
            panelView.post { clampAllOverlaysIntoVisibleBounds() }
        }

        btnSettingsBack.setOnClickListener {
            panelSettingsPage.visibility = View.GONE
            panelMainPage.visibility = View.VISIBLE
            panelView.post { clampAllOverlaysIntoVisibleBounds() }
        }

        btnClosePanel.setOnClickListener { stopSelf() }
        btnToggleTargets.setOnClickListener { toggleTargetsVisibilityAndLock() }
        btnResetHp.setOnClickListener { resetHpTarget() }
        btnResetTargets.setOnClickListener { resetTapTargets() }
        btnSaveAll.setOnClickListener { saveEverythingExplicitly() }
        btnQuickToggle.setOnClickListener { setMonitoringState(!isMonitoringActive) }
        btnMasterToggle.setOnClickListener { setMonitoringState(!isMonitoringActive) }

        windowManager.addView(panelView, panelParams)
    }

    @SuppressLint("InflateParams")
    private fun attachCrosshairs() {
        val inflater = LayoutInflater.from(this)

        val hpSizePx = currentHpSizePx()
        val defaultHp1 = prefs.getHpPoint(
            defaultX = (screenWidth * 0.20f).toInt(),
            defaultY = (screenHeight * 0.14f).toInt()
        )
        hpCrosshairView = inflater.inflate(R.layout.layout_crosshair_hp, null)
        hpCrosshairView.findViewById<TextView>(R.id.tvHpLabel)?.text = "HP1"
        hpParams = createCrosshairParams(
            widthPx = hpSizePx,
            heightPx = hpSizePx,
            x = (defaultHp1.x - hpSizePx / 2).coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0)),
            y = (defaultHp1.y - hpSizePx / 2).coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
        )
        applyHpViewVisualScale(hpCrosshairView, crosshairScale)
        makeDraggable(hpCrosshairView, hpCrosshairView, hpParams) {
            saveCurrentCrosshairCoordinates()
        }
        windowManager.addView(hpCrosshairView, hpParams)

        val defaultHp2 = prefs.getHp2Point(
            defaultX = (screenWidth * 0.29f).toInt(),
            defaultY = (screenHeight * 0.14f).toInt()
        )
        hp2CrosshairView = inflater.inflate(R.layout.layout_crosshair_hp, null)
        hp2CrosshairView.findViewById<View>(R.id.viewHpRing)
            ?.setBackgroundResource(R.drawable.bg_hp2_crosshair)
        hp2CrosshairView.findViewById<TextView>(R.id.tvHpLabel)?.apply {
            text = "HP2"
            setTextColor(ContextCompat.getColor(this@OverlayControlService, R.color.accent_amber))
        }
        hp2Params = createCrosshairParams(
            widthPx = hpSizePx,
            heightPx = hpSizePx,
            x = (defaultHp2.x - hpSizePx / 2).coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0)),
            y = (defaultHp2.y - hpSizePx / 2).coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
        )
        applyHpViewVisualScale(hp2CrosshairView, crosshairScale)
        makeDraggable(hp2CrosshairView, hp2CrosshairView, hp2Params) {
            saveCurrentCrosshairCoordinates()
        }
        windowManager.addView(hp2CrosshairView, hp2Params)

        // Default Tap 1, 2, 3 positions stay safely inside visible screen bounds
        val tapSizePx = currentTapSizePx()
        val defaultTapY = (screenHeight * 0.28f).toInt()
        val defaultTapXs = listOf(
            (screenWidth * 0.44f).toInt(),
            (screenWidth * 0.54f).toInt(),
            (screenWidth * 0.64f).toInt()
        )

        (1..3).forEach { index ->
            val savedPt = prefs.getTapPoint(index, defaultTapXs[index - 1], defaultTapY)
            val clampedX = (savedPt.x - tapSizePx / 2).coerceIn(0, (screenWidth - tapSizePx).coerceAtLeast(0))
            val clampedY = (savedPt.y - tapSizePx / 2).coerceIn(0, (screenHeight - tapSizePx).coerceAtLeast(0))

            val tapView = inflater.inflate(R.layout.layout_crosshair_tap, null)
            tapView.findViewById<TextView>(R.id.tvTapNumber).text = index.toString()
            applyTapViewVisualScale(tapView, crosshairScale)

            val params = createCrosshairParams(
                widthPx = tapSizePx,
                heightPx = tapSizePx,
                x = clampedX,
                y = clampedY
            )
            makeDraggable(tapView, tapView, params) {
                saveCurrentCrosshairCoordinates()
            }

            tapCrosshairViews.add(tapView)
            tapParamsList.add(params)
            windowManager.addView(tapView, params)
        }
    }

    private fun currentHpSizePx(): Int =
        dpToPx((BASE_HP_SIZE_DP * crosshairScale).toInt().coerceAtLeast(18))

    private fun currentTapSizePx(): Int =
        dpToPx((BASE_TAP_SIZE_DP * crosshairScale).toInt().coerceAtLeast(16))

    private fun applyHpViewVisualScale(view: View, scale: Float) {
        val ringSizePx = dpToPx((28f * scale).toInt().coerceAtLeast(10))
        val ring = view.findViewById<View>(R.id.viewHpRing)
        ring?.layoutParams = ring?.layoutParams?.apply {
            width = ringSizePx
            height = ringSizePx
        }
        val label = view.findViewById<TextView>(R.id.tvHpLabel)
        label?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (9f * scale).coerceIn(6f, 14f))
    }

    private fun applyTapViewVisualScale(view: View, scale: Float) {
        val numberView = view.findViewById<TextView>(R.id.tvTapNumber)
        numberView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, (15f * scale).coerceIn(8f, 24f))
    }

    private fun applyCrosshairScale(newScale: Float) {
        val oldHpSize = currentHpSizePx()
        val oldTapSize = currentTapSizePx()

        val hp1CenterX = hpParams.x + oldHpSize / 2
        val hp1CenterY = hpParams.y + oldHpSize / 2
        val hp2CenterX = hp2Params.x + oldHpSize / 2
        val hp2CenterY = hp2Params.y + oldHpSize / 2
        val tapCenters = tapParamsList.map { p ->
            (p.x + oldTapSize / 2) to (p.y + oldTapSize / 2)
        }

        crosshairScale = newScale.coerceIn(PrefsManager.MIN_SCALE, PrefsManager.MAX_SCALE)
        val newHpSize = currentHpSizePx()
        val newTapSize = currentTapSizePx()

        hpParams.width = newHpSize
        hpParams.height = newHpSize
        hpParams.x = (hp1CenterX - newHpSize / 2).coerceIn(0, (screenWidth - newHpSize).coerceAtLeast(0))
        hpParams.y = (hp1CenterY - newHpSize / 2).coerceIn(0, (screenHeight - newHpSize).coerceAtLeast(0))
        applyHpViewVisualScale(hpCrosshairView, crosshairScale)
        if (hpCrosshairView.isAttachedToWindow) {
            windowManager.updateViewLayout(hpCrosshairView, hpParams)
        }

        hp2Params.width = newHpSize
        hp2Params.height = newHpSize
        hp2Params.x = (hp2CenterX - newHpSize / 2).coerceIn(0, (screenWidth - newHpSize).coerceAtLeast(0))
        hp2Params.y = (hp2CenterY - newHpSize / 2).coerceIn(0, (screenHeight - newHpSize).coerceAtLeast(0))
        applyHpViewVisualScale(hp2CrosshairView, crosshairScale)
        if (hp2CrosshairView.isAttachedToWindow) {
            windowManager.updateViewLayout(hp2CrosshairView, hp2Params)
        }

        tapCrosshairViews.forEachIndexed { idx, view ->
            val (cx, cy) = tapCenters[idx]
            val p = tapParamsList[idx]
            p.width = newTapSize
            p.height = newTapSize
            p.x = (cx - newTapSize / 2).coerceIn(0, (screenWidth - newTapSize).coerceAtLeast(0))
            p.y = (cy - newTapSize / 2).coerceIn(0, (screenHeight - newTapSize).coerceAtLeast(0))
            applyTapViewVisualScale(view, crosshairScale)
            if (view.isAttachedToWindow) {
                windowManager.updateViewLayout(view, p)
            }
        }
    }

    private fun resetHpTarget() {
        val (w, h) = resolvePhysicalScreenSize()
        screenWidth = w
        screenHeight = h

        if (isMonitoringActive) {
            setMonitoringState(false)
        }

        prefs.clearHealthyColor()
        val subtleColor = ContextCompat.getColor(this, R.color.border_subtle)
        viewHealthySwatch.setBackgroundColor(subtleColor)
        viewHealthySwatch2.setBackgroundColor(subtleColor)

        val hpSizePx = currentHpSizePx()
        hpParams.x = ((screenWidth * 0.20f).toInt() - hpSizePx / 2)
            .coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0))
        hpParams.y = ((screenHeight * 0.14f).toInt() - hpSizePx / 2)
            .coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
        if (hpCrosshairView.isAttachedToWindow) {
            windowManager.updateViewLayout(hpCrosshairView, hpParams)
        }

        hp2Params.x = ((screenWidth * 0.29f).toInt() - hpSizePx / 2)
            .coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0))
        hp2Params.y = ((screenHeight * 0.14f).toInt() - hpSizePx / 2)
            .coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
        if (hp2CrosshairView.isAttachedToWindow) {
            windowManager.updateViewLayout(hp2CrosshairView, hp2Params)
        }

        areTargetsVisible = true
        setCrosshairsVisibility(View.VISIBLE)
        btnToggleTargets.text = "Lock Targets"
        saveCurrentCrosshairCoordinates()
        tvStatusSummary.text = "HP1/HP2 reset · Place"
    }

    private fun resetTapTargets() {
        val (w, h) = resolvePhysicalScreenSize()
        screenWidth = w
        screenHeight = h

        val tapSizePx = currentTapSizePx()
        val tapY = ((screenHeight * 0.30f).toInt() - tapSizePx / 2)
            .coerceIn(0, (screenHeight - tapSizePx).coerceAtLeast(0))
        val xs = listOf(0.42f, 0.53f, 0.64f)

        tapCrosshairViews.forEachIndexed { idx, view ->
            val params = tapParamsList[idx]
            params.x = ((screenWidth * xs[idx]).toInt() - tapSizePx / 2)
                .coerceIn(0, (screenWidth - tapSizePx).coerceAtLeast(0))
            params.y = tapY
            if (view.isAttachedToWindow) {
                windowManager.updateViewLayout(view, params)
            }
        }

        areTargetsVisible = true
        setCrosshairsVisibility(View.VISIBLE)
        btnToggleTargets.text = "Lock Targets"
        saveCurrentCrosshairCoordinates()
        tvStatusSummary.text = "Taps reset · Drag 1,2,3"
    }

    private fun clampAllOverlaysIntoVisibleBounds() {
        val hpSizePx = currentHpSizePx()
        val tapSizePx = currentTapSizePx()

        if (::hpCrosshairView.isInitialized && hpCrosshairView.isAttachedToWindow) {
            hpParams.x = hpParams.x.coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0))
            hpParams.y = hpParams.y.coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
            windowManager.updateViewLayout(hpCrosshairView, hpParams)
        }

        if (::hp2CrosshairView.isInitialized && hp2CrosshairView.isAttachedToWindow) {
            hp2Params.x = hp2Params.x.coerceIn(0, (screenWidth - hpSizePx).coerceAtLeast(0))
            hp2Params.y = hp2Params.y.coerceIn(0, (screenHeight - hpSizePx).coerceAtLeast(0))
            windowManager.updateViewLayout(hp2CrosshairView, hp2Params)
        }

        tapCrosshairViews.forEachIndexed { idx, view ->
            if (view.isAttachedToWindow) {
                val p = tapParamsList[idx]
                p.x = p.x.coerceIn(0, (screenWidth - tapSizePx).coerceAtLeast(0))
                p.y = p.y.coerceIn(0, (screenHeight - tapSizePx).coerceAtLeast(0))
                windowManager.updateViewLayout(view, p)
            }
        }

        if (::panelView.isInitialized && panelView.isAttachedToWindow) {
            val panelW = if (panelView.width > 0) panelView.width else dpToPx(216)
            val panelH = if (panelView.height > 0) panelView.height else dpToPx(260)
            panelParams.x = panelParams.x.coerceIn(0, (screenWidth - panelW).coerceAtLeast(0))
            panelParams.y = panelParams.y.coerceIn(0, (screenHeight - panelH).coerceAtLeast(0))
            windowManager.updateViewLayout(panelView, panelParams)
        }
    }

    private fun syncTapCrosshairOpacity() {
        if (tapCrosshairViews.size < 3) return
        tapCrosshairViews[0].alpha = if (cbTarget1.isChecked) 1.0f else 0.40f
        tapCrosshairViews[1].alpha = if (cbTarget2.isChecked) 1.0f else 0.40f
        tapCrosshairViews[2].alpha = if (cbTarget3.isChecked) 1.0f else 0.40f
    }

    private fun createCrosshairParams(
        widthPx: Int,
        heightPx: Int,
        x: Int,
        y: Int
    ): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            this.x = x
            this.y = y
        }
    }

    private fun resolvePhysicalScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun setCrosshairsVisibility(visibility: Int) {
        hpCrosshairView.visibility = visibility
        hp2CrosshairView.visibility = visibility
        tapCrosshairViews.forEach { it.visibility = visibility }
    }

    private fun saveCurrentCrosshairCoordinates(): Pair<ScreenPoint, ScreenPoint> {
        val hpSize = currentHpSizePx()
        val hp1Center = getViewCenterPoint(hpCrosshairView, hpParams, hpSize)
        val hp2Center = getViewCenterPoint(hp2CrosshairView, hp2Params, hpSize)
        prefs.saveHpPoint(hp1Center)
        prefs.saveHp2Point(hp2Center)

        val tapSize = currentTapSizePx()
        tapCrosshairViews.forEachIndexed { idx, view ->
            val tapCenter = getViewCenterPoint(view, tapParamsList[idx], tapSize)
            prefs.saveTapPoint(idx + 1, tapCenter)
        }
        return hp1Center to hp2Center
    }

    private fun saveEverythingExplicitly() {
        val hpSize = currentHpSizePx()
        val hp1Center = getViewCenterPoint(hpCrosshairView, hpParams, hpSize)
        val hp2Center = getViewCenterPoint(hp2CrosshairView, hp2Params, hpSize)
        val tapSize = currentTapSizePx()
        val tapPoints = tapCrosshairViews.mapIndexed { idx, view ->
            getViewCenterPoint(view, tapParamsList[idx], tapSize)
        }
        val tapEnabled = listOf(cbTarget1.isChecked, cbTarget2.isChecked, cbTarget3.isChecked)

        prefs.saveAllNow(
            hp1 = hp1Center,
            hp2 = hp2Center,
            taps = tapPoints,
            tapEnabled = tapEnabled,
            panelPos = ScreenPoint(panelParams.x, panelParams.y),
            scale = crosshairScale,
            batchLoops = batchLoops,
            potCooldownMs = potCooldownMs
        )
        tvStatusSummary.text = "Saved · All positions"
        Toast.makeText(this, "Saved all crosshair & menu positions.", Toast.LENGTH_SHORT).show()
    }

    private fun lockAndSampleHealthyColor(onLocked: (RgbColor?, RgbColor?) -> Unit) {
        val (w, h) = resolvePhysicalScreenSize()
        if (w != screenWidth || h != screenHeight) {
            screenWidth = w
            screenHeight = h
            pixelMonitor?.resize(screenWidth, screenHeight, resources.displayMetrics.densityDpi)
        }

        val (hp1Point, hp2Point) = saveCurrentCrosshairCoordinates()
        val monitor = pixelMonitor
        if (monitor == null) {
            onLocked(null, null)
            return
        }

        monitor.sampleDualPixelsOnce(hp1Point, hp2Point) { sampled1, sampled2 ->
            if (sampled1 != null) {
                prefs.saveHealthyColor(sampled1)
                viewHealthySwatch.setBackgroundColor(sampled1.toAndroidColor())
            }
            if (sampled2 != null) {
                prefs.saveHealthyColor2(sampled2)
                viewHealthySwatch2.setBackgroundColor(sampled2.toAndroidColor())
            }
            if (sampled1 != null && sampled2 != null) {
                tvStatusSummary.text = "Locked · HP1 & HP2"
            }
            onLocked(sampled1, sampled2)
        }
    }

    private fun toggleTargetsVisibilityAndLock() {
        if (areTargetsVisible) {
            lockAndSampleHealthyColor { _, _ ->
                areTargetsVisible = false
                setCrosshairsVisibility(View.GONE)
                btnToggleTargets.text = "Show Targets"
            }
        } else {
            areTargetsVisible = true
            clampAllOverlaysIntoVisibleBounds()
            setCrosshairsVisibility(View.VISIBLE)
            btnToggleTargets.text = "Lock Targets"
            tvStatusSummary.text = "Drag HP1, HP2 & 1-3"
        }
    }

    private fun syncToggleButtons(running: Boolean) {
        val label = if (running) "Stop" else "Start"
        val bgColor = ContextCompat.getColorStateList(
            this,
            if (running) R.color.accent_crimson else R.color.accent_emerald
        )
        val textColor = ContextCompat.getColor(
            this,
            if (running) R.color.text_primary else R.color.bg_canvas
        )

        btnMasterToggle.text = label
        btnMasterToggle.backgroundTintList = bgColor
        btnMasterToggle.setTextColor(textColor)

        btnQuickToggle.text = label
        btnQuickToggle.backgroundTintList = bgColor
        btnQuickToggle.setTextColor(textColor)
    }

    private fun setMonitoringState(enable: Boolean) {
        if (!enable) {
            isMonitoringActive = false
            isHealingCycleActive = false
            isBatchInProgress = false
            lastBatchFinishedMs = 0L
            pixelMonitor?.stopMonitoring()
            syncToggleButtons(running = false)
            tvStatusSummary.text = prefs.getHealthyColor()?.let {
                "Paused · ${it.formatLabel()}"
            } ?: "Idle · Drag targets"
            return
        }

        if (AutoTapAccessibilityService.instance == null) {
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

        if (areTargetsVisible || prefs.getHealthyColor() == null || prefs.getHealthyColor2() == null) {
            lockAndSampleHealthyColor { sampled1, sampled2 ->
                val color1 = sampled1 ?: prefs.getHealthyColor()
                val color2 = sampled2 ?: prefs.getHealthyColor2()
                if (color1 != null && color2 != null) {
                    areTargetsVisible = false
                    setCrosshairsVisibility(View.GONE)
                    btnToggleTargets.text = "Show Targets"
                    beginMonitoringLoop(monitor, color1, color2)
                }
            }
        } else {
            val saved1 = prefs.getHealthyColor() ?: return
            val saved2 = prefs.getHealthyColor2() ?: return
            beginMonitoringLoop(monitor, saved1, saved2)
        }
    }

    private fun beginMonitoringLoop(
        monitor: ScreenPixelMonitor,
        healthyColor1: RgbColor,
        healthyColor2: RgbColor
    ) {
        val (hp1Point, hp2Point) = saveCurrentCrosshairCoordinates()
        batchLoops = prefs.getBatchLoops()
        potCooldownMs = prefs.getPotCooldownMs()
        isHealingCycleActive = false
        isBatchInProgress = false
        lastBatchFinishedMs = 0L
        isMonitoringActive = true
        syncToggleButtons(running = true)
        tvStatusSummary.text = "Active · HP1/HP2 100ms"

        monitor.startMonitoring(hp1Point, healthyColor1, hp2Point, healthyColor2) { live1, isHp1Dropped, _, isHp2Full ->
            if (!isMonitoringActive) return@startMonitoring

            if (isHp2Full) {
                isHealingCycleActive = false
                if (!isBatchInProgress) {
                    lastBatchFinishedMs = 0L
                    tvStatusSummary.text = "HP2 Full · Ready"
                } else {
                    tvStatusSummary.text = "HP2 Full · Stopping"
                }
                return@startMonitoring
            }

            if (isHp1Dropped) {
                isHealingCycleActive = true
            }

            if (isHealingCycleActive) {
                val enabledPoints = buildEnabledTapSequence()
                if (enabledPoints.isNotEmpty()) {
                    if (isBatchInProgress) {
                        tvStatusSummary.text = "$batchProgressLabel · ${live1.formatLabel()}"
                        return@startMonitoring
                    }

                    val now = SystemClock.elapsedRealtime()
                    val elapsed = now - lastBatchFinishedMs
                    if (lastBatchFinishedMs == 0L || elapsed >= potCooldownMs) {
                        val tapService = AutoTapAccessibilityService.instance
                        if (tapService != null) {
                            isBatchInProgress = true
                            batchProgressLabel = "Loop 1/$batchLoops · T1"
                            tvStatusSummary.text = "$batchProgressLabel · ${live1.formatLabel()}"
                            tapService.performTapBatch(
                                points = enabledPoints,
                                loopCount = batchLoops,
                                potDelayMs = potCooldownMs,
                                shouldContinue = { isMonitoringActive && isHealingCycleActive },
                                onTapDispatched = { loopNum, totalLoops, tapNum ->
                                    batchProgressLabel = "Loop $loopNum/$totalLoops · T$tapNum"
                                    tvStatusSummary.text = "$batchProgressLabel · ${live1.formatLabel()}"
                                }
                            ) {
                                isBatchInProgress = false
                                lastBatchFinishedMs = SystemClock.elapsedRealtime()
                            }
                        }
                    } else {
                        val remainingSec = (potCooldownMs - elapsed) / 1000f
                        tvStatusSummary.text = String.format(
                            Locale.US,
                            "Wait %.2fs · %s",
                            remainingSec.coerceAtLeast(0.05f),
                            live1.formatLabel()
                        )
                    }
                } else {
                    tvStatusSummary.text = "HP Low · Enable Tap 1-3"
                }
            } else {
                lastBatchFinishedMs = 0L
                tvStatusSummary.text = "HP OK · ${live1.formatLabel()}"
            }
        }
    }

    private fun formatDelayLabel(delayMs: Long): String {
        return String.format(Locale.US, "%.2fs", delayMs / 1000f)
    }

    private fun buildEnabledTapSequence(): List<ScreenPoint> {
        val enabled = mutableListOf<ScreenPoint>()
        val tapSize = currentTapSizePx()
        if (cbTarget1.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[0], tapParamsList[0], tapSize))
        }
        if (cbTarget2.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[1], tapParamsList[1], tapSize))
        }
        if (cbTarget3.isChecked) {
            enabled.add(getViewCenterPoint(tapCrosshairViews[2], tapParamsList[2], tapSize))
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
                    val viewW = if (rootOverlayView.width > 0) rootOverlayView.width else dpToPx(46)
                    val viewH = if (rootOverlayView.height > 0) rootOverlayView.height else dpToPx(46)
                    params.x = (initialX + dx).coerceIn(0, (screenWidth - viewW).coerceAtLeast(0))
                    params.y = (initialY + dy).coerceIn(0, (screenHeight - viewH).coerceAtLeast(0))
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
        private const val BASE_HP_SIZE_DP = 56f
        private const val BASE_TAP_SIZE_DP = 48f
        private const val CHANNEL_ID = "autopots_overlay_channel"
        private const val NOTIFICATION_ID = 3001
    }
}
