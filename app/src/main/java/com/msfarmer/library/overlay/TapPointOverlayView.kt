package com.msfarmer.library.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import com.msfarmer.library.model.NormalizedPoint

/**
 * Full-screen interactive tap-point calibrator overlay for QUEST_FIRST_ROW,
 * DIFFICULTY_TOP_SLOT, DIFFICULTY_BOTTOM_SLOT, and HELPER_FIRST_SLOT.
 */
class TapPointOverlayView(
    context: Context,
    private val screenshot: Bitmap?,
    initialPoint: NormalizedPoint,
    private val onPointPicked: (NormalizedPoint) -> Unit
) : View(context) {

    private var picked: NormalizedPoint = initialPoint.clamped()
    private val destRect = Rect()

    private val dimPaint = Paint().apply {
        color = Color.argb(110, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(0, 230, 118)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 82, 82)
        style = Paint.Style.FILL
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }

    fun setCurrentPoint(point: NormalizedPoint) {
        picked = point.clamped()
        invalidate()
    }

    fun getCurrentPoint(): NormalizedPoint = picked

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (screenshot != null && !screenshot.isRecycled) {
            destRect.set(0, 0, width, height)
            canvas.drawBitmap(screenshot, null, destRect, null)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)

        val cx = picked.x * width
        val cy = picked.y * height
        canvas.drawLine(cx - 48f, cy, cx + 48f, cy, ringPaint)
        canvas.drawLine(cx, cy - 48f, cx, cy + 48f, ringPaint)
        canvas.drawCircle(cx, cy, 34f, ringPaint)
        canvas.drawCircle(cx, cy, 10f, dotPaint)

        val coordText = "點擊座標：(${"%.3f".format(picked.x)}, ${"%.3f".format(picked.y)})"
        canvas.drawText(coordText, 40f, height - 180f, labelPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE) {
            if (width > 0 && height > 0) {
                picked = NormalizedPoint(
                    x = (event.x / width).coerceIn(0f, 1f),
                    y = (event.y / height).coerceIn(0f, 1f)
                )
                invalidate()
                onPointPicked(picked)
            }
            return true
        }
        return super.onTouchEvent(event)
    }
}
