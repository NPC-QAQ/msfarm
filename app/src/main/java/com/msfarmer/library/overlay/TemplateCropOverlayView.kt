package com.msfarmer.library.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.msfarmer.library.model.NormalizedRect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-screen interactive drag-to-crop view rendered over a frozen MediaProjection capture.
 */
class TemplateCropOverlayView(
    context: Context,
    private val screenshot: Bitmap,
    private val onSelectionChanged: (NormalizedRect?) -> Unit
) : View(context) {

    private val dimPaint = Paint().apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint().apply {
        color = Color.rgb(255, 193, 7)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 36f
        setShadowLayer(4f, 0f, 2f, Color.BLACK)
    }

    private var startX = 0f
    private var startY = 0f
    private var endX = 0f
    private var endY = 0f
    private var hasSelection = false

    private val destRect = Rect()

    fun currentNormalizedSelection(): NormalizedRect? {
        if (!hasSelection || width <= 0 || height <= 0) return null
        val left = (min(startX, endX) / width).coerceIn(0f, 1f)
        val top = (min(startY, endY) / height).coerceIn(0f, 1f)
        val right = (max(startX, endX) / width).coerceIn(0f, 1f)
        val bottom = (max(startY, endY) / height).coerceIn(0f, 1f)
        if (right - left < 0.015f || bottom - top < 0.015f) return null
        return NormalizedRect(left, top, right, bottom)
    }

    fun cropSelectedBitmap(): Pair<Bitmap, NormalizedRect>? {
        val roi = currentNormalizedSelection() ?: return null
        val left = (roi.left * screenshot.width).roundToInt().coerceIn(0, screenshot.width - 2)
        val top = (roi.top * screenshot.height).roundToInt().coerceIn(0, screenshot.height - 2)
        val right = (roi.right * screenshot.width).roundToInt().coerceIn(left + 2, screenshot.width)
        val bottom = (roi.bottom * screenshot.height).roundToInt().coerceIn(top + 2, screenshot.height)
        val cropped = Bitmap.createBitmap(screenshot, left, top, right - left, bottom - top)
        return cropped to roi
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        destRect.set(0, 0, width, height)
        canvas.drawBitmap(screenshot, null, destRect, null)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)

        if (hasSelection) {
            val l = min(startX, endX)
            val t = min(startY, endY)
            val r = max(startX, endX)
            val b = max(startY, endY)
            val selRect = RectF(l, t, r, b)

            // Draw bright un-dimmed crop region
            val srcL = (l / width * screenshot.width).roundToInt().coerceIn(0, screenshot.width - 1)
            val srcT = (t / height * screenshot.height).roundToInt().coerceIn(0, screenshot.height - 1)
            val srcR = (r / width * screenshot.width).roundToInt().coerceIn(srcL + 1, screenshot.width)
            val srcB = (b / height * screenshot.height).roundToInt().coerceIn(srcT + 1, screenshot.height)
            canvas.drawBitmap(screenshot, Rect(srcL, srcT, srcR, srcB), selRect, null)
            canvas.drawRect(selRect, borderPaint)
        } else {
            canvas.drawText("請直接在按鈕上拖曳框選範圍", 40f, height * 0.5f, hintPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = event.x.coerceIn(0f, width.toFloat())
                startY = event.y.coerceIn(0f, height.toFloat())
                endX = startX
                endY = startY
                hasSelection = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                endX = event.x.coerceIn(0f, width.toFloat())
                endY = event.y.coerceIn(0f, height.toFloat())
                invalidate()
                onSelectionChanged(currentNormalizedSelection())
                return true
            }
            MotionEvent.ACTION_UP -> {
                endX = event.x.coerceIn(0f, width.toFloat())
                endY = event.y.coerceIn(0f, height.toFloat())
                if (abs(endX - startX) < 12f || abs(endY - startY) < 12f) {
                    hasSelection = false
                }
                invalidate()
                onSelectionChanged(currentNormalizedSelection())
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
