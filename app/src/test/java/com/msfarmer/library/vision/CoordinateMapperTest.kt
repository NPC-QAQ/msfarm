package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoordinateMapperTest {

    @Test
    fun normalizedPointMapsAccuratelyOn16By9EmulatorAnd20By9Phone() {
        val norm = NormalizedPoint(0.50f, 0.75f)

        // 16:9 Emulator (720x1280)
        val emuPx = CoordinateMapper.toPixelPoint(norm, 720, 1280)
        assertEquals(360, emuPx.x)
        assertEquals(959, emuPx.y)

        // 20:9 Physical Phone (1080x2400)
        val phonePx = CoordinateMapper.toPixelPoint(norm, 1080, 2400)
        assertEquals(540, phonePx.x)
        assertEquals(1799, phonePx.y)
    }

    @Test
    fun normalizedRectRoundTripPreservesProportionsAcrossAspectRatios() {
        val roi = NormalizedRect(0.20f, 0.40f, 0.80f, 0.55f)

        val emuRect = CoordinateMapper.toPixelRect(roi, 720, 1280)
        assertEquals(144, emuRect.left)
        assertEquals(512, emuRect.top)
        assertEquals(576, emuRect.right)
        assertEquals(704, emuRect.bottom)
        val emuBack = CoordinateMapper.toNormalizedRect(emuRect, 720, 1280)
        assertEquals(roi.left, emuBack.left, 0.01f)
        assertEquals(roi.bottom, emuBack.bottom, 0.01f)

        val phoneRect = CoordinateMapper.toPixelRect(roi, 1080, 2400)
        assertEquals(216, phoneRect.left)
        assertEquals(960, phoneRect.top)
        assertEquals(864, phoneRect.right)
        assertEquals(1320, phoneRect.bottom)
        val phoneBack = CoordinateMapper.toNormalizedRect(phoneRect, 1080, 2400)
        assertEquals(roi.right, phoneBack.right, 0.01f)
        assertEquals(roi.top, phoneBack.top, 0.01f)
    }

    @Test
    fun analysisDimensionsPreserveAspectRatioAt360pxWidth() {
        val (w16, h16) = CoordinateMapper.analysisDimensions(720, 1280, 360)
        assertEquals(360, w16)
        assertEquals(640, h16)

        val (w20, h20) = CoordinateMapper.analysisDimensions(1080, 2400, 360)
        assertEquals(360, w20)
        assertEquals(800, h20)

        assertTrue(h20 > h16)
    }
}
