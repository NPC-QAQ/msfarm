package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.TemplateId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisionEngineTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    /**
     * Synthesizes a button with a distinct text/icon stroke pattern on either an active orange
     * background or a disabled greyed-out background with matching luminance contrast.
     */
    private fun drawButton(
        img: RgbImage,
        left: Int,
        top: Int,
        width: Int,
        height: Int,
        bgColor: Int,
        fgColor: Int
    ) {
        for (y in top until (top + height)) {
            for (x in left until (left + width)) {
                val lx = x - left
                val ly = y - top
                val isBorder = lx < 2 || lx >= width - 2 || ly < 2 || ly >= height - 2
                val isGlyph = (lx in (width / 5)..(width * 4 / 5) && (ly == height / 3 || ly == height * 2 / 3)) ||
                    (ly in (height / 4)..(height * 3 / 4) && (lx == width / 3 || lx == width * 2 / 3))
                img.pixels[y * img.width + x] = if (isBorder || isGlyph) fgColor else bgColor
            }
        }
    }

    private fun solidImage(w: Int, h: Int, color: Int): RgbImage =
        RgbImage(w, h, IntArray(w * h) { color })

    @Test
    fun activeOrangeButtonMatchesWhileIdenticalGreyedOutButtonIsRejected() {
        val engine = VisionEngine(analysisWidth = 360)
        val fw = 360
        val fh = 640
        val btnL = 90
        val btnT = 420
        val btnW = 180
        val btnH = 56

        val activeOrange = argb(245, 130, 20)
        val whiteText = argb(255, 255, 255)
        // Disabled grey button with very similar luminance to orange (~149), identical glyph shape!
        val disabledGrey = argb(148, 148, 148)

        val activeFrame = solidImage(fw, fh, argb(25, 30, 45))
        drawButton(activeFrame, btnL, btnT, btnW, btnH, activeOrange, whiteText)

        val roi = CoordinateMapper.toNormalizedRect(
            PixelRect(btnL, btnT, btnL + btnW, btnT + btnH),
            fw,
            fh
        )
        val templateImg = activeFrame.crop(PixelRect(btnL, btnT, btnL + btnW, btnT + btnH))
        val template = VisionTemplate(
            id = TemplateId.START_QUEST_BTN,
            image = templateImg,
            roi = roi,
            sourceWidth = fw,
            sourceHeight = fh
        )

        // 1. Active button must match with high confidence
        val activeMatch = engine.matchTemplate(activeFrame, template, threshold = 0.85f)
        assertTrue("Active colored button should match, got $activeMatch", activeMatch.matched)
        assertTrue("Active score should be >= 0.90, got ${activeMatch.score}", activeMatch.score >= 0.90f)
        assertEquals(roi.centerX, activeMatch.centerNormX, 0.02f)
        assertEquals(roi.centerY, activeMatch.centerNormY, 0.02f)

        // 2. Greyed-out disabled button with identical text shape must be REJECTED by RGB/chroma check
        val disabledFrame = solidImage(fw, fh, argb(25, 30, 45))
        drawButton(disabledFrame, btnL, btnT, btnW, btnH, disabledGrey, whiteText)

        val disabledMatch = engine.matchTemplate(disabledFrame, template, threshold = 0.85f)
        assertFalse("Greyed-out button must NOT match active orange button: $disabledMatch", disabledMatch.matched)
        assertTrue("Disabled button color distance should be elevated", disabledMatch.colorDistance > 0.14f)
    }

    @Test
    fun shiftedButtonWithinSearchMarginStillMatchesAndReportsShiftedCenter() {
        val engine = VisionEngine(analysisWidth = 360, defaultSearchMargin = 0.06f)
        val fw = 360
        val fh = 640
        val btnL = 100
        val btnT = 300
        val btnW = 140
        val btnH = 44

        val greenBg = argb(40, 185, 70)
        val whiteText = argb(255, 255, 255)

        val baseFrame = solidImage(fw, fh, argb(18, 22, 34))
        drawButton(baseFrame, btnL, btnT, btnW, btnH, greenBg, whiteText)

        val roi = CoordinateMapper.toNormalizedRect(
            PixelRect(btnL, btnT, btnL + btnW, btnT + btnH),
            fw,
            fh
        )
        val template = VisionTemplate(
            id = TemplateId.SOLO_PLAY_BTN,
            image = baseFrame.crop(PixelRect(btnL, btnT, btnL + btnW, btnT + btnH)),
            roi = roi,
            sourceWidth = fw,
            sourceHeight = fh
        )

        // Shift button by +10px X, +12px Y (within ±6% margin)
        val shiftedFrame = solidImage(fw, fh, argb(18, 22, 34))
        drawButton(shiftedFrame, btnL + 10, btnT + 12, btnW, btnH, greenBg, whiteText)

        val res = engine.matchTemplate(shiftedFrame, template, threshold = 0.85f)
        assertTrue("Shifted button within margin should match: $res", res.matched)
        val expectedNormX = (btnL + 10 + btnW * 0.5f) / fw
        val expectedNormY = (btnT + 12 + btnH * 0.5f) / fh
        assertEquals(expectedNormX, res.centerNormX, 0.015f)
        assertEquals(expectedNormY, res.centerNormY, 0.015f)
    }

    @Test
    fun frameDiffDetectorDistinguishesStaticAndChangedFrames() {
        val detector = FrameDiffDetector()
        val frameA = solidImage(180, 320, argb(30, 40, 50))
        val frameASame = solidImage(180, 320, argb(30, 40, 50))
        val frameB = solidImage(180, 320, argb(200, 180, 50))

        detector.computeDiffAndUpdate(frameA)
        val staticDiff = detector.computeDiffAndUpdate(frameASame)
        val changedDiff = detector.computeDiffAndUpdate(frameB)

        assertEquals(0f, staticDiff, 0.0001f)
        assertTrue("Changed frame diff should be significant, got $changedDiff", changedDiff > 0.3f)
    }

    @Test
    fun dHashRecognizesIdenticalAndSlightlyShiftedQuestBannersButDistinguishesDifferentOnes() {
        val w = 360
        val h = 640
        val rowRect = NormalizedRect(0.08f, 0.28f, 0.92f, 0.40f)

        val frameA = solidImage(w, h, argb(20, 20, 30))
        val frameAShifted = solidImage(w, h, argb(20, 20, 30))
        val frameB = solidImage(w, h, argb(20, 20, 30))

        // Quest A: horizontal brightness gradient + left icon block
        for (y in 180 until 256) {
            for (x in 28 until 332) {
                val v = ((x - 28) * 200 / 304).coerceIn(0, 255)
                frameA.pixels[y * w + x] = argb(v, v / 2, 40)
                if (x + 2 < 332) {
                    frameAShifted.pixels[y * w + (x + 2)] = argb(v, v / 2, 40)
                }
            }
        }
        // Quest B: opposite gradient + bright right block
        for (y in 180 until 256) {
            for (x in 28 until 332) {
                val v = (255 - (x - 28) * 220 / 304).coerceIn(0, 255)
                frameB.pixels[y * w + x] = argb(30, v, v)
            }
        }

        val hashA = PerceptualHash.computeDHash(frameA, rowRect)
        val hashAShifted = PerceptualHash.computeDHash(frameAShifted, rowRect)
        val hashB = PerceptualHash.computeDHash(frameB, rowRect)

        assertTrue(
            "Slightly shifted banner should match dHash (dist=${PerceptualHash.hammingDistance(hashA, hashAShifted)})",
            PerceptualHash.isSimilar(hashA, hashAShifted, maxDistance = 8)
        )
        assertFalse(
            "Different quest banner should NOT match dHash (dist=${PerceptualHash.hammingDistance(hashA, hashB)})",
            PerceptualHash.isSimilar(hashA, hashB, maxDistance = 8)
        )
    }

    @Test
    fun turnIndicatorToleratesFrozenForestVolcanoTintWhenNccIsHighWhileSafetyButtonsStayStrict() {
        val engine = VisionEngine(analysisWidth = 360)
        val fw = 360
        val fh = 640
        val tw = 44
        val th = 20
        val tx = 14
        val ty = 480

        // High-contrast crisp icon patch
        val tplPixels = IntArray(tw * th) { idx ->
            val x = idx % tw
            val y = idx / tw
            if ((x / 4 + y / 4) % 2 == 0) argb(235, 220, 45) else argb(30, 35, 45)
        }
        val tplImg = RgbImage(tw, th, tplPixels)
        val roi = NormalizedRect(
            left = tx.toFloat() / fw,
            top = ty.toFloat() / fh,
            right = (tx + tw).toFloat() / fw,
            bottom = (ty + th).toFloat() / fh
        )

        // Frame with 30% Frozen icy cyan-white frost overlay (rgbDistance ~0.18 > 0.14 but < 0.23, NCC ~ 1.0)
        val tintedFrame = RgbImage(fw, fh, IntArray(fw * fh) { argb(20, 20, 24) })
        for (y in 0 until th) {
            for (x in 0 until tw) {
                val p = tplPixels[y * tw + x]
                val r = (((p ushr 16) and 0xFF) * 0.70f + 165f * 0.30f).toInt().coerceIn(0, 255)
                val g = (((p ushr 8) and 0xFF) * 0.70f + 225f * 0.30f).toInt().coerceIn(0, 255)
                val b = ((p and 0xFF) * 0.70f + 255f * 0.30f).toInt().coerceIn(0, 255)
                tintedFrame.pixels[(ty + y) * fw + (tx + x)] = argb(r, g, b)
            }
        }

        val turnTpl = VisionTemplate(TemplateId.TURN_INDICATOR, tplImg, roi, fw, fh)
        val safetyTpl = VisionTemplate(TemplateId.USE_STAMINA_MIN_BTN, tplImg, roi, fw, fh)

        val turnRes = engine.matchTemplate(tintedFrame, turnTpl, threshold = 0.80f)
        val safetyRes = engine.matchTemplate(tintedFrame, safetyTpl, threshold = 0.80f)

        assertTrue("TURN_INDICATOR should match under Frozen/Forest/Volcano tint when NCC >= 0.90 (dist=${turnRes.colorDistance})", turnRes.matched)
        assertFalse("Safety buttons must keep strict 0.14f color rejection (dist=${safetyRes.colorDistance})", safetyRes.matched)
    }

    @Test
    fun templateStatsCacheHitsOnRepeatedMatchCallsAndInvalidatesOnNewImage() {
        val engine = VisionEngine(analysisWidth = 360)
        val fw = 360
        val fh = 640
        val tw = 48
        val th = 28
        val tx = 140
        val ty = 260

        val frame = solidImage(fw, fh, argb(24, 28, 40))
        drawButton(frame, tx, ty, tw, th, argb(240, 140, 30), argb(255, 255, 255))
        val roi = CoordinateMapper.toNormalizedRect(PixelRect(tx, ty, tx + tw, ty + th), fw, fh)
        val tplImg1 = frame.crop(PixelRect(tx, ty, tx + tw, ty + th))
        val tpl1 = VisionTemplate(TemplateId.DIFFICULTY_DETAIL_BTN, tplImg1, roi, fw, fh)

        // First call -> cache miss
        engine.matchTemplate(frame, tpl1, threshold = 0.85f)
        assertEquals(1, engine.templateStatsCacheMisses)
        assertEquals(0, engine.templateStatsCacheHits)

        // Second matchTemplate + findAllVerticalMatches with same VisionTemplate image -> cache hits
        engine.matchTemplate(frame, tpl1, threshold = 0.85f)
        assertEquals(1, engine.templateStatsCacheMisses)
        assertEquals(1, engine.templateStatsCacheHits)

        engine.findAllVerticalMatches(frame, tpl1, threshold = 0.85f, searchRoi = roi.expanded(0.05f))
        assertEquals(1, engine.templateStatsCacheMisses)
        assertEquals(2, engine.templateStatsCacheHits)

        // New RgbImage instance -> cache miss
        val tplImg2 = frame.crop(PixelRect(tx, ty, tx + tw, ty + th))
        val tpl2 = VisionTemplate(TemplateId.DIFFICULTY_DETAIL_BTN, tplImg2, roi, fw, fh)
        engine.matchTemplate(frame, tpl2, threshold = 0.85f)
        assertEquals(2, engine.templateStatsCacheMisses)
        assertEquals(2, engine.templateStatsCacheHits)
    }

    @Test
    fun quadrantColorRejectionBlocksSpatiallySwappedColorFalsePositives() {
        val engine = VisionEngine(analysisWidth = 360)
        val fw = 360
        val fh = 640
        val tw = 40
        val th = 40
        val tx = 140
        val ty = 260

        // Build two iso-luminant colors (0.299*R + 0.587*G + 0.114*B ~= 100) with strong opposite chroma:
        //   Reddish: (220, 40, 95) -> luma = 65.8 + 23.5 + 10.8 = 100.1
        //   Tealish: (20, 150, 52) -> luma = 6.0 + 88.1 + 5.9 = 100.0
        val colorA = argb(220, 40, 95)
        val colorB = argb(20, 150, 52)
        // Small luminance stripe pattern so NCC is meaningful (~1.0 on both true & swapped)
        fun striped(base: Int, delta: Int): Int {
            val r = (((base ushr 16) and 0xFF) + delta).coerceIn(0, 255)
            val g = (((base ushr 8) and 0xFF) + delta).coerceIn(0, 255)
            val b = ((base and 0xFF) + delta).coerceIn(0, 255)
            return argb(r, g, b)
        }

        // Template: left half colorA, right half colorB (with vertical stripes for high NCC)
        val tplPixels = IntArray(tw * th) { idx ->
            val x = idx % tw
            val delta = if (x % 4 < 2) 30 else -30
            val base = if (x < tw / 2) colorA else colorB
            striped(base, delta)
        }
        val tplImg = RgbImage(tw, th, tplPixels)
        val roi = CoordinateMapper.toNormalizedRect(PixelRect(tx, ty, tx + tw, ty + th), fw, fh)
        val tpl = VisionTemplate(TemplateId.SOLO_PLAY_BTN, tplImg, roi, fw, fh)

        // True frame matches cleanly
        val trueFrame = solidImage(fw, fh, argb(24, 24, 30))
        for (y in 0 until th) {
            for (x in 0 until tw) {
                trueFrame.pixels[(ty + y) * fw + (tx + x)] = tplPixels[y * tw + x]
            }
        }
        val trueRes = engine.matchTemplate(trueFrame, tpl, threshold = 0.85f)
        assertTrue("True template frame should match cleanly", trueRes.matched)

        // Swapped frame: left half colorB, right half colorA — identical luminance stripes (NCC ~ 1.0),
        // identical global mean RGB & chroma, yet TL/BL and TR/BR quadrants are strongly swapped!
        val swappedFrame = solidImage(fw, fh, argb(24, 24, 30))
        for (y in 0 until th) {
            for (x in 0 until tw) {
                val delta = if (x % 4 < 2) 30 else -30
                val base = if (x < tw / 2) colorB else colorA
                swappedFrame.pixels[(ty + y) * fw + (tx + x)] = striped(base, delta)
            }
        }
        val swappedRes = engine.matchTemplate(swappedFrame, tpl, threshold = 0.85f)
        assertTrue("Swapped frame should still have high NCC (${swappedRes.nccScore})", swappedRes.nccScore >= 0.95f)
        assertFalse(
            "2x2 quadrant color check must reject spatially swapped colors despite identical global mean RGB",
            swappedRes.matched
        )
    }

    @Test
    fun startQuestBtnMatchesHigherVerticalPositionForStagesWithoutHelperItemTray() {
        val engine = VisionEngine(analysisWidth = 360)
        val fw = 360
        val fh = 640
        val tx = (0.25f * fw).toInt()
        val tw = (0.50f * fw).toInt()
        val th = (0.06f * fh).toInt()
        val savedTopY = (0.78f * fh).toInt()
        val shiftedCenterY = 0.62f
        val shiftedTopY = (shiftedCenterY * fh - th * 0.5f).toInt()

        // Create a crisp button image and store its template ROI at the helper-item-tray position (y=0.78..0.84)
        val sourceFrame = solidImage(fw, fh, argb(20, 24, 34))
        drawButton(sourceFrame, tx, savedTopY, tw, th, argb(235, 110, 30), argb(255, 255, 255))
        val tplImg = sourceFrame.crop(PixelRect(tx, savedTopY, tx + tw, savedTopY + th))
        val savedRoi = CoordinateMapper.toNormalizedRect(PixelRect(tx, savedTopY, tx + tw, savedTopY + th), fw, fh)
        val tpl = VisionTemplate(TemplateId.START_QUEST_BTN, tplImg, savedRoi, fw, fh)

        // Render the exact same button higher up at y=0.62 (simulating 中級 without helper-item tray)
        val noTrayFrame = solidImage(fw, fh, argb(20, 24, 34))
        drawButton(noTrayFrame, tx, shiftedTopY, tw, th, argb(235, 110, 30), argb(255, 255, 255))

        val res = engine.matchTemplate(noTrayFrame, tpl, threshold = 0.85f)
        assertTrue("START_QUEST_BTN must match at y=0.62 (score=${res.score}, ncc=${res.nccScore})", res.matched)
        assertTrue(
            "Matched centerNormY (${res.centerNormY}) should be near 0.62",
            kotlin.math.abs(res.centerNormY - shiftedCenterY) < 0.02f
        )
    }
}
