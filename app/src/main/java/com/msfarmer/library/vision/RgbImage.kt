package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.TemplateId
import kotlin.math.roundToInt

/**
 * 100% pure-JVM ARGB image container with zero native (.so) dependencies.
 * Enables identical execution on x86/x86_64 emulators, arm64-v8a devices, and JVM JUnit tests.
 */
class RgbImage(
    val width: Int,
    val height: Int,
    val pixels: IntArray
) {
    init {
        require(width > 0 && height > 0) { "Invalid image dimensions: ${width}x$height" }
        require(pixels.size >= width * height) {
            "Pixel buffer too small: ${pixels.size} < ${width * height}"
        }
    }

    fun downscaleToWidth(targetWidth: Int, reusableBuffer: IntArray? = null): RgbImage {
        if (width <= targetWidth) return this
        val (dstW, dstH) = CoordinateMapper.analysisDimensions(width, height, targetWidth)
        return resize(dstW, dstH, reusableBuffer)
    }

    fun resize(dstW: Int, dstH: Int, reusableBuffer: IntArray? = null): RgbImage {
        val outW = dstW.coerceAtLeast(1)
        val outH = dstH.coerceAtLeast(1)
        if (outW == width && outH == height) return this

        val needed = outW * outH
        val out = if (reusableBuffer != null && reusableBuffer.size >= needed) {
            reusableBuffer
        } else {
            IntArray(needed)
        }
        val xRatio = width.toFloat() / outW.toFloat()
        val yRatio = height.toFloat() / outH.toFloat()

        for (y in 0 until outH) {
            val srcY = ((y + 0.5f) * yRatio - 0.5f).coerceIn(0f, (height - 1).toFloat())
            val y0 = srcY.toInt()
            val y1 = (y0 + 1).coerceAtMost(height - 1)
            val wy = srcY - y0
            val wy0 = 1f - wy

            val row0 = y0 * width
            val row1 = y1 * width
            val dstRow = y * outW

            for (x in 0 until outW) {
                val srcX = ((x + 0.5f) * xRatio - 0.5f).coerceIn(0f, (width - 1).toFloat())
                val x0 = srcX.toInt()
                val x1 = (x0 + 1).coerceAtMost(width - 1)
                val wx = srcX - x0
                val wx0 = 1f - wx

                val p00 = pixels[row0 + x0]
                val p10 = pixels[row0 + x1]
                val p01 = pixels[row1 + x0]
                val p11 = pixels[row1 + x1]

                val w00 = wx0 * wy0
                val w10 = wx * wy0
                val w01 = wx0 * wy
                val w11 = wx * wy

                val r = (((p00 ushr 16) and 0xFF) * w00 +
                    ((p10 ushr 16) and 0xFF) * w10 +
                    ((p01 ushr 16) and 0xFF) * w01 +
                    ((p11 ushr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((p00 ushr 8) and 0xFF) * w00 +
                    ((p10 ushr 8) and 0xFF) * w10 +
                    ((p01 ushr 8) and 0xFF) * w01 +
                    ((p11 ushr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((p00 and 0xFF) * w00 +
                    (p10 and 0xFF) * w10 +
                    (p01 and 0xFF) * w01 +
                    (p11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                out[dstRow + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return RgbImage(outW, outH, out)
    }

    fun crop(rect: PixelRect): RgbImage {
        val left = rect.left.coerceIn(0, width - 1)
        val top = rect.top.coerceIn(0, height - 1)
        val right = rect.right.coerceIn(left + 1, width)
        val bottom = rect.bottom.coerceIn(top + 1, height)
        val cw = right - left
        val ch = bottom - top
        val out = IntArray(cw * ch)
        for (row in 0 until ch) {
            System.arraycopy(pixels, (top + row) * width + left, out, row * cw, cw)
        }
        return RgbImage(cw, ch, out)
    }
}

data class VisionTemplate(
    val id: TemplateId,
    val image: RgbImage,
    val roi: NormalizedRect,
    val sourceWidth: Int,
    val sourceHeight: Int
)
