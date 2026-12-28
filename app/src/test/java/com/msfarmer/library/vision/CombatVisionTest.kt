package com.msfarmer.library.vision

import com.msfarmer.library.model.NormalizedPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CombatVisionTest {

    private fun argb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    @Test
    fun slingshotPullDirectionIsExactOppositeOfActiveToAllyAndClampedSafely() {
        val vision = CombatVision()

        // Active unit at bottom-left (0.30, 0.65), Ally at top-right (0.60, 0.35) on square 1000x1000
        // Launch direction is 45° (up-right). Pull MUST go down-left (dx < 0, dy > 0).
        val aim = vision.computeAimVector(
            activeUnit = NormalizedPoint(0.30f, 0.65f),
            targetAlly = NormalizedPoint(0.60f, 0.35f),
            screenWidth = 1000,
            screenHeight = 1000
        )
        assertEquals(45.0, aim.launchAngleDeg, 1.0)

        val drag = vision.buildSafeSlingshotForLaunchAngle(
            launchAngleDeg = aim.launchAngleDeg,
            startX = 0.50f,
            startY = 0.58f,
            pullDistance = 0.18f
        )
        assertTrue("Pull X must move left (opposite of right launch)", drag.end.x < drag.start.x)
        assertTrue("Pull Y must move down (opposite of up launch)", drag.end.y > drag.start.y)
        assertTrue("Start X must be in safe center band", drag.start.x in 0.30f..0.70f)
        assertTrue("Start Y must be in safe middle band", drag.start.y in 0.48f..0.68f)
        assertTrue("End Y must never enter bottom 20% portrait area", drag.end.y <= 0.80f)

        // Straight up launch (90°) starting near bottom of safe band (0.68) still clamps end.y <= 0.80
        val steepDrag = vision.buildSafeSlingshotForLaunchAngle(
            launchAngleDeg = 90.0,
            startX = 0.50f,
            startY = 0.68f,
            pullDistance = 0.22f
        )
        assertTrue("Clamped end Y must be <= 0.80f, got ${steepDrag.end.y}", steepDrag.end.y <= 0.80f)
    }

    @Test
    fun detectsActivePortraitSlotFromGlowingBorder() {
        val vision = CombatVision()
        val w = 360
        val h = 640
        val frame = RgbImage(w, h, IntArray(w * h) { argb(20, 22, 28) })

        // Highlight slot 2 (3P) border with bright gold glow
        val slot2 = CoordinateMapper.toPixelRect(vision.portraitSlotRect(2), w, h)
        for (y in slot2.top until slot2.bottom) {
            for (x in slot2.left until slot2.right) {
                val isBorder = (y - slot2.top) < 3 || (slot2.bottom - 1 - y) < 3 ||
                    (x - slot2.left) < 3 || (slot2.right - 1 - x) < 3
                if (isBorder) {
                    frame.pixels[y * w + x] = argb(255, 220, 40)
                }
            }
        }

        assertEquals(2, vision.detectActivePortraitSlot(frame))
    }

    @Test
    fun detectsGlowingActiveUnitAndVividAllyInPlayfield() {
        val vision = CombatVision()
        val w = 360
        val h = 640
        // Muted dark arena background
        val frame = RgbImage(w, h, IntArray(w * h) { argb(35, 38, 42) })

        // Draw glowing active unit around (0.30, 0.65) -> px (108, 416)
        drawCircle(frame, 108, 416, 16, argb(255, 250, 120))
        // Draw vivid red/orange ally circle around (0.72, 0.32) -> px (259, 205)
        drawCircle(frame, 259, 205, 16, argb(215, 45, 30))

        val aim = vision.computeAllyAim(frame)
        assertNotNull("CombatVision should detect active unit and ally", aim)
        // Target ally is to the right and above active unit -> launchAngle in (10°..80°)
        assertTrue(
            "Expected launch angle pointing up-right, got ${aim!!.launchAngleDeg}",
            aim.launchAngleDeg in 10.0..80.0
        )
    }

    @Test
    fun guardWallBounceAngleTiltsNearHorizontalAndVerticalAnglesByAtLeast10Degrees() {
        val vision = CombatVision()

        // Near-horizontal right (2.3°) must tilt upward to >= 10° (12°)
        val tiltedRight = vision.guardWallBounceAngle(2.3)
        assertTrue("Expected 2.3° to tilt to 10°..20°, got $tiltedRight", tiltedRight in 10.0..20.0)

        // Near-horizontal left (178.5° and 182.0°) must tilt >= 10° away from 180°
        val tiltedLeftUp = vision.guardWallBounceAngle(178.5)
        assertTrue("Expected 178.5° <= 170°, got $tiltedLeftUp", tiltedLeftUp <= 170.0)
        val tiltedLeftDown = vision.guardWallBounceAngle(182.0)
        assertTrue("Expected 182.0° >= 10° from 180°, got $tiltedLeftDown", kotlin.math.abs(tiltedLeftDown - 180.0) >= 10.0)

        // Near-vertical (89°, 91°, 269°, 272°) must stay >= 10° from 90°/270°
        assertTrue(kotlin.math.abs(vision.guardWallBounceAngle(89.0) - 90.0) >= 10.0)
        assertTrue(kotlin.math.abs(vision.guardWallBounceAngle(91.0) - 90.0) >= 10.0)
        assertTrue(kotlin.math.abs(vision.guardWallBounceAngle(269.0) - 270.0) >= 10.0)
        assertTrue(kotlin.math.abs(vision.guardWallBounceAngle(272.0) - 270.0) >= 10.0)

        // Safe slingshot pull must stay inside safe center playfield and end.y <= 0.80
        val drag = vision.buildSafeSlingshotForLaunchAngle(2.3, screenWidth = 540, screenHeight = 960)
        assertTrue("Guarded launch angle must be >= 10°, got ${drag.launchAngleDeg}", drag.launchAngleDeg >= 10.0)
        assertTrue("Start X in 0.25..0.75", drag.start.x in 0.25f..0.75f)
        assertTrue("Start Y in 0.45..0.68", drag.start.y in 0.45f..0.68f)
        assertTrue("End X in 0.08..0.92", drag.end.x in 0.08f..0.92f)
        assertTrue("End Y <= 0.80", drag.end.y <= 0.80f)
    }

    @Test
    fun pixelSpaceSlingshotPreservesExactTargetAngleAcrossAllFourQuadrantsOn9x16And9x20() {
        val vision = CombatVision()
        val resolutions = listOf(540 to 960, 1080 to 2400)

        // 4 quadrant target pairs well away from cardinal axes so wall-bounce clamp does not alter them
        val active = NormalizedPoint(0.50f, 0.50f)
        val targets = listOf(
            NormalizedPoint(0.75f, 0.35f), // Q1: up-right
            NormalizedPoint(0.25f, 0.35f), // Q2: up-left
            NormalizedPoint(0.25f, 0.65f), // Q3: down-left
            NormalizedPoint(0.75f, 0.65f)  // Q4: down-right
        )

        for ((w, h) in resolutions) {
            for (target in targets) {
                val expectedDxPx = (target.x - active.x).toDouble() * w
                val expectedDyPx = (target.y - active.y).toDouble() * h
                val expectedRad = kotlin.math.atan2(expectedDyPx, expectedDxPx)

                val drag = vision.buildSafeSlingshotFromPoints(
                    activeUnit = active,
                    targetAlly = target,
                    screenWidth = w,
                    screenHeight = h
                )

                // Launch vector in pixel space is exact opposite of pull: (start_px - end_px)
                val launchDxPx = (drag.start.x - drag.end.x).toDouble() * w
                val launchDyPx = (drag.start.y - drag.end.y).toDouble() * h
                val actualRad = kotlin.math.atan2(launchDyPx, launchDxPx)

                var diffDeg = kotlin.math.abs((actualRad - expectedRad) * 180.0 / Math.PI)
                if (diffDeg > 180.0) diffDeg = 360.0 - diffDeg
                assertTrue(
                    "Aspect-ratio skew on ${w}x${h} target=$target: angle error=${"%.3f".format(diffDeg)} deg (must be <= 1.0 deg)",
                    diffDeg <= 1.0
                )
            }
        }
    }

    @Test
    fun activeSlotRespectsExpectedSlotOnStaticYellowPortraitAndDetectsTemporalBorderOscillation() {
        val vision = CombatVision()
        val w = 360
        val h = 640
        // Frame 1: bright yellow portrait on slot 3 (4P), dim on slot 0 (1P)
        val frame1 = RgbImage(w, h, IntArray(w * h) { argb(30, 30, 36) })
        val slot3 = CoordinateMapper.toPixelRect(vision.portraitSlotRect(3), w, h)
        for (y in slot3.top until slot3.bottom) {
            for (x in slot3.left until slot3.right) {
                frame1.pixels[y * w + x] = argb(255, 220, 40)
            }
        }

        // Single-frame with expectedSlotIndex=0 must return 0 (1P), NOT false-trigger 3 (4P)
        assertEquals(0, vision.detectActivePortraitSlot(frame1, previousFrame = null, expectedSlotIndex = 0))

        // Frame 2: static yellow on slot 3 unchanged, but slot 1 (2P) border oscillates brightly
        val frame2 = RgbImage(w, h, frame1.pixels.copyOf())
        val slot1 = CoordinateMapper.toPixelRect(vision.portraitSlotRect(1), w, h)
        for (y in slot1.top until slot1.bottom) {
            for (x in slot1.left until slot1.right) {
                val isBorder = (y - slot1.top) < 3 || (slot1.bottom - 1 - y) < 3 ||
                    (x - slot1.left) < 3 || (slot1.right - 1 - x) < 3
                if (isBorder) {
                    frame2.pixels[y * w + x] = argb(255, 255, 255)
                }
            }
        }
        // When expectedSlotIndex is provided, SS-ready pulsing on slot 1 must NOT hijack expectedSlotIndex!
        assertEquals(0, vision.detectActivePortraitSlot(frame2, previousFrame = frame1, expectedSlotIndex = 0))
        // When expectedSlotIndex is null, temporal border oscillation detects slot 1
        assertEquals(1, vision.detectActivePortraitSlot(frame2, previousFrame = frame1, expectedSlotIndex = null))
    }

    @Test
    fun directAllyVectorHasZeroDeflectionUnlessCardinalNudgeRequested() {
        val vision = CombatVision()
        val active = NormalizedPoint(0.10f, 0.40f)
        val ally = NormalizedPoint(0.70f, 0.40f) // pure horizontal (0°)
        val direct = vision.computeAimVector(
            activeUnit = active,
            targetAlly = ally,
            screenWidth = 540,
            screenHeight = 960,
            applyWallBounceGuard = false
        )
        assertEquals("Direct aim must have 0 deg deflection", 0.0, direct.launchAngleDeg, 0.05)

        val (nudgeUx, nudgeUy) = vision.clampUnitLaunchVector(
            direct.launchUx,
            direct.launchUy,
            CombatVision.STALLED_NUDGE_CARDINAL_DEG
        )
        var nudgeDeg = kotlin.math.atan2(-nudgeUy, nudgeUx) * 180.0 / Math.PI
        if (nudgeDeg < 0.0) nudgeDeg += 360.0
        assertEquals("Stalled cardinal nudge must tilt by 2.5 deg", 2.5, nudgeDeg, 0.1)
    }

    @Test
    fun fourPPixelSpaceStrictlyPicksClosestTeammateEvenWhenDistantAlliesAreCollinear() {
        val vision = CombatVision()
        // 4P at (0.75, 0.65); two distant allies collinear on an up-left ray: (0.55, 0.45) and (0.35, 0.25);
        // one closer off-ray ally at (0.70, 0.55). Strict closest-ally mode MUST pick offRayCloser!
        val active4P = NormalizedPoint(0.75f, 0.65f)
        val rayNear = NormalizedPoint(0.55f, 0.45f)
        val rayFar = NormalizedPoint(0.35f, 0.25f)
        val offRayCloser = NormalizedPoint(0.70f, 0.55f)
        val candidates = listOf(
            rayNear to 0.90f,
            rayFar to 0.88f,
            offRayCloser to 0.85f
        )
        for ((w, h) in listOf(540 to 960, 1080 to 2400)) {
            val chosen = vision.pickBest4PTarget(active4P, candidates, w, h)
            assertEquals(
                "On ${w}x${h} expected strictly closest ally ($offRayCloser), got $chosen",
                offRayCloser,
                chosen
            )
        }

        // Near-tie within 15px breaks tie by higher glyph confidence
        val tieA = NormalizedPoint(0.60f, 0.55f)
        val tieB = NormalizedPoint(0.605f, 0.555f)
        val chosenTie = vision.pickBest4PTarget(active4P, listOf(tieA to 0.72f, tieB to 0.94f), 540, 960)
        assertEquals(tieB, chosenTie)
    }

    @Test
    fun realFrameWithPortraitBarReturnsNullInsteadOfGlowFallbackWhenActiveBadgeMissing() {
        val vision = CombatVision()
        val w = 360
        val h = 640
        val frame = RgbImage(w, h, IntArray(w * h) { argb(35, 38, 42) })
        // Paint colorful high-contrast bottom portrait bar (y: 0.78..0.89) like real Monster Strike
        for (y in (h * 0.78f).toInt() until (h * 0.89f).toInt()) {
            for (x in (w * 0.02f).toInt() until (w * 0.76f).toInt()) {
                frame.pixels[y * w + x] = if (((x / 4) + (y / 4)) % 2 == 0) argb(240, 160, 25) else argb(30, 70, 210)
            }
        }
        // Draw bright glowing object + vivid object on playfield (would trigger detectGlowAndChromaAim if allowed)
        drawCircle(frame, 108, 416, 16, argb(255, 250, 120))
        drawCircle(frame, 259, 205, 16, argb(215, 45, 30))

        assertTrue("Bottom portrait bar should be recognized as real game frame", vision.hasRealBottomPortraitBar(frame))
        assertEquals(null, vision.computeAllyAim(frame, expectedSlotIndex = 0))
        assertEquals(null, vision.computeAllyAim(frame, expectedSlotIndex = null))
    }

    @Test
    fun missingActiveBadgeDoesNotReuseStaleCachedPositionAcrossRooms() {
        val vision = CombatVision()
        val blankRoom = RgbImage(540, 960, IntArray(540 * 960) { argb(40, 50, 40) })
        // Without any badge for slot 3 on the current room frame, computeAllyAim must return null
        // (never reusing a stale cached position from an earlier room).
        val aim = vision.computeAllyAim(blankRoom, expectedSlotIndex = 3)
        assertEquals(null, aim)
    }

    @Test
    fun twoPassHazeAdaptiveDetectorFindsBadgesUnderForestVolcanoAndFrozenBlizzard() {
        val vision = CombatVision()
        val clean = buildSyntheticBadgeFrame(bgR = 45, bgG = 50, bgB = 55)

        // Forest 28% green mist tint over playfield
        val forest = applyTintOverlay(clean, alpha = 0.28f, tintR = 110, tintG = 215, tintB = 95)
        val forestAim = vision.computeAllyAim(forest, expectedSlotIndex = 0)
        assertNotNull("Haze pass must locate badges under Forest green mist", forestAim)
        assertTrue(
            "Forest 1P->4P should aim right (~0 deg), got ${forestAim!!.launchAngleDeg}",
            forestAim.launchAngleDeg < 12.0 || forestAim.launchAngleDeg > 348.0
        )

        // Volcano 30% orange heat haze over playfield
        val volcano = applyTintOverlay(clean, alpha = 0.30f, tintR = 255, tintG = 115, tintB = 40)
        val volcanoAim = vision.computeAllyAim(volcano, expectedSlotIndex = 0)
        assertNotNull("Haze pass must locate badges under Volcano orange heat haze", volcanoAim)
        assertTrue(
            "Volcano 1P->4P should aim right (~0 deg), got ${volcanoAim!!.launchAngleDeg}",
            volcanoAim.launchAngleDeg < 12.0 || volcanoAim.launchAngleDeg > 348.0
        )

        // Frozen / Blizzard 45% icy cyan-white frost whiteout over playfield
        val frozen = applyTintOverlay(clean, alpha = 0.45f, tintR = 195, tintG = 232, tintB = 255)
        val frozenAim = vision.computeAllyAim(frozen, expectedSlotIndex = 0)
        assertNotNull("Haze pass must locate badges under Frozen/Blizzard whiteout", frozenAim)
        assertTrue(
            "Frozen 1P->4P should aim right (~0 deg), got ${frozenAim!!.launchAngleDeg}",
            frozenAim.launchAngleDeg < 12.0 || frozenAim.launchAngleDeg > 348.0
        )
    }

    @Test
    fun trimmedMotionSettlementIgnoresDriftingParticlesWhileBlockingFullArenaCombos() {
        val tracker = PlayfieldSettlementTracker()
        val w = 180
        val h = 320
        val base1 = RgbImage(w, h, IntArray(w * h) { argb(50, 55, 50) })
        val base2 = RgbImage(w, h, IntArray(w * h) { argb(50, 55, 50) })
        // Sprinkle drifting bright green leaves/snowflakes across ~10% of playfield blocks (mean ~8.8, trimmed70 ~0.0)
        for (y in 55 until 88) {
            for (x in 15 until 60) {
                base1.pixels[y * w + x] = argb(100, 230, 90)
            }
        }
        for (y in 125 until 158) {
            for (x in 110 until 155) {
                base2.pixels[y * w + x] = argb(100, 230, 90)
            }
        }

        tracker.update(base1)
        val particleDelta = tracker.update(base2)
        assertTrue(
            "Particle global mean should exceed 5.5 to exercise trimmed path, got $particleDelta",
            particleDelta > 5.5f
        )
        assertEquals(
            "70% trimmed settlement must treat drifting leaves/embers/snow as settled",
            1,
            tracker.consecutiveStillFrames
        )

        // Full-arena friendship combo flash (+65 across entire arena) MUST reset still frames to 0
        val comboFlash = RgbImage(w, h, IntArray(w * h) { argb(115, 120, 145) })
        tracker.update(comboFlash)
        assertEquals("Full-arena combo flash must reset consecutiveStillFrames", 0, tracker.consecutiveStillFrames)
    }

    @Test
    fun pickBest4PTargetChoosesClosestAllyInPixelSpaceOverHigherGlyphScore() {
        val cv = CombatVision()
        val active = NormalizedPoint(0.20f, 0.50f)
        // Candidate A is closer in true pixel space (540x960) with lower glyph confidence (0.45f).
        val closeLowerScore = NormalizedPoint(0.32f, 0.52f)
        // Candidate B is farther in pixel space with higher glyph confidence (0.98f).
        val farHigherScore = NormalizedPoint(0.82f, 0.25f)
        val chosen = cv.pickBest4PTarget(
            activePoint = active,
            candidates = listOf(farHigherScore to 0.98f, closeLowerScore to 0.45f),
            screenWidth = 540,
            screenHeight = 960
        )
        assertEquals(closeLowerScore, chosen)
    }

    private fun buildSyntheticBadgeFrame(bgR: Int, bgG: Int, bgB: Int): RgbImage {
        val w = 540
        val h = 960
        val pixels = IntArray(w * h) { argb(bgR, bgG, bgB) }
        val cv = CombatVision()
        val red = argb(225, 25, 25)
        val white = argb(250, 250, 250)
        val centersX = listOf(0.20f, 0.40f, 0.60f, 0.80f)
        val badgeTopY = (h * 0.62f).toInt()
        val bw = 48
        val bh = 18
        for (slot in 0 until 4) {
            val glyph = cv.defaultBadgeGlyph(slot)
            val x0 = (w * centersX[slot]).toInt() - bw / 2
            for (y in (badgeTopY - 2)..(badgeTopY + bh + 1)) {
                for (x in (x0 - 2)..(x0 + bw + 1)) {
                    if (x in 0 until w && y in 0 until h) pixels[y * w + x] = white
                }
            }
            for (gy in 0 until CombatVision.GLYPH_H) {
                val sy0 = badgeTopY + (gy * bh) / CombatVision.GLYPH_H
                val sy1 = badgeTopY + ((gy + 1) * bh) / CombatVision.GLYPH_H
                for (gx in 0 until CombatVision.GLYPH_W) {
                    if (glyph[gy * CombatVision.GLYPH_W + gx] > 0.5f) {
                        val sx0 = x0 + (gx * bw) / CombatVision.GLYPH_W
                        val sx1 = x0 + ((gx + 1) * bw) / CombatVision.GLYPH_W
                        for (sy in sy0 until sy1.coerceAtLeast(sy0 + 1)) {
                            for (sx in sx0 until sx1.coerceAtLeast(sx0 + 1)) {
                                if (sx in 0 until w && sy in 0 until h) pixels[sy * w + sx] = red
                            }
                        }
                    }
                }
            }
        }
        return RgbImage(w, h, pixels)
    }

    private fun applyTintOverlay(src: RgbImage, alpha: Float, tintR: Int, tintG: Int, tintB: Int): RgbImage {
        val inv = 1f - alpha
        val out = IntArray(src.pixels.size)
        for (i in src.pixels.indices) {
            val p = src.pixels[i]
            val r = (((p ushr 16) and 0xFF) * inv + tintR * alpha).toInt().coerceIn(0, 255)
            val g = (((p ushr 8) and 0xFF) * inv + tintG * alpha).toInt().coerceIn(0, 255)
            val b = ((p and 0xFF) * inv + tintB * alpha).toInt().coerceIn(0, 255)
            out[i] = argb(r, g, b)
        }
        return RgbImage(src.width, src.height, out)
    }

    private fun drawCircle(img: RgbImage, cx: Int, cy: Int, r: Int, color: Int) {
        val r2 = r * r
        for (y in (cy - r)..(cy + r)) {
            if (y !in 0 until img.height) continue
            for (x in (cx - r)..(cx + r)) {
                if (x !in 0 until img.width) continue
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy <= r2) {
                    img.pixels[y * img.width + x] = color
                }
            }
        }
    }
}
