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
import com.msfarmer.library.model.EngineSnapshot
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
import kotlin.math.abs

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var runtime: AutomationRuntime
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var hudView: View? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var expandedContainer: View? = null
    private var foldedTab: View? = null
    private var foldedChevron: TextView? = null
    private var foldedDotDrawable: GradientDrawable? = null
    private var foldedTabBg: GradientDrawable? = null
    private var statusText: TextView? = null
    private var playPauseBtn: Button? = null

    private var isFolded: Boolean = false
    private var dockedRight: Boolean = true
    private var hasCustomFoldedY: Boolean = false
    private var foldedY: Int = 0
    private var expandedX: Int = 0
    private var expandedY: Int = 0
    private var wasActivelyRunning: Boolean = false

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
            text = "點擊懸浮按鈕可控制農珠或即時擷取模板"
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

        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(640)
        expandedX = dp(10)
        expandedY = dp(84)
        foldedY = (screenH * FOLDED_SAFE_TOP_FRACTION).toInt().coerceAtLeast(dp(12))
        hasCustomFoldedY = false
        dockedRight = true
        isFolded = false

        val rootContainer = FrameLayout(this)

        // Expanded Mode: compact single-row control bar + manual fold button
        val expanded = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 18, 24, 40))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.argb(200, 255, 193, 7))
            }
        }

        val row = LinearLayout(this).apply {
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
            textSize = 11f
            setTextColor(Color.WHITE)
            setPadding(0, 0, dp(6), 0)
        }
        statusText = status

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

        val calibrateBtn = makeMiniButton("擷取", Color.rgb(21, 101, 192)) {
            openTemplateCalibrator(null)
        }

        val foldBtn = makeMiniButton("▾", Color.rgb(69, 90, 100)) {
            setFolded(true)
        }.apply {
            (layoutParams as? LinearLayout.LayoutParams)?.marginEnd = 0
        }

        row.addView(dragHandle)
        row.addView(status)
        row.addView(playBtn)
        row.addView(stopBtn)
        row.addView(calibrateBtn)
        row.addView(foldBtn)
        expanded.addView(row)

        // Folded Mode: tiny semi-transparent edge-docked tab (~26dp x 42dp) with zero ticking text
        val tabBg = GradientDrawable().apply {
            setColor(Color.argb(200, 18, 24, 40))
            setStroke(dp(1), Color.argb(180, 255, 193, 7))
        }
        foldedTabBg = tabBg

        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(158, 158, 158))
        }
        foldedDotDrawable = dotDrawable

        val dotView = View(this).apply {
            background = dotDrawable
            layoutParams = LinearLayout.LayoutParams(dp(6), dp(6)).apply {
                marginEnd = dp(3)
            }
        }

        val chevron = TextView(this).apply {
            text = "◀"
            textSize = 11f
            setTextColor(Color.WHITE)
        }
        foldedChevron = chevron

        val folded = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            alpha = 0.65f
            minimumWidth = dp(26)
            minimumHeight = dp(42)
            setPadding(dp(5), dp(6), dp(5), dp(6))
            background = tabBg
            visibility = View.GONE
            addView(dotView)
            addView(chevron)
        }

        expandedContainer = expanded
        foldedTab = folded
        updateFoldedTabAppearance()

        rootContainer.addView(expanded)
        rootContainer.addView(folded)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = expandedX
            y = expandedY
        }

        attachExpandedDragListener(dragHandle, params, rootContainer)
        attachExpandedDragListener(status, params, rootContainer)
        attachFoldedTabTouchListener(folded, params, rootContainer)

        windowManager.addView(rootContainer, params)
        hudView = rootContainer
        hudParams = params
        _isOverlayVisible.value = true

        val initialSnap = runtime.automationEngine.snapshot.value
        wasActivelyRunning = initialSnap.isRunning && !initialSnap.isPaused
        refreshExpandedControls(initialSnap)
        updateFoldedStatusDot(initialSnap)
        if (wasActivelyRunning) {
            setFolded(true)
        }

        uiScope.launch {
            runtime.automationEngine.snapshot.collect { snap ->
                val isActivelyRunning = snap.isRunning && !snap.isPaused
                updateFoldedStatusDot(snap)

                // Smart auto-fold when automation starts/resumes; auto-unfold on pause/stop
                if (isActivelyRunning && !wasActivelyRunning) {
                    setFolded(true)
                } else if (!isActivelyRunning && wasActivelyRunning) {
                    setFolded(false)
                }
                wasActivelyRunning = isActivelyRunning

                // Avoid mutating hidden expanded text while folded (zero pixel churn)
                if (!isFolded) {
                    refreshExpandedControls(snap)
                }
            }
        }
    }

    private fun refreshExpandedControls(snap: EngineSnapshot) {
        val stateCode = if (snap.isRunning && snap.isPaused) "PAUSE" else snap.state.shortCode
        val rateStr = "${snap.orbsPerHour.toInt()}/hr"
        statusText?.text = "[$stateCode] | ✓${snap.completedRuns} | $rateStr | T${snap.currentTurnCount}"

        playPauseBtn?.text = when {
            !snap.isRunning -> "▶ 開始"
            snap.isPaused -> "▶ 繼續"
            else -> "⏸ 暫停"
        }
    }

    private fun updateFoldedStatusDot(snap: EngineSnapshot) {
        val dotColor = when {
            snap.isRunning && !snap.isPaused -> Color.rgb(76, 175, 80) // green = running
            snap.isRunning && snap.isPaused -> Color.rgb(255, 179, 0)  // amber = paused
            else -> Color.rgb(158, 158, 158)                           // gray = idle/stopped
        }
        foldedDotDrawable?.setColor(dotColor)
    }

    private fun updateFoldedTabAppearance() {
        foldedChevron?.text = if (dockedRight) "◀" else "▶"
        val r = dp(12).toFloat()
        foldedTabBg?.cornerRadii = if (dockedRight) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }
    }

    private fun setFolded(fold: Boolean) {
        val root = hudView ?: return
        val params = hudParams ?: return
        val expanded = expandedContainer ?: return
        val folded = foldedTab ?: return

        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(640)

        isFolded = fold
        if (fold) {
            expanded.visibility = View.GONE
            folded.visibility = View.VISIBLE
            updateFoldedTabAppearance()
            folded.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val tabW = folded.measuredWidth.coerceAtLeast(dp(26))
            val tabH = folded.measuredHeight.coerceAtLeast(dp(42))
            val maxY = (screenH - tabH - dp(12)).coerceAtLeast(dp(12))
            if (!hasCustomFoldedY) {
                foldedY = (screenH * FOLDED_SAFE_TOP_FRACTION).toInt().coerceIn(dp(12), maxY)
            }
            params.x = if (dockedRight) (screenW - tabW).coerceAtLeast(0) else 0
            params.y = foldedY.coerceIn(dp(12), maxY)
        } else {
            folded.visibility = View.GONE
            expanded.visibility = View.VISIBLE
            refreshExpandedControls(runtime.automationEngine.snapshot.value)
            expanded.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            val expW = expanded.measuredWidth.coerceAtLeast(dp(220))
            val expH = expanded.measuredHeight.coerceAtLeast(dp(44))
            val maxX = (screenW - expW).coerceAtLeast(0)
            val maxY = (screenH - expH - dp(16)).coerceAtLeast(dp(16))
            params.x = expandedX.coerceIn(0, maxX)
            params.y = expandedY.coerceIn(dp(16), maxY)
        }
        runCatching { windowManager.updateViewLayout(root, params) }
    }

    private fun openTemplateCalibrator(initialSlot: TemplateId?) {
        dismissCalibrationOverlay()
        if (runtime.automationEngine.snapshot.value.isRunning) {
            runtime.pauseAutomation("進入按鈕模板擷取")
        }

        // Temporarily hide HUD (folded or expanded) when capturing frame
        hudView?.visibility = View.INVISIBLE
        val bitmap = runtime.screenCaptureManager.captureLatestBitmap()
        hudView?.visibility = View.VISIBLE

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

        hudView?.visibility = View.INVISIBLE
        val bitmap = runtime.screenCaptureManager.captureLatestBitmap()
        hudView?.visibility = View.VISIBLE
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

    private fun attachExpandedDragListener(handle: View, params: WindowManager.LayoutParams, root: View) {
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
                    val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
                    val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(640)
                    val maxX = (screenW - root.width.coerceAtLeast(dp(120))).coerceAtLeast(0)
                    val maxY = (screenH - root.height.coerceAtLeast(dp(44))).coerceAtLeast(0)
                    params.x = (initX + (event.rawX - touchX).toInt()).coerceIn(0, maxX)
                    params.y = (initY + (event.rawY - touchY).toInt()).coerceIn(0, maxY)
                    expandedX = params.x
                    expandedY = params.y
                    runCatching { windowManager.updateViewLayout(root, params) }
                    true
                }
                else -> false
            }
        }
    }

    private fun attachFoldedTabTouchListener(tab: View, params: WindowManager.LayoutParams, root: View) {
        val touchSlop = dp(8)
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        tab.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
                        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(640)
                        val tabW = root.width.coerceAtLeast(dp(26))
                        val tabH = root.height.coerceAtLeast(dp(42))
                        params.x = (initX + dx).coerceIn(0, (screenW - tabW).coerceAtLeast(0))
                        params.y = (initY + dy).coerceIn(dp(12), (screenH - tabH - dp(12)).coerceAtLeast(dp(12)))
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        setFolded(false)
                    } else {
                        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(360)
                        val screenH = resources.displayMetrics.heightPixels.coerceAtLeast(640)
                        val tabW = root.width.coerceAtLeast(dp(26))
                        val tabH = root.height.coerceAtLeast(dp(42))
                        dockedRight = (params.x + tabW / 2) >= screenW / 2
                        params.x = if (dockedRight) (screenW - tabW).coerceAtLeast(0) else 0
                        params.y = params.y.coerceIn(dp(12), (screenH - tabH - dp(12)).coerceAtLeast(dp(12)))
                        foldedY = params.y
                        hasCustomFoldedY = true
                        updateFoldedTabAppearance()
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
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
        hudView?.let { runCatching { windowManager.removeView(it) } }
        hudView = null
        hudParams = null
        expandedContainer = null
        foldedTab = null
        foldedChevron = null
        foldedDotDrawable = null
        foldedTabBg = null
        isFolded = false
        wasActivelyRunning = false
        hasCustomFoldedY = false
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
        private const val FOLDED_SAFE_TOP_FRACTION = 0.04f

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
