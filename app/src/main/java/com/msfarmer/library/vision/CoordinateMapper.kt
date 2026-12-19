package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import kotlin.math.roundToInt

data class PixelPoint(val x: Int, val y: Int)

data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

object CoordinateMapper {

    fun toPixelPoint(norm: NormalizedPoint, screenWidth: Int, screenHeight: Int): PixelPoint {
        val w = screenWidth.coerceAtLeast(1)
        val h = screenHeight.coerceAtLeast(1)
        val clamped = norm.clamped()
        return PixelPoint(
            x = (clamped.x * (w - 1)).roundToInt().coerceIn(0, w - 1),
            y = (clamped.y * (h - 1)).roundToInt().coerceIn(0, h - 1)
        )
    }

    fun toNormalizedPoint(x: Float, y: Float, screenWidth: Int, screenHeight: Int): NormalizedPoint {
        val w = screenWidth.coerceAtLeast(1).toFloat()
        val h = screenHeight.coerceAtLeast(1).toFloat()
        return NormalizedPoint(
            x = (x / w).coerceIn(0f, 1f),
            y = (y / h).coerceIn(0f, 1f)
        )
    }

    fun toPixelRect(roi: NormalizedRect, imageWidth: Int, imageHeight: Int): PixelRect {
        val w = imageWidth.coerceAtLeast(1)
        val h = imageHeight.coerceAtLeast(1)
        val left = (roi.left.coerceIn(0f, 1f) * w).roundToInt().coerceIn(0, w - 1)
        val top = (roi.top.coerceIn(0f, 1f) * h).roundToInt().coerceIn(0, h - 1)
        val right = (roi.right.coerceIn(0f, 1f) * w).roundToInt().coerceIn(left + 1, w)
        val bottom = (roi.bottom.coerceIn(0f, 1f) * h).roundToInt().coerceIn(top + 1, h)
        return PixelRect(left, top, right, bottom)
    }

    fun toNormalizedRect(rect: PixelRect, imageWidth: Int, imageHeight: Int): NormalizedRect {
        val w = imageWidth.coerceAtLeast(1).toFloat()
        val h = imageHeight.coerceAtLeast(1).toFloat()
        return NormalizedRect(
            left = (rect.left / w).coerceIn(0f, 1f),
            top = (rect.top / h).coerceIn(0f, 1f),
            right = (rect.right / w).coerceIn(0f, 1f),
            bottom = (rect.bottom / h).coerceIn(0f, 1f)
        )
    }

    /**
     * Computes scaled dimensions preserving aspect ratio for a fixed analysis width.
     */
    fun analysisDimensions(sourceWidth: Int, sourceHeight: Int, targetWidth: Int = 360): Pair<Int, Int> {
        val w = sourceWidth.coerceAtLeast(1)
        val h = sourceHeight.coerceAtLeast(1)
        if (w <= targetWidth) return w to h
        val scale = targetWidth.toFloat() / w.toFloat()
        val scaledH = (h * scale).roundToInt().coerceAtLeast(1)
        return targetWidth to scaledH
    }
}
