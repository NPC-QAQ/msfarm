package com.msfarmer.library.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.vision.CoordinateMapper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.random.Random

class AutoFarmAccessibilityService : AccessibilityService(), GestureDispatcher {

    @Volatile
    private var useChainedSlingshotHold: Boolean = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Non-invasive: we do not inspect view hierarchy or scrape sensitive UI fields.
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    override fun isReady(): Boolean = _isConnected.value

    override suspend fun tap(point: NormalizedPoint, durationMs: Long): Boolean {
        val (w, h) = screenDimensions()
        val px = CoordinateMapper.toPixelPoint(point, w, h)
        val jitterX = Random.nextInt(-JITTER_PX, JITTER_PX + 1)
        val jitterY = Random.nextInt(-JITTER_PX, JITTER_PX + 1)
        val x = (px.x + jitterX).coerceIn(2, w - 3).toFloat()
        val y = (px.y + jitterY).coerceIn(2, h - 3).toFloat()
        val safeDuration = durationMs.coerceIn(75L, 125L)

        val path = Path().apply {
            moveTo(x, y)
            lineTo(x + 0.5f, y + 0.5f)
        }
        return dispatchPath(path, safeDuration)
    }

    override suspend fun swipe(start: NormalizedPoint, end: NormalizedPoint, durationMs: Long): Boolean {
        val (w, h) = screenDimensions()
        val p0 = CoordinateMapper.toPixelPoint(start, w, h)
        val p1 = CoordinateMapper.toPixelPoint(end, w, h)
        val sx = (p0.x + Random.nextInt(-JITTER_PX, JITTER_PX + 1)).coerceIn(2, w - 3).toFloat()
        val sy = (p0.y + Random.nextInt(-JITTER_PX, JITTER_PX + 1)).coerceIn(2, h - 3).toFloat()
        val ex = (p1.x + Random.nextInt(-JITTER_PX, JITTER_PX + 1)).coerceIn(2, w - 3).toFloat()
        val ey = (p1.y + Random.nextInt(-JITTER_PX, JITTER_PX + 1)).coerceIn(2, h - 3).toFloat()
        val safeDuration = durationMs.coerceIn(250L, 800L)

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        return dispatchPath(path, safeDuration)
    }

    /**
     * Combat slingshot drag with HARD PLAYFIELD GUARDRAIL:
     * Both start and end Y are strictly clamped <= 0.80f so the bot NEVER clicks character
     * portraits in the bottom 20% of the screen.
     */
    override suspend fun slingshotDrag(
        start: NormalizedPoint,
        end: NormalizedPoint,
        durationMs: Long
    ): Boolean {
        val safeStart = NormalizedPoint(
            x = start.x.coerceIn(0.10f, 0.90f),
            y = start.y.coerceIn(0.20f, MAX_SAFE_COMBAT_Y)
        )
        val safeEnd = NormalizedPoint(
            x = end.x.coerceIn(0.05f, 0.95f),
            y = end.y.coerceIn(0.15f, MAX_SAFE_COMBAT_Y)
        )
        val (w, h) = screenDimensions()
        val maxSafePxY = ((h - 1) * MAX_SAFE_COMBAT_Y).toInt()
        val p0 = CoordinateMapper.toPixelPoint(safeStart, w, h)
        val p1 = CoordinateMapper.toPixelPoint(safeEnd, w, h)

        val sx = p0.x.coerceIn(4, w - 5).toFloat()
        val sy = p0.y.coerceIn(4, maxSafePxY).toFloat()
        val ex = p1.x.coerceIn(4, w - 5).toFloat()
        val ey = p1.y.coerceIn(4, maxSafePxY).toFloat()
        val safeDuration = durationMs.coerceIn(450L, 550L)

        // Two-stroke chained gesture (API 26+):
        // Stroke 1 smoothly drags from (sx, sy) -> (ex, ey) with willContinue = true.
        // Stroke 2 holds the finger stationary at (ex, ey) for AIM_LOCK_HOLD_MS (110ms) before
        // releasing so Monster Strike's aim guide arrow locks cleanly on emulators & phones.
        val holdMs = AIM_LOCK_HOLD_MS
        val dragMs = (safeDuration - holdMs).coerceAtLeast(240L)
        val dragPath = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        if (useChainedSlingshotHold && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val holdPath = Path().apply {
                moveTo(ex, ey)
                lineTo(ex, ey)
            }
            val dragStroke = GestureDescription.StrokeDescription(dragPath, 0L, dragMs, true)
            val holdStroke = dragStroke.continueStroke(holdPath, 0L, holdMs, false)
            val dragged = dispatchStroke(dragStroke)
            if (dragged) {
                val held = dispatchStroke(holdStroke)
                if (!held) {
                    // Drag already moved the slingshot; disable chained hold for future shots without double-firing
                    useChainedSlingshotHold = false
                }
                return true
            }
            // Initial chained drag rejected by emulator -> fall back to single-stroke drag
            useChainedSlingshotHold = false
        }
        return dispatchPath(dragPath, safeDuration)
    }

    private suspend fun dispatchStroke(stroke: GestureDescription.StrokeDescription): Boolean =
        suspendCancellableCoroutine { cont ->
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val accepted = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                },
                null
            )
            if (!accepted && cont.isActive) {
                cont.resume(false)
            }
        }

    private suspend fun dispatchPath(path: Path, durationMs: Long): Boolean =
        dispatchStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))

    private fun screenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(640)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.coerceAtLeast(360) to dm.heightPixels.coerceAtLeast(640)
        }
    }

    companion object {
        const val JITTER_PX = 5
        const val MAX_SAFE_COMBAT_Y = 0.80f
        const val AIM_LOCK_HOLD_MS = 110L

        @Volatile
        var instance: AutoFarmAccessibilityService? = null
            private set

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()
    }
}
