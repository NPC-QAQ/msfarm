package com.msfarmer.library.vision

import android.graphics.Bitmap

fun Bitmap.toRgbImage(): RgbImage {
    val w = width.coerceAtLeast(1)
    val h = height.coerceAtLeast(1)
    val pixels = IntArray(w * h)
    getPixels(pixels, 0, w, 0, 0, w, h)
    return RgbImage(w, h, pixels)
}
