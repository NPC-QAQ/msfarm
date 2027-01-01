package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedRect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin 8x8 perceptual difference hash (dHash) for fast quest banner fingerprinting
 * so skipped/blacklisted quests can be recognized accurately even after scrolling.
 */
object PerceptualHash {

    data class TileVisualStats(
        val lumaStdDev: Float,
        val meanChroma: Float,
        val meanR: Float,
        val meanG: Float,
        val meanB: Float
    )

    /**
     * Computes luminance std-dev, mean chroma, and mean RGB (all 0..255 scale) over a normalized ROI
     * in a single pass so empty dark slots and monochrome headers can be rejected before hashing.
     */
    fun computeTileStats(frame: RgbImage, region: NormalizedRect): TileVisualStats {
        val rect = CoordinateMapper.toPixelRect(region, frame.width, frame.height)
        val x0 = rect.left.coerceIn(0, frame.width)
        val y0 = rect.top.coerceIn(0, frame.height)
        val x1 = (rect.left + rect.width).coerceIn(x0, frame.width)
        val y1 = (rect.top + rect.height).coerceIn(y0, frame.height)
        val count = (x1 - x0) * (y1 - y0)
        if (count <= 0) {
            return TileVisualStats(0f, 0f, 0f, 0f, 0f)
        }

        var sumLuma = 0.0
        var sumLumaSq = 0.0
        var sumChroma = 0.0
        var sumR = 0.0
        var sumG = 0.0
        var sumB = 0.0

        for (y in y0 until y1) {
            val rowOffset = y * frame.width
            for (x in x0 until x1) {
                val argb = frame.pixels[rowOffset + x]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val yVal = 0.299 * r + 0.587 * g + 0.114 * b
                sumLuma += yVal
                sumLumaSq += yVal * yVal
                sumChroma += (max(r, max(g, b)) - min(r, min(g, b)))
                sumR += r
                sumG += g
                sumB += b
            }
        }

        val inv = 1.0 / count
        val meanLuma = sumLuma * inv
        val variance = (sumLumaSq * inv - meanLuma * meanLuma).coerceAtLeast(0.0)
        return TileVisualStats(
            lumaStdDev = sqrt(variance).toFloat(),
            meanChroma = (sumChroma * inv).toFloat(),
            meanR = (sumR * inv).toFloat(),
            meanG = (sumG * inv).toFloat(),
            meanB = (sumB * inv).toFloat()
        )
    }

    /**
     * Computes a 64-bit dHash over the given normalized region of the frame.
     */
    fun computeDHash(frame: RgbImage, region: NormalizedRect): Long {
        val rect = CoordinateMapper.toPixelRect(region, frame.width, frame.height)
        val cropped = frame.crop(rect)
        return computeDHash(cropped)
    }

    /**
     * Computes a 64-bit dHash by resizing to 9x8 and comparing adjacent horizontal luminance pixels.
     */
    fun computeDHash(image: RgbImage): Long {
        val tiny = image.resize(9, 8)
        var hash = 0L
        var bit = 0
        for (y in 0 until 8) {
            val rowOffset = y * 9
            for (x in 0 until 8) {
                val leftLuma = luma(tiny.pixels[rowOffset + x])
                val rightLuma = luma(tiny.pixels[rowOffset + x + 1])
                if (leftLuma > rightLuma) {
                    hash = hash or (1L shl bit)
                }
                bit++
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun isSimilar(a: Long, b: Long, maxDistance: Int = 5): Boolean =
        hammingDistance(a, b) <= maxDistance

    private fun luma(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
