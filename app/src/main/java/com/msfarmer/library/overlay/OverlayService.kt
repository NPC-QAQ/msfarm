package com.msfarmer.library.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.msfarmer.library.engine.AutomationRuntime
import com.msfarmer.library.model.FarmState
import com.msfarmer.library.model.TapPointId
import com.msfarmer.library.model.TemplateId
import com.msfarmer.library.ui.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var runtime: AutomationRuntime
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var statusText: TextView? = null
    private var playPauseBtn: Button? = null
    private var bellBtn: Button? = null
    private var dimmerBtn: Button? = null

    private var oledDimmerView: View? = null
    private var isDimmerEnabled: Boolean = false

    private var calibrationContainer: View? = null
    private var activeCalibrationBitmap: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        runtime = AutomationRuntime.get(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_CALIBRATOR -> {
                ensureHudVisible()
                val slotName = intent.getStringExtra(EXTRA_TEMPLATE_ID)
                val slot = slotName?.let { runCatching { TemplateId.valueOf(it) }.getOrNull() }
                openTemplateCalibrator(slot)
            }
            ACTION_OPEN_TAP_CALIBRATOR -> {
                ensureHudVisible()
                val tapName = intent.getStringExtra(EXTRA_TAP_POINT_ID)
                val tapId = tapName?.let { runCatching { TapPointId.valueOf(it) }.getOrNull() }
                openTapPointCalibrator(tapId)
            }
            else -> {
                if (!Settings.canDrawOverlays(this)) {
                    Toast.makeText(this, "請先允許「顯示在其他應用程式上層」權限", Toast.LENGTH_SHORT).show()
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundSafely()
                ensureHudVisible()
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafely() {
        val notification = NotificationHelper.buildServiceNotification(
            context = this,
            title = "書庫自動農珠：懸浮控制列",
            text = "點擊懸浮按鈕可控制農珠、任選鈴衝刺、省電幕或即時擷取模板"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationHelper.OVERLAY_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NotificationHelper.OVERLAY_NOTIFICATION_ID, notification)
        }
    }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun ensureHudVisible() {
        if (hudView != null) return
        if (!Settings.canDrawOverlays(this)) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 18, 24, 40))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.argb(200, 255, 193, 7))
            }
        }

        // Row 1: Drag handle + live telemetry pill
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragHandle = TextView(this).apply {
            text = "⠿ "
            textSize = 14f
            setTextColor(Color.rgb(255, 193, 7))
        }

        val status = TextView(this).apply {
            text = "[IDLE] | ✓0 | 0/hr | T0"
            textSize = 11.5f
            setTextColor(Color.WHITE)
        }
        statusText = status
        headerRow.addView(dragHandle)
        headerRow.addView(status)
        container.addView(headerRow)

        // Row 2: Play/Pause, Stop, Bell Sprint
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, 0)
        }

        val playBtn = makeMiniButton("▶ 開始", Color.rgb(46, 125, 50)) {
            val snap = runtime.automationEngine.snapshot.value
            when {
                !snap.isRunning -> {
                    runtime.startAutomation().onFailure { err ->
                        Toast.makeText(this, err.message ?: "啟動失敗", Toast.LENGTH_LONG).show()
                    }
                }
                snap.isPaused -> runtime.resumeAutomation()
                else -> runtime.pauseAutomation()
            }
        }
        playPauseBtn = playBtn

        val stopBtn = makeMiniButton("■ 停", Color.rgb(183, 28, 28)) {
            runtime.stopAutomation()
        }

        val bellToggleBtn = makeMiniButton("🔔 任選鈴", Color.rgb(180, 105, 0)) {
            val active = runtime.toggleBellSprint()
            Toast.makeText(
                this,
                if (active) "任選鈴 60 分鐘衝刺已開啟！" else "任選鈴衝刺已關閉",
                Toast.LENGTH_SHORT
            ).show()
        }
        bellBtn = bellToggleBtn

        row1.addView(playBtn)
        row1.addView(stopBtn)
        row1.addView(bellToggleBtn)
        container.addView(row1)

        // Row 3: Calibrate, Tap Points, OLED Dimmer
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(5), 0, 0)
        }

        val calibrateBtn = makeMiniButton("擷取", Color.rgb(21, 101, 192)) {
            openTemplateCalibrator(null)
        }

        val tapCalBtn = makeMiniButton("點位", Color.rgb(106, 27, 154)) {
            openTapPointCalibrator(null)
        }

        val oledBtn = makeMiniButton("🌙 省電幕", Color.rgb(55, 71, 79)) {
            toggleOledDimmer()
        }
        dimmerBtn = oledBtn

        row2.addView(calibrateBtn)
        row2.addView(tapCalBtn)
        row2.addView(oledBtn)
        container.addView(row2)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(84)
        }

        attachDragListener(headerRow, params, container)
        windowManager.addView(container, params)
        hudView = container
        hudParams = params
        _isOverlayVisible.value = true

        uiScope.launch {
            runtime.automationEngine.snapshot.collect { snap ->
                val stateCode = if (snap.isRunning && snap.isPaused) "PAUSE" else snap.state.shortCode
                val rateStr = "${snap.orbsPerHour.toInt()}/hr"
                statusText?.text = "[$stateCode] | ✓${snap.completedRuns} | $rateStr | T${snap.currentTurnCount}"

                playPauseBtn?.text = when {
                    !snap.isRunning -> "▶ 開始"
                    snap.isPaused -> "▶ 繼續"
                    else -> "⏸ 暫停"
                }

                bellBtn?.text = if (snap.bellSprintActive) {
                    val totalSec = (snap.bellSprintRemainingMs / 1000L).coerceAtLeast(0L)
                    val mm = totalSec / 60L
                    val ss = totalSec % 60L
                    "🔔 %02d:%02d".format(mm, ss)
                } else {
                    "🔔 任選鈴"
                }
            }
        }
    }

    /**
     * 85% dark click-through OLED Dimmer / Privacy Veil keeping only the tiny floating pill bright.
     */
    private fun toggleOledDimmer() {
        isDimmerEnabled = !isDimmerEnabled
        if (isDimmerEnabled) {
            showOledDimmer()
            dimmerBtn?.text = "☀ 亮屏"
        } else {
            removeOledDimmer()
            dimmerBtn?.text = "🌙 省電幕"
        }
    }

    private fun showOledDimmer() {
        if (oledDimmerView != null) return
        val veil = View(this).apply {
            setBackgroundColor(Color.argb(217, 0, 0, 0)) // ~85% opacity black
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        // Re-add HUD on top of the veil so the tiny control pill stays bright and interactive
        val currentHud = hudView
        val currentHudParams = hudParams
        windowManager.addView(veil, params)
        oledDimmerView = veil
        if (currentHud != null && currentHudParams != null) {
            runCatching {
                windowManager.removeView(currentHud)
                windowManager.addView(currentHud, currentHudParams)
            }
        }
    }

    private fun removeOledDimmer() {
        oledDimmerView?.let { runCatching { windowManager.removeView(it) } }
        oledDimmerView = null
    }

    private fun openTemplateCalibrator(initialSlot: TemplateId?) {
        dismissCalibrationOverlay()
        if (runtime.automationEngine.snapshot.value.isRunning) {
            runtime.pauseAutomation("進入按鈕模板擷取")
        }

        // Temporarily hide dimmer & HUD when capturing frame
        oledDimmerView?.visibility = View.INVISIBLE
        hudView?.visibility = View.INVISIBLE
        val bitmap = runtime.screenCaptureManager.captureLatestBitmap()
        hudView?.visibility = View.VISIBLE
        oledDimmerView?.visibility = View.VISIBLE

        if (bitmap == null) {
            Toast.makeText(this, "尚未取得螢幕畫面，請先開啟「螢幕擷取權限」", Toast.LENGTH_LONG).show()
            return
        }
        activeCalibrationBitmap = bitmap

        val root = FrameLayout(this)
        val slots = TemplateId.entries
        var selectedSlot = initialSlot ?: slots.first()

        val cropView = TemplateCropOverlayView(this, bitmap) { _ -> }
        root.addView(
            cropView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(238, 18, 22, 34))
            setPadding(dp(12), dp(28), dp(12), dp(10))
        }

        val title = TextView(this).apply {
            text = "按鈕模板擷取：選擇槽位後在畫面上拖曳框選"
            textSize = 13f
            setTextColor(Color.rgb(255, 213, 79))
        }
        val hintText = TextView(this).apply {
            text = selectedSlot.hintZh
            textSize = 11f
            setTextColor(Color.LTGRAY)
        }

        val labels = slots.map {
            val tag = when {
                it.isRequiredCore -> "[核心]"
                else -> "[進階]"
            }
            "$tag ${it.labelZh}"
        }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@OverlayService, android.R.layout.simple_spinner_dropdown_item, labels)
            setSelection(slots.indexOf(selectedSlot).coerceAtLeast(0))
            setBackgroundColor(Color.WHITE)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedSlot = slots[position]
                    hintText.text = selectedSlot.hintZh
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }

        val saveBtn = makeMiniButton("儲存模板", Color.rgb(46, 125, 50)) {
            val cropped = cropView.cropSelectedBitmap()
            if (cropped == null) {
                Toast.makeText(this, "請先在按鈕上拖曳出框選範圍", Toast.LENGTH_SHORT).show()
                return@makeMiniButton
            }
            val (bmp, roi) = cropped
            runtime.templateRepository.saveTemplate(
                id = selectedSlot,
                croppedBitmap = bmp,
                roi = roi,
                sourceWidth = bitmap.width,
                sourceHeight = bitmap.height
            )
            bmp.recycle()
            runtime.logRepository.append(
                FarmState.IDLE,
                "已擷取模板 [${selectedSlot.labelZh}] ROI=(${"%.2f".format(roi.left)},${"%.2f".format(roi.top)}..${"%.2f".format(roi.right)},${"%.2f".format(roi.bottom)})"
            )
            Toast.makeText(this, "已儲存：${selectedSlot.labelZh}", Toast.LENGTH_SHORT).show()
            dismissCalibrationOverlay()
        }

        val cancelBtn = makeMiniButton("取消", Color.rgb(97, 97, 97)) {
            dismissCalibrationOverlay()
        }

        actionRow.addView(saveBtn)
        actionRow.addView(cancelBtn)

        topBar.addView(title)
        topBar.addView(spinner)
        topBar.addView(hintText)
        topBar.addView(actionRow)

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(root, params)
        calibrationContainer = root
    }

    private fun openTapPointCalibrator(initialTapId: TapPointId?) {
        dismissCalibrationOverlay()
        if (runtime.automationEngine.snapshot.value.isRunning) {
            runtime.pauseAutomation("進入點擊座標校準")
        }

        oledDimmerView?.visibility = View.INVISIBLE
        hudView?.visibility = View.INVISIBLE
        val bitmap = runtime.screenCaptureManager.captureLatestBitmap()
        hudView?.visibility = View.VISIBLE
        oledDimmerView?.visibility = View.VISIBLE
        activeCalibrationBitmap = bitmap

        val root = FrameLayout(this)
        val ids = TapPointId.entries
        var selectedId = initialTapId ?: ids.first()
        val initialPoint = runtime.currentTapPoints.value[selectedId] ?: selectedId.defaultPoint

        val tapView = TapPointOverlayView(this, bitmap, initialPoint) {}
        root.addView(
            tapView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(238, 18, 22, 34))
            setPadding(dp(12), dp(28), dp(12), dp(10))
        }

        val title = TextView(this).apply {
            text = "快速點位校準：選擇目標後點擊畫面位置"
            textSize = 13f
            setTextColor(Color.rgb(129, 212, 250))
        }

        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@OverlayService,
                android.R.layout.simple_spinner_dropdown_item,
                ids.map { it.labelZh }
            )
            setSelection(ids.indexOf(selectedId).coerceAtLeast(0))
            setBackgroundColor(Color.WHITE)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedId = ids[position]
                    val pt = runtime.currentTapPoints.value[selectedId] ?: selectedId.defaultPoint
                    tapView.setCurrentPoint(pt)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }

        val saveBtn = makeMiniButton("儲存點位", Color.rgb(46, 125, 50)) {
            val pt = tapView.getCurrentPoint()
            runtime.scope.launch {
                runtime.settingsRepository.saveTapPoint(selectedId, pt)
            }
            runtime.logRepository.append(
                FarmState.IDLE,
                "已更新點擊座標 [${selectedId.labelZh}] = (${"%.3f".format(pt.x)}, ${"%.3f".format(pt.y)})"
            )
            Toast.makeText(this, "已儲存：${selectedId.labelZh}", Toast.LENGTH_SHORT).show()
            dismissCalibrationOverlay()
        }

        val cancelBtn = makeMiniButton("取消", Color.rgb(97, 97, 97)) {
            dismissCalibrationOverlay()
        }

        actionRow.addView(saveBtn)
        actionRow.addView(cancelBtn)
        topBar.addView(title)
        topBar.addView(spinner)
        topBar.addView(actionRow)

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(root, params)
        calibrationContainer = root
    }

    private fun dismissCalibrationOverlay() {
        calibrationContainer?.let { runCatching { windowManager.removeView(it) } }
        calibrationContainer = null
        activeCalibrationBitmap?.recycle()
        activeCalibrationBitmap = null
    }

    private fun attachDragListener(handle: View, params: WindowManager.LayoutParams, root: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initX + (event.rawX - touchX).toInt()
                    params.y = initY + (event.rawY - touchY).toInt()
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun makeMiniButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 10.5f
            setTextColor(Color.WHITE)
            isAllCaps = false
            setPadding(dp(7), dp(3), dp(7), dp(3))
            minHeight = dp(30)
            minimumHeight = dp(30)
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(7).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(5)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        dismissCalibrationOverlay()
        removeOledDimmer()
        hudView?.let { runCatching { windowManager.removeView(it) } }
        hudView = null
        _isOverlayVisible.value = false
        uiScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.msfarmer.library.overlay.START"
        const val ACTION_STOP = "com.msfarmer.library.overlay.STOP"
        const val ACTION_OPEN_CALIBRATOR = "com.msfarmer.library.overlay.CALIBRATE"
        const val ACTION_OPEN_TAP_CALIBRATOR = "com.msfarmer.library.overlay.TAP_CALIBRATE"
        const val EXTRA_TEMPLATE_ID = "template_id"
        const val EXTRA_TAP_POINT_ID = "tap_point_id"

        private val _isOverlayVisible = MutableStateFlow(false)
        val isOverlayVisible: StateFlow<Boolean> = _isOverlayVisible.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, OverlayService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, OverlayService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }

        fun openCalibrator(context: Context, templateId: TemplateId? = null) {
            val intent = Intent(context, OverlayService::class.java).apply {
                action = ACTION_OPEN_CALIBRATOR
                if (templateId != null) putExtra(EXTRA_TEMPLATE_ID, templateId.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun openTapCalibrator(context: Context, tapPointId: TapPointId? = null) {
            val intent = Intent(context, OverlayService::class.java).apply {
                action = ACTION_OPEN_TAP_CALIBRATOR
                if (tapPointId != null) putExtra(EXTRA_TAP_POINT_ID, tapPointId.name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
