package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedRect

/**
 * Pure-Kotlin 8x8 perceptual difference hash (dHash) for fast quest banner fingerprinting
 * so skipped/blacklisted quests can be recognized accurately even after scrolling.
 */
object PerceptualHash {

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

    fun isSimilar(a: Long, b: Long, maxDistance: Int = 8): Boolean =
        hammingDistance(a, b) <= maxDistance

    private fun luma(argb: Int): Float {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }
}
