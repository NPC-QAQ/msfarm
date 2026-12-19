package com.msfarmer.library.vision

import com.msfarmer.library.accessibility.AutoFarmAccessibilityService
import com.msfarmer.library.model.NormalizedPoint
import com.msfarmer.library.model.NormalizedRect
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

data class AllyAimResult(
    val activeUnit: NormalizedPoint,
    val targetAlly: NormalizedPoint,
    val launchAngleDeg: Double,
    val confidence: Float,
    val activeSlotIndex: Int = 0,
    val launchUx: Double = cos(launchAngleDeg * PI / 180.0),
    val launchUy: Double = -sin(launchAngleDeg * PI / 180.0)
)

data class SlingshotDragVector(
    val start: NormalizedPoint,
    val end: NormalizedPoint,
    val launchAngleDeg: Double,
    val launchUx: Double = cos(launchAngleDeg * PI / 180.0),
    val launchUy: Double = -sin(launchAngleDeg * PI / 180.0)
)

/**
 * Tracks playfield motion settlement over ROI (x: 0.05..0.95, y: 0.14..0.72) downscaled to ~120px wide.
 * Mean RGB delta is on the [0..255] scale:
 * - delta < STILL_DELTA_THRESHOLD (6.0f): increments consecutiveStillFrames
 * - delta >= STILL_DELTA_THRESHOLD: resets consecutiveStillFrames to 0
 */
class PlayfieldSettlementTracker(
    private val targetWidth: Int = 120,
    val stillDeltaThreshold: Float = CombatVision.STILL_DELTA_THRESHOLD
) {
    private var previousSample: IntArray? = null
    private var previousFrame: RgbImage? = null

    var consecutiveStillFrames: Int = 0
        private set

    var lastMotionDelta: Float = 255f
        private set

    fun lastFrame(): RgbImage? = previousFrame

    fun update(frame: RgbImage): Float {
        val sample = CombatVision.samplePlayfieldRgb(frame, targetWidth)
        val prev = previousSample
        previousSample = sample
        previousFrame = frame

        if (prev == null || prev.size != sample.size) {
            consecutiveStillFrames = 0
            lastMotionDelta = 255f
            return lastMotionDelta
        }

        val delta = CombatVision.meanRgbDelta255(prev, sample)
        lastMotionDelta = delta
        if (delta < stillDeltaThreshold) {
            consecutiveStillFrames++
        } else {
            consecutiveStillFrames = 0
        }
        return delta
    }

    fun reset(keepCurrentFrame: RgbImage? = null) {
        consecutiveStillFrames = 0
        lastMotionDelta = 255f
        if (keepCurrentFrame != null) {
            previousSample = CombatVision.samplePlayfieldRgb(keepCurrentFrame, targetWidth)
            previousFrame = keepCurrentFrame
        } else {
            previousSample = null
            previousFrame = null
        }
    }
}

/**
 * Pure-Kotlin combat playfield analyzer:
 * 1. Tracks active turn slot (0..3 for 1P..4P) using deterministic expectedSlot + optional
 *    multi-frame temporal portrait-border oscillation (never static yellow/orange brightness).
 * 2. Locates ally units via crimson-red + pure-white outlined "1st/2nd/3rd/4th" tags
 *    (falling back to glow + vivid chroma on synthetic/dark arenas).
 * 3. Guards computed launch angles at least 10° away from pure horizontal (0°/180°) and
 *    pure vertical (90°/270°) to prevent wall-bounce loops.
 * 4. Builds safe slingshot drag vectors pulling in the exact opposite direction inside
 *    x:[0.25..0.75], y:[0.45..0.68] (start) and end.y <= 0.80.
 */
class CombatVision {

    /**
     * Resolves the active portrait slot (0..3 for 1P..4P):
     * - If two consecutive frames are provided (`previousFrame != null`), checks temporal border
     *   oscillation across the 4 portrait slots (animated active-turn glow oscillates while static
     *   yellow/orange portraits do not).
     * - If only a single frame is available (e.g. offline replay), trusts `expectedSlotIndex`
     *   instead of static portrait color brightness.
     * - Only when both `previousFrame` and `expectedSlotIndex` are null (synthetic single-frame tests
     *   on dark backgrounds) falls back to high-contrast border glow.
     */
    fun detectActivePortraitSlot(
        frame: RgbImage,
        previousFrame: RgbImage? = null,
        expectedSlotIndex: Int? = null
    ): Int {
        // When deterministic team order (1P -> 2P -> 3P -> 4P) is known, ALWAYS trust it!
        // An SS-ready portrait ("OK!") pulses its golden border every frame even on other
        // characters' turns, so temporal border delta must NOT override expectedSlotIndex.
        if (expectedSlotIndex != null) {
            return expectedSlotIndex.coerceIn(0, 3)
        }

        if (previousFrame != null && previousFrame.width == frame.width && previousFrame.height == frame.height) {
            val deltas = FloatArray(4) { slot ->
                computePortraitBorderTemporalDelta(previousFrame, frame, slot)
            }
            var bestSlot = 0
            var bestDelta = -1f
            var secondDelta = -1f
            for (slot in 0 until 4) {
                val d = deltas[slot]
                if (d > bestDelta) {
                    secondDelta = bestDelta
                    bestDelta = d
                    bestSlot = slot
                } else if (d > secondDelta) {
                    secondDelta = d
                }
            }
            if (bestDelta >= TEMPORAL_BORDER_MIN_DELTA &&
                (secondDelta <= 0.5f || bestDelta >= secondDelta * 1.35f)
            ) {
                return bestSlot
            }
        }

        // Single-frame fallback without expectedSlotIndex (used by synthetic dark-background tests):
        // require a clear contrast gap over the second-brightest slot so static colorful art won't false-trigger.
        val glows = FloatArray(4) { slot -> computeStaticPortraitBorderGlow(frame, slot) }
        var bestSlot = 0
        var bestGlow = -1f
        var secondGlow = -1f
        for (slot in 0 until 4) {
            val g = glows[slot]
            if (g > bestGlow) {
                secondGlow = bestGlow
                bestGlow = g
                bestSlot = slot
            } else if (g > secondGlow) {
                secondGlow = g
            }
        }
        return if (bestGlow - secondGlow >= 0.25f) bestSlot else 0
    }

    private fun computePortraitBorderTemporalDelta(prev: RgbImage, curr: RgbImage, slot: Int): Float {
        val px = CoordinateMapper.toPixelRect(portraitSlotRect(slot), curr.width, curr.height)
        var sumDelta = 0f
        var count = 0
        for (y in px.top until px.bottom) {
            val isEdgeY = (y - px.top) < 3 || (px.bottom - 1 - y) < 3
            val rowOff = y * curr.width
            for (x in px.left until px.right) {
                val isEdgeX = (x - px.left) < 3 || (px.right - 1 - x) < 3
                if (!isEdgeY && !isEdgeX) continue
                val p1 = prev.pixels[rowOff + x]
                val p2 = curr.pixels[rowOff + x]
                val dr = abs(((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF))
                val dg = abs(((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF))
                val db = abs((p1 and 0xFF) - (p2 and 0xFF))
                sumDelta += (dr + dg + db) / 3f
                count++
            }
        }
        return if (count > 0) sumDelta / count else 0f
    }

    private fun computeStaticPortraitBorderGlow(frame: RgbImage, slot: Int): Float {
        val px = CoordinateMapper.toPixelRect(portraitSlotRect(slot), frame.width, frame.height)
        var borderScore = 0f
        var count = 0
        for (y in px.top until px.bottom) {
            val isEdgeY = (y - px.top) < 3 || (px.bottom - 1 - y) < 3
            val rowOff = y * frame.width
            for (x in px.left until px.right) {
                val isEdgeX = (x - px.left) < 3 || (px.right - 1 - x) < 3
                if (!isEdgeY && !isEdgeX) continue
                val p = frame.pixels[rowOff + x]
                val r = ((p ushr 16) and 0xFF) / 255f
                val g = ((p ushr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                val brightness = max(r, max(g, b))
                val sat = brightness - min(r, min(g, b))
                borderScore += brightness * 0.65f + sat * 0.35f
                count++
            }
        }
        return if (count > 0) borderScore / count else 0f
    }

    fun portraitSlotRect(slotIndex: Int): NormalizedRect {
        val idx = slotIndex.coerceIn(0, 3)
        // Real Monster Strike bottom portrait bar occupies x: 0.015..0.775, y: 0.775..0.892
        // (right side x > 0.78 holds the SS/Heart box and MENU button).
        val slotStride = 0.188f
        val left = 0.015f + idx * slotStride
        return NormalizedRect(
            left = left,
            top = 0.775f,
            right = (left + 0.182f).coerceAtMost(0.775f),
            bottom = 0.892f
        )
    }

    fun portraitTapPoint(slotIndex: Int): NormalizedPoint {
        val rect = portraitSlotRect(slotIndex)
        return NormalizedPoint(rect.centerX, rect.centerY)
    }

    /**
     * Computes mean RGB pixel delta on [0..255] over the playfield motion ROI (x: 0.05..0.95, y: 0.14..0.72),
     * downscaled to ~120px wide for speed.
     */
    fun computePlayfieldMotionDelta(prev: RgbImage, curr: RgbImage, targetWidth: Int = 120): Float {
        val s1 = samplePlayfieldRgb(prev, targetWidth)
        val s2 = samplePlayfieldRgb(curr, targetWidth)
        return meanRgbDelta255(s1, s2)
    }

    /**
     * Scans the playfield (x: 0.04..0.96, y: 0.14..0.735) to locate ally units:
     * 1. Primary (real-game): detects crimson-red + white-outlined "1st/2nd/3rd/4th" ally tags.
     *    When `expectedSlotIndex` (0..3) is provided and all 4 units are in initial horizontal
     *    formation, selects the matching slot as ACTIVE so SLOT and ACTIVE always agree.
     * 2. Fallback (synthetic/dark arenas): locates glowing active unit + vivid-chroma allies.
     * Applies `guardWallBounceAngle` so launch angles stay >= 10° away from pure H/V wall bounces.
     */
    fun computeAllyAim(frame: RgbImage, expectedSlotIndex: Int? = null): AllyAimResult? {
        val portraitAim = detectTeamOrderPortraitAim(frame, expectedSlotIndex)
        if (portraitAim != null) {
            // Direct team-order aim: use a gentle 3.5° micro-tilt only if within 3.5° of pure H/V
            // so straight-line shots (like 4th -> 1st vertically or 1st -> 4th horizontally) still
            // hit the ally dead-on without 12° off-target deflection or infinite 0° wall bounces.
            val rawDirect = computeAimVector(
                activeUnit = portraitAim.activeUnit,
                targetAlly = portraitAim.targetAlly,
                confidence = portraitAim.confidence,
                activeSlotIndex = portraitAim.activeSlotIndex,
                screenWidth = frame.width,
                screenHeight = frame.height,
                applyWallBounceGuard = false
            )
            val (ux, uy) = clampUnitLaunchVector(rawDirect.launchUx, rawDirect.launchUy, DIRECT_AIM_MIN_CARDINAL_DEG)
            var angleDeg = atan2(-uy, ux) * 180.0 / PI
            if (angleDeg < 0.0) angleDeg += 360.0
            return rawDirect.copy(launchAngleDeg = angleDeg, launchUx = ux, launchUy = uy)
        }
        val raw = detectAllyBadgesAim(frame, expectedSlotIndex) ?: detectGlowAndChromaAim(frame, expectedSlotIndex)
            ?: return null
        return computeAimVector(
            activeUnit = raw.activeUnit,
            targetAlly = raw.targetAlly,
            confidence = raw.confidence,
            activeSlotIndex = raw.activeSlotIndex,
            screenWidth = frame.width,
            screenHeight = frame.height,
            applyWallBounceGuard = true
        )
    }

    /**
     * Returns true when at least 2 red+white "1st/2nd/3rd/4th" ally badges are visible on the playfield.
     * Used to block Turn 1 from firing during the Battle 1 intro title banner before units/enemies spawn.
     */
    fun hasPlayfieldAllyBadges(frame: RgbImage): Boolean = detectRawAllyBadgeCenters(frame).size >= 2

    /**
     * Team-Order Portrait-to-Playfield Matcher (Scale- & Pose-Invariant):
     * 1. Locates playfield units via red+white "1st/2nd/3rd/4th" badges (and if only 3 badges are
     *    visible because the active unit hides its badge, finds the 4th unit by matching the missing
     *    slot's bottom portrait color histogram across the playfield).
     * 2. Computes 4x4x4 (64-bin) RGB color histograms for the 4 bottom team portraits (1P..4P) and
     *    each playfield unit, then solves the exact 1-to-1 assignment (4! = 24 permutations) so each
     *    playfield unit is accurately labeled 1P, 2P, 3P, or 4P even after scattering!
     * 3. Applies the user's exact targeting policy:
     *    - On 1P/2P/3P's turn (slot 0..2): ALWAYS aim directly at 4P (slot 3)!
     *    - On 4P's turn (slot 3): aim at a random 1P..3P teammate (slot 0..2)!
     */
    internal fun detectTeamOrderPortraitAim(frame: RgbImage, expectedSlotIndex: Int?): AllyAimResult? {
        if (frame.width < 120 || frame.height < 200) return null

        // Build 64-bin RGB color histograms for bottom 4 team portraits (reject synthetic blank frames)
        val portraitHists = Array(4) { slot -> extractPortraitColorHist(frame, slot) }
        if (portraitHists.any { it == null }) return null
        val pHists = Array(4) { portraitHists[it]!! }

        // Detect playfield units from red+white "1st/2nd/3rd/4th" badges
        val badgeCenters = detectRawAllyBadgeCenters(frame)
        if (badgeCenters.size < 2) return null

        data class FieldUnit(
            val normX: Float,
            val normY: Float,
            val hasBadge: Boolean,
            val hist: FloatArray
        )

        val units = badgeCenters.map { (bx, by) ->
            val uy = (by + 0.042f).coerceIn(PLAYFIELD_ROI.top, PLAYFIELD_ROI.bottom)
            FieldUnit(bx, uy, hasBadge = true, hist = extractCircleColorHist(frame, bx, uy, 0.036f))
        }.toMutableList()

        val expected = (expectedSlotIndex ?: 0).coerceIn(0, 3)

        // When all 4 units are in initial horizontal formation (Turn 1), left-to-right IS 1P..4P!
        val ySpread = units.maxOf { it.normY } - units.minOf { it.normY }
        val slotToUnit: Map<Int, FieldUnit> = if (units.size == 4 && ySpread <= 0.08f) {
            val sorted = units.sortedBy { it.normX }
            (0..3).associateWith { sorted[it] }
        } else {
            // If only 3 badges are visible (because Monster Strike hides the badge on the active unit),
            // find the missing active unit on the playfield using the active slot's portrait histogram!
            if (units.size == 3) {
                val missingSlot = inferMissingSlotFromBadges(units.map { it.hist }, pHists, expected)
                val foundActive = findUnitByColorHistogram(frame, pHists[missingSlot], units.map { it.normX to it.normY })
                if (foundActive != null) {
                    units.add(
                        FieldUnit(
                            normX = foundActive.first,
                            normY = foundActive.second,
                            hasBadge = false,
                            hist = extractCircleColorHist(frame, foundActive.first, foundActive.second, 0.036f)
                        )
                    )
                }
            }
            assignUnitsToTeamSlots(units.map { it.hist }, pHists).mapValues { (_, uIdx) -> units[uIdx] }
        }

        // Always trust deterministic team order (expectedSlotIndex) — NEVER let a histogram
        // guess on an occluded unit override which character's turn it actually is!
        val activeSlot = expected
        val activeUnit = slotToUnit[activeSlot] ?: return null

        // Team-Order Targeting Policy:
        // - On 1P/2P/3P's turn (slot 0..2): ALWAYS aim directly at 4P (slot 3)!
        // - On 4P's turn (slot 3): aim at a random 1P..3P teammate (slot 0..2)!
        val slot4Unit = slotToUnit[3]
        val team123Units = (0..2).mapNotNull { s ->
            val u = slotToUnit[s] ?: return@mapNotNull null
            if (s == activeSlot) return@mapNotNull null
            val dist = hypot((u.normX - activeUnit.normX).toDouble(), (u.normY - activeUnit.normY).toDouble())
            if (dist >= 0.06) u else null
        }

        val targetUnit: FieldUnit = when {
            activeSlot in 0..2 &&
                slot4Unit != null &&
                hypot((slot4Unit.normX - activeUnit.normX).toDouble(), (slot4Unit.normY - activeUnit.normY).toDouble()) >= 0.06 -> {
                slot4Unit
            }
            activeSlot == 3 && team123Units.isNotEmpty() -> {
                team123Units[Random.nextInt(team123Units.size)]
            }
            else -> {
                // Fallback: nearest distant teammate
                slotToUnit.entries
                    .filter { (s, u) ->
                        s != activeSlot &&
                            hypot((u.normX - activeUnit.normX).toDouble(), (u.normY - activeUnit.normY).toDouble()) >= 0.06
                    }
                    .minByOrNull { (_, u) ->
                        hypot((u.normX - activeUnit.normX).toDouble(), (u.normY - activeUnit.normY).toDouble())
                    }?.value ?: return null
            }
        }

        val sim = cosineSimilarity(activeUnit.hist, pHists[activeSlot])
        val confidence = (0.70f + 0.30f * sim.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        return computeAimVector(
            activeUnit = NormalizedPoint(activeUnit.normX, activeUnit.normY),
            targetAlly = NormalizedPoint(targetUnit.normX, targetUnit.normY),
            confidence = confidence,
            activeSlotIndex = activeSlot
        )
    }

    private fun extractPortraitColorHist(frame: RgbImage, slotIndex: Int): FloatArray? {
        val slotLeft = 0.020f + slotIndex * 0.192f
        val roi = NormalizedRect(
            left = (slotLeft + 0.038f).coerceIn(0f, 0.95f),
            top = 0.792f,
            right = (slotLeft + 0.168f).coerceIn(0.05f, 1f),
            bottom = 0.860f
        )
        val rect = CoordinateMapper.toPixelRect(roi, frame.width, frame.height)
        if (rect.width < 6 || rect.height < 6) return null
        val hist = FloatArray(64)
        var nonDarkCount = 0
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var cnt = 0
        val step = max(1, rect.width / 24)
        var y = rect.top
        while (y < rect.bottom) {
            val rowOff = y * frame.width
            var x = rect.left
            while (x < rect.right) {
                val p = frame.pixels[rowOff + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                sumR += r; sumG += g; sumB += b; cnt++
                if (r + g + b > 60) nonDarkCount++
                val bin = ((r ushr 6) shl 4) or ((g ushr 6) shl 2) or (b ushr 6)
                hist[bin] += 1f
                x += step
            }
            y += step
        }
        // Reject blank/uniform synthetic frames (so synthetic unit tests fall back cleanly)
        if (cnt == 0 || nonDarkCount < cnt / 4) return null
        val mr = sumR / cnt; val mg = sumG / cnt; val mb = sumB / cnt
        var varSum = 0.0
        y = rect.top
        while (y < rect.bottom) {
            val rowOff = y * frame.width
            var x = rect.left
            while (x < rect.right) {
                val p = frame.pixels[rowOff + x]
                val dr = ((p ushr 16) and 0xFF) - mr
                val dg = ((p ushr 8) and 0xFF) - mg
                val db = (p and 0xFF) - mb
                varSum += dr * dr + dg * dg + db * db
                x += step * 2
            }
            y += step * 2
        }
        if (varSum / max(1, cnt / 4) < 350.0) return null
        normalizeHistogram(hist)
        return hist
    }

    private fun extractCircleColorHist(frame: RgbImage, normX: Float, normY: Float, radiusNormX: Float): FloatArray {
        val cx = (normX * frame.width).roundToInt()
        val cy = (normY * frame.height).roundToInt()
        val rx = max(6, (radiusNormX * frame.width).roundToInt())
        val ry = rx
        val x0 = (cx - rx).coerceAtLeast(0)
        val x1 = (cx + rx).coerceAtMost(frame.width - 1)
        val y0 = (cy - ry).coerceAtLeast(0)
        val y1 = (cy + ry).coerceAtMost(frame.height - 1)
        val hist = FloatArray(64)
        val step = max(1, rx / 10)
        var y = y0
        while (y <= y1) {
            val rowOff = y * frame.width
            var x = x0
            while (x <= x1) {
                val p = frame.pixels[rowOff + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val bin = ((r ushr 6) shl 4) or ((g ushr 6) shl 2) or (b ushr 6)
                hist[bin] += 1f
                x += step
            }
            y += step
        }
        normalizeHistogram(hist)
        return hist
    }

    private fun normalizeHistogram(hist: FloatArray) {
        var sq = 0.0
        for (v in hist) sq += v * v
        val norm = sqrt(sq).toFloat()
        if (norm > 1e-6f) {
            for (i in hist.indices) hist[i] /= norm
        }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        for (i in a.indices) dot += a[i] * b[i]
        return dot
    }

    /**
     * Exact maximum-weight 1-to-1 assignment between detected playfield units (size 2..4)
     * and team portrait slots (0..3) over all valid permutations (at most 24).
     */
    private fun assignUnitsToTeamSlots(
        unitHists: List<FloatArray>,
        portraitHists: Array<FloatArray>
    ): Map<Int, Int> {
        val n = unitHists.size.coerceAtMost(4)
        val sim = Array(4) { s -> FloatArray(n) { u -> cosineSimilarity(portraitHists[s], unitHists[u]) } }

        var bestScore = -1f
        var bestAssign: Map<Int, Int> = emptyMap()

        fun dfs(uIdx: Int, usedSlotsMask: Int, acc: Float, cur: MutableMap<Int, Int>) {
            if (uIdx == n) {
                if (acc > bestScore) {
                    bestScore = acc
                    bestAssign = cur.toMap()
                }
                return
            }
            for (s in 0 until 4) {
                if ((usedSlotsMask and (1 shl s)) != 0) continue
                cur[s] = uIdx
                dfs(uIdx + 1, usedSlotsMask or (1 shl s), acc + sim[s][uIdx], cur)
                cur.remove(s)
            }
        }
        dfs(0, 0, 0f, mutableMapOf())
        return bestAssign
    }

    private fun inferMissingSlotFromBadges(
        badgeUnitHists: List<FloatArray>,
        portraitHists: Array<FloatArray>,
        expectedSlot: Int
    ): Int {
        val assigned = assignUnitsToTeamSlots(badgeUnitHists, portraitHists)
        val missing = (0..3).firstOrNull { it !in assigned }
        return missing ?: expectedSlot
    }

    private fun findUnitByColorHistogram(
        frame: RgbImage,
        targetHist: FloatArray,
        existingUnits: List<Pair<Float, Float>>
    ): Pair<Float, Float>? {
        val playRect = CoordinateMapper.toPixelRect(PLAYFIELD_ROI, frame.width, frame.height)
        val cols = 12
        val rows = 14
        // Strict threshold (>= 0.72) + non-uniform sprite contrast check prevents locking onto
        // empty ice/sand floor tiles or enemies when a teammate's badge is occluded.
        var bestScore = 0.72f
        var bestPt: Pair<Float, Float>? = null
        for (gy in 0 until rows) {
            val ny = (playRect.top + (gy + 0.5f) * playRect.height / rows) / frame.height.toFloat()
            for (gx in 0 until cols) {
                val nx = (playRect.left + (gx + 0.5f) * playRect.width / cols) / frame.width.toFloat()
                val tooClose = existingUnits.any { (ex, ey) ->
                    hypot((ex - nx).toDouble(), (ey - ny).toDouble()) < 0.08
                }
                if (tooClose) continue
                val h = extractCircleColorHist(frame, nx, ny, 0.034f)
                val s = cosineSimilarity(h, targetHist)
                if (s > bestScore) {
                    bestScore = s
                    bestPt = nx to ny
                }
            }
        }
        return bestPt
    }

    private fun detectRawAllyBadgeCenters(frame: RgbImage): List<Pair<Float, Float>> {
        val playfield = CoordinateMapper.toPixelRect(PLAYFIELD_ROI, frame.width, frame.height)
        val cellW = (playfield.width / GRID_COLS).coerceAtLeast(4)
        val cellH = (playfield.height / GRID_ROWS).coerceAtLeast(4)
        val offsetPx = max(1, (frame.width / 270f).toInt())

        data class RawCell(val nx: Float, val ny: Float, val count: Int)
        val cells = mutableListOf<RawCell>()
        for (gy in 0 until GRID_ROWS) {
            val cy0 = (playfield.top + gy * cellH).coerceAtLeast(offsetPx)
            val cy1 = (playfield.top + (gy + 1) * cellH).coerceAtMost(min(playfield.bottom, frame.height - offsetPx))
            for (gx in 0 until GRID_COLS) {
                val cx0 = (playfield.left + gx * cellW).coerceAtLeast(offsetPx)
                val cx1 = (playfield.left + (gx + 1) * cellW).coerceAtMost(min(playfield.right, frame.width - offsetPx))
                var outlinedRed = 0
                var sumX = 0L
                var sumY = 0L
                var minRedX = Int.MAX_VALUE
                var maxRedX = Int.MIN_VALUE
                for (y in cy0 until cy1) {
                    val rowOff = y * frame.width
                    for (x in cx0 until cx1) {
                        if (isBadgeRed(frame.pixels[rowOff + x])) {
                            val hasWhite =
                                isBadgeWhite(frame.pixels[rowOff + x - offsetPx]) ||
                                    isBadgeWhite(frame.pixels[rowOff + x + offsetPx]) ||
                                    isBadgeWhite(frame.pixels[(y - offsetPx) * frame.width + x]) ||
                                    isBadgeWhite(frame.pixels[(y + offsetPx) * frame.width + x])
                            if (hasWhite) {
                                outlinedRed++
                                sumX += x
                                sumY += y
                                if (x < minRedX) minRedX = x
                                if (x > maxRedX) maxRedX = x
                            }
                        }
                    }
                }
                val minEdges = max(4, (cellW * cellH) / 100)
                // Reject narrow vertical red digits (like enemy countdown "1", width ~10-15px);
                // genuine "1st/2nd/3rd/4th" tags span horizontally across >= 3.2% of frame width.
                val spanX = if (maxRedX >= minRedX) (maxRedX - minRedX + 1) else 0
                val minSpanX = max(8, (frame.width * 0.032f).toInt())
                if (outlinedRed >= minEdges && spanX >= minSpanX) {
                    // Sub-cell pixel centroid of actual red+white badge pixels (eliminates ±25px grid snap!)
                    val nx = (sumX.toFloat() / outlinedRed / frame.width).coerceIn(0f, 1f)
                    val ny = (sumY.toFloat() / outlinedRed / frame.height).coerceIn(0f, 1f)
                    cells.add(RawCell(nx, ny, outlinedRed))
                }
            }
        }
        // Weighted-centroid NMS: merge adjacent cells belonging to the same badge instead of snapping
        data class Cluster(var sumX: Double, var sumY: Double, var weight: Double) {
            val nx: Float get() = (sumX / weight).toFloat()
            val ny: Float get() = (sumY / weight).toFloat()
        }
        val clusters = mutableListOf<Cluster>()
        for (cand in cells.sortedByDescending { it.count }) {
            val match = clusters.firstOrNull { cl ->
                hypot((cl.nx - cand.nx).toDouble(), (cl.ny - cand.ny).toDouble()) < 0.11
            }
            if (match != null) {
                match.sumX += cand.nx * cand.count
                match.sumY += cand.ny * cand.count
                match.weight += cand.count
            } else if (clusters.size < 4) {
                clusters.add(Cluster(cand.nx * cand.count.toDouble(), cand.ny * cand.count.toDouble(), cand.count.toDouble()))
            }
        }
        return clusters.map { it.nx to it.ny }
    }

    private fun detectAllyBadgesAim(frame: RgbImage, expectedSlotIndex: Int?): AllyAimResult? {
        val playfield = CoordinateMapper.toPixelRect(PLAYFIELD_ROI, frame.width, frame.height)
        val cellW = (playfield.width / GRID_COLS).coerceAtLeast(4)
        val cellH = (playfield.height / GRID_ROWS).coerceAtLeast(4)
        val offsetPx = max(1, (frame.width / 270f).toInt())

        data class BadgeCell(
            val normX: Float,
            val normY: Float,
            val edgeCount: Int
        )

        val cells = mutableListOf<BadgeCell>()
        for (gy in 0 until GRID_ROWS) {
            val cy0 = (playfield.top + gy * cellH).coerceAtLeast(offsetPx)
            val cy1 = (playfield.top + (gy + 1) * cellH).coerceAtMost(min(playfield.bottom, frame.height - offsetPx))
            for (gx in 0 until GRID_COLS) {
                val cx0 = (playfield.left + gx * cellW).coerceAtLeast(offsetPx)
                val cx1 = (playfield.left + (gx + 1) * cellW).coerceAtMost(min(playfield.right, frame.width - offsetPx))

                var outlinedRed = 0
                for (y in cy0 until cy1) {
                    val rowOff = y * frame.width
                    for (x in cx0 until cx1) {
                        if (isBadgeRed(frame.pixels[rowOff + x])) {
                            val hasWhiteOutline =
                                isBadgeWhite(frame.pixels[rowOff + x - offsetPx]) ||
                                    isBadgeWhite(frame.pixels[rowOff + x + offsetPx]) ||
                                    isBadgeWhite(frame.pixels[(y - offsetPx) * frame.width + x]) ||
                                    isBadgeWhite(frame.pixels[(y + offsetPx) * frame.width + x])
                            if (hasWhiteOutline) {
                                outlinedRed++
                            }
                        }
                    }
                }

                val minEdges = max(4, (cellW * cellH) / 100)
                if (outlinedRed >= minEdges) {
                    val normX = ((cx0 + cx1) * 0.5f / frame.width).coerceIn(0f, 1f)
                    // Shift Y slightly down (+0.04) from the "1st/2nd/3rd/4th" tag to the unit sprite center
                    val normY = (((cy0 + cy1) * 0.5f / frame.height) + 0.04f).coerceIn(0f, PLAYFIELD_ROI.bottom)
                    cells.add(BadgeCell(normX, normY, outlinedRed))
                }
            }
        }

        if (cells.size < 2) return null

        // Non-maximum suppression: merge adjacent cells belonging to the same unit tag
        val units = mutableListOf<BadgeCell>()
        for (cand in cells.sortedByDescending { it.edgeCount }) {
            val tooClose = units.any { existing ->
                hypot((existing.normX - cand.normX).toDouble(), (existing.normY - cand.normY).toDouble()) < 0.11
            }
            if (!tooClose) {
                units.add(cand)
                if (units.size >= 4) break
            }
        }

        if (units.size < 2) return null

        // Pick active unit consistently with expectedSlotIndex when in initial horizontal formation
        val slotIdx = (expectedSlotIndex ?: 0).coerceIn(0, 3)
        val ySpread = (units.maxOf { it.normY } - units.minOf { it.normY })
        val active = if (expectedSlotIndex != null && units.size == 4 && ySpread <= 0.08f) {
            units.sortedBy { it.normX }[slotIdx]
        } else {
            units.first()
        }
        // Prefer allies separated by at least 0.08 from active so stacked units don't force FALLBACK
        val distantAllies = units.filter { cand ->
            cand !== active &&
                hypot((cand.normX - active.normX).toDouble(), (cand.normY - active.normY).toDouble()) >= 0.08
        }
        val allies = if (distantAllies.isNotEmpty()) distantAllies else units.filter { it !== active }
        if (allies.isEmpty()) return null

        // Aim DIRECTLY at a real ally (never the empty-space centroid of scattered allies!).
        // Prefer an ally whose ray from `active` also passes near a 2nd ally (double-bump),
        // breaking ties by nearest distance to `active`.
        val bestAlly = allies.maxByOrNull { cand ->
            val dx = (cand.normX - active.normX).toDouble()
            val dy = (cand.normY - active.normY).toDouble()
            val dist = hypot(dx, dy).coerceAtLeast(1e-4)
            val ux = dx / dist
            val uy = dy / dist
            val collinearBonus = allies.count { other ->
                if (other === cand) return@count false
                val odx = (other.normX - active.normX).toDouble()
                val ody = (other.normY - active.normY).toDouble()
                val proj = odx * ux + ody * uy
                val perp = abs(odx * (-uy) + ody * ux)
                proj > 0.04 && perp < 0.095
            }
            collinearBonus * 10.0 - dist
        } ?: allies.first()

        val confidence = min(1f, (units.size / 4f) * 0.6f + min(0.4f, active.edgeCount / 60f))
        return computeAimVector(
            activeUnit = NormalizedPoint(active.normX, active.normY),
            targetAlly = NormalizedPoint(bestAlly.normX, bestAlly.normY),
            confidence = confidence,
            activeSlotIndex = slotIdx
        )
    }

    private fun isBadgeRed(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r > 155 && g < 85 && b < 85 && (r - max(g, b)) > 90
    }

    private fun isBadgeWhite(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        // Allow slight warm/cool anti-aliasing from colored arena floors while still rejecting yellow sand/auras
        return mn > 195 && (mx - mn) < 48
    }

    private fun detectGlowAndChromaAim(frame: RgbImage, expectedSlotIndex: Int?): AllyAimResult? {
        val playfield = CoordinateMapper.toPixelRect(PLAYFIELD_ROI, frame.width, frame.height)
        val cellW = (playfield.width / GRID_COLS).coerceAtLeast(4)
        val cellH = (playfield.height / GRID_ROWS).coerceAtLeast(4)

        data class Candidate(
            val normX: Float,
            val normY: Float,
            val glowScore: Float,
            val allyScore: Float
        )

        val candidates = mutableListOf<Candidate>()

        for (gy in 0 until GRID_ROWS) {
            val cy0 = playfield.top + gy * cellH
            val cy1 = (cy0 + cellH).coerceAtMost(playfield.bottom)
            for (gx in 0 until GRID_COLS) {
                val cx0 = playfield.left + gx * cellW
                val cx1 = (cx0 + cellW).coerceAtMost(playfield.right)

                var brightGlowCount = 0
                var vividChromaCount = 0
                var total = 0

                for (y in cy0 until cy1) {
                    val rowOff = y * frame.width
                    for (x in cx0 until cx1) {
                        val p = frame.pixels[rowOff + x]
                        val r = ((p ushr 16) and 0xFF) / 255f
                        val g = ((p ushr 8) and 0xFF) / 255f
                        val b = (p and 0xFF) / 255f
                        val maxC = max(r, max(g, b))
                        val minC = min(r, min(g, b))
                        val chroma = maxC - minC
                        val luma = 0.299f * r + 0.587f * g + 0.114f * b

                        // Active unit emits a high-luminance colored glow ring (reject neutral white/gray stone tiles)
                        if (maxC > 0.85f && luma > 0.72f && chroma > 0.15f) {
                            brightGlowCount++
                        }
                        // Ally circular icons have vivid saturation compared to muted arena floor
                        if (chroma > 0.35f && maxC > 0.45f) {
                            vividChromaCount++
                        }
                        total++
                    }
                }

                if (total == 0) continue
                val glowRatio = brightGlowCount.toFloat() / total
                val allyRatio = vividChromaCount.toFloat() / total
                if (glowRatio > 0.14f || allyRatio > 0.22f) {
                    val normX = ((cx0 + cx1) * 0.5f / frame.width).coerceIn(0f, 1f)
                    val normY = ((cy0 + cy1) * 0.5f / frame.height).coerceIn(0f, 1f)
                    candidates.add(Candidate(normX, normY, glowRatio, allyRatio))
                }
            }
        }

        if (candidates.size < 2) return null

        val active = candidates.maxByOrNull { it.glowScore } ?: return null
        if (active.glowScore < 0.14f) return null

        val allies = candidates
            .filter { cand ->
                cand.allyScore >= 0.22f &&
                    hypot((cand.normX - active.normX).toDouble(), (cand.normY - active.normY).toDouble()) >= 0.08
            }
            .sortedByDescending { it.allyScore }
            .take(3)

        if (allies.isEmpty()) return null

        val totalWeight = allies.sumOf { it.allyScore.toDouble() }.coerceAtLeast(1e-5)
        val targetX = (allies.sumOf { it.normX * it.allyScore.toDouble() } / totalWeight).toFloat()
        val targetY = (allies.sumOf { it.normY * it.allyScore.toDouble() } / totalWeight).toFloat()

        return computeAimVector(
            activeUnit = NormalizedPoint(active.normX, active.normY),
            targetAlly = NormalizedPoint(targetX, targetY),
            confidence = min(1f, (active.glowScore + allies.first().allyScore) * 0.9f),
            activeSlotIndex = (expectedSlotIndex ?: 0).coerceIn(0, 3)
        )
    }

    /**
     * Pure pixel-space geometric helper: computes launch unit vector `(ux, uy)` in screen coords
     * (`+X` right, `+Y` down) from `activeUnit -> targetAlly` using actual pixel dimensions
     * (`screenWidth x screenHeight`) so aspect ratio (9:16, 9:20, etc.) NEVER distorts angles.
     * Launch angle convention: 0° = right, 90° = up, 180° = left, 270° = down.
     */
    fun computeAimVector(
        activeUnit: NormalizedPoint,
        targetAlly: NormalizedPoint,
        confidence: Float = 1f,
        activeSlotIndex: Int = 0,
        screenWidth: Int = 540,
        screenHeight: Int = 960,
        applyWallBounceGuard: Boolean = false
    ): AllyAimResult {
        val w = screenWidth.coerceAtLeast(1).toDouble()
        val h = screenHeight.coerceAtLeast(1).toDouble()
        val vxPx = (targetAlly.x - activeUnit.x).toDouble() * w
        val vyPx = (targetAlly.y - activeUnit.y).toDouble() * h
        val len = hypot(vxPx, vyPx).coerceAtLeast(1e-6)
        var ux = vxPx / len
        var uy = vyPx / len

        if (applyWallBounceGuard) {
            val guarded = clampUnitLaunchVector(ux, uy)
            ux = guarded.first
            uy = guarded.second
        }

        // Convert screen-space unit vector (+X right, +Y down) to human-readable angle (0°=right, 90°=up)
        var angleDeg = atan2(-uy, ux) * 180.0 / PI
        if (angleDeg < 0.0) angleDeg += 360.0
        return AllyAimResult(
            activeUnit = activeUnit,
            targetAlly = targetAlly,
            launchAngleDeg = angleDeg,
            confidence = confidence,
            activeSlotIndex = activeSlotIndex,
            launchUx = ux,
            launchUy = uy
        )
    }

    /**
     * Clamps a screen-space unit launch vector `(ux, uy)` (`+X` right, `+Y` down) so that
     * `|uy| >= sin(12°)` and `|ux| >= sin(12°)` — preventing pure horizontal/vertical wall-bounce loops.
     * Near-horizontal shots bias `uy` slightly upward (`-sin(12°)`) so the unit sweeps into enemies.
     */
    fun clampUnitLaunchVector(uxIn: Double, uyIn: Double, minDeg: Double = HORIZONTAL_TILT_DEG): Pair<Double, Double> {
        val len0 = hypot(uxIn, uyIn)
        if (len0 < 1e-9) return cos(minDeg * PI / 180.0) to -sin(minDeg * PI / 180.0)
        var ux = uxIn / len0
        var uy = uyIn / len0
        val minSin = sin(minDeg * PI / 180.0)

        if (abs(uy) < minSin) {
            // Bias near-horizontal shots upward (negative Y in screen space)
            uy = if (uy <= 0.08) -minSin else minSin
            val magX = kotlin.math.sqrt((1.0 - uy * uy).coerceAtLeast(0.0))
            ux = if (ux >= 0.0) magX else -magX
        }
        if (abs(ux) < minSin) {
            ux = if (ux >= 0.0) minSin else -minSin
            val magY = kotlin.math.sqrt((1.0 - ux * ux).coerceAtLeast(0.0))
            uy = if (uy >= 0.0) magY else -magY
        }
        val norm = hypot(ux, uy).coerceAtLeast(1e-9)
        return (ux / norm) to (uy / norm)
    }

    /**
     * Guards against pure horizontal (0°, 180°) and pure vertical (90°, 270°) wall-bounce loops
     * by clamping in unit-vector space (`|ux| >= sin(12°)` and `|uy| >= sin(12°)`).
     */
    fun guardWallBounceAngle(
        angleDeg: Double,
        minOffsetDeg: Double = MIN_CARDINAL_OFFSET_DEG,
        tiltDeg: Double = HORIZONTAL_TILT_DEG
    ): Double {
        val rad = angleDeg * PI / 180.0
        val (ux, uy) = clampUnitLaunchVector(cos(rad), -sin(rad), max(minOffsetDeg, tiltDeg))
        var out = atan2(-uy, ux) * 180.0 / PI
        if (out < 0.0) out += 360.0
        return out
    }

    /**
     * Builds an aspect-ratio-true slingshot drag directly from pixel-space `active -> target` points.
     * Both `dx` and `dy` are scaled by the exact same pixel length `pullPx = screenHeight * pullHeightFraction`,
     * and if screen bounds clamp the end point, `pullPx` is scaled uniformly along `(-ux, -uy)` so the
     * launch angle is NEVER distorted.
     */
    fun buildSafeSlingshotFromPoints(
        activeUnit: NormalizedPoint,
        targetAlly: NormalizedPoint,
        screenWidth: Int,
        screenHeight: Int,
        startX: Float = 0.50f,
        startY: Float = 0.52f,
        pullHeightFraction: Float = DEFAULT_PULL_HEIGHT_FRACTION
    ): SlingshotDragVector {
        val aim = computeAimVector(
            activeUnit = activeUnit,
            targetAlly = targetAlly,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            applyWallBounceGuard = true
        )
        return buildSafeSlingshotForUnitVector(
            ux = aim.launchUx,
            uy = aim.launchUy,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            startX = startX,
            startY = startY,
            pullHeightFraction = pullHeightFraction
        )
    }

    /**
     * Converts a desired launch angle (0°=right, 90°=up, 180°=left, 270°=down) into an
     * aspect-ratio-true slingshot drag pulling in the EXACT OPPOSITE direction in pixel space.
     */
    fun buildSafeSlingshotForLaunchAngle(
        launchAngleDeg: Double,
        startX: Float = 0.50f,
        startY: Float = 0.52f,
        pullDistance: Float = DEFAULT_PULL_HEIGHT_FRACTION,
        screenWidth: Int = 540,
        screenHeight: Int = 960
    ): SlingshotDragVector {
        val rad = launchAngleDeg * PI / 180.0
        val (ux, uy) = clampUnitLaunchVector(cos(rad), -sin(rad))
        return buildSafeSlingshotForUnitVector(
            ux = ux,
            uy = uy,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            startX = startX,
            startY = startY,
            pullHeightFraction = pullDistance
        )
    }

    internal fun buildSafeSlingshotForUnitVector(
        ux: Double,
        uy: Double,
        screenWidth: Int,
        screenHeight: Int,
        startX: Float,
        startY: Float,
        pullHeightFraction: Float
    ): SlingshotDragVector {
        val w = screenWidth.coerceAtLeast(1).toDouble()
        val h = screenHeight.coerceAtLeast(1).toDouble()

        val safeStartX = startX.coerceIn(0.30f, 0.70f)
        val safeStartY = startY.coerceIn(0.45f, 0.68f)
        val sxPx = safeStartX.toDouble() * w
        val syPx = safeStartY.toDouble() * h

        // Pull vector is exact opposite of screen-space launch unit vector: (-ux, -uy)
        val pullUx = -ux
        val pullUy = -uy
        var pullPx = h * pullHeightFraction.coerceIn(0.14f, 0.26f).toDouble()

        // Uniformly shrink pullPx if needed to stay within safe bounds WITHOUT distorting the angle
        val minX = w * 0.08
        val maxX = w * 0.92
        val minY = h * 0.16
        val maxY = h * AutoFarmAccessibilityService.MAX_SAFE_COMBAT_Y.toDouble()

        if (pullUx < -1e-6) {
            pullPx = min(pullPx, (minX - sxPx) / pullUx)
        } else if (pullUx > 1e-6) {
            pullPx = min(pullPx, (maxX - sxPx) / pullUx)
        }
        if (pullUy < -1e-6) {
            pullPx = min(pullPx, (minY - syPx) / pullUy)
        } else if (pullUy > 1e-6) {
            pullPx = min(pullPx, (maxY - syPx) / pullUy)
        }
        pullPx = pullPx.coerceAtLeast(12.0)

        val exPx = (sxPx + pullUx * pullPx).coerceIn(minX, maxX)
        val eyPx = (syPx + pullUy * pullPx).coerceIn(minY, maxY)

        var angleDeg = atan2(-uy, ux) * 180.0 / PI
        if (angleDeg < 0.0) angleDeg += 360.0

        return SlingshotDragVector(
            start = NormalizedPoint((sxPx / w).toFloat().coerceIn(0f, 1f), (syPx / h).toFloat().coerceIn(0f, 1f)),
            end = NormalizedPoint((exPx / w).toFloat().coerceIn(0f, 1f), (eyPx / h).toFloat().coerceIn(0f, 1f)),
            launchAngleDeg = angleDeg,
            launchUx = ux,
            launchUy = uy
        )
    }

    companion object {
        val PLAYFIELD_ROI = NormalizedRect(0.04f, 0.14f, 0.96f, 0.735f)
        val PLAYFIELD_MOTION_ROI = NormalizedRect(0.05f, 0.14f, 0.95f, 0.72f)

        const val STILL_DELTA_THRESHOLD = 5.5f
        const val LAUNCH_SPIKE_THRESHOLD = 9.5f
        const val TEMPORAL_BORDER_MIN_DELTA = 10.0f
        const val MIN_CARDINAL_OFFSET_DEG = 12.0
        const val DIRECT_AIM_MIN_CARDINAL_DEG = 3.5
        const val HORIZONTAL_TILT_DEG = 12.0
        const val DEFAULT_PULL_HEIGHT_FRACTION = 0.22f
        const val SMART_AIM_MIN_CONFIDENCE = 0.68f
        const val PORTRAIT_MATCH_ANALYSIS_WIDTH = 135
        const val PORTRAIT_MATCH_MIN_SCORE = 0.55f

        private const val GRID_COLS = 14
        private const val GRID_ROWS = 18

        internal fun samplePlayfieldRgb(frame: RgbImage, targetWidth: Int = 120): IntArray {
            val rect = CoordinateMapper.toPixelRect(PLAYFIELD_MOTION_ROI, frame.width, frame.height)
            // Block-averaged 16x20 downscale absorbs +-2px idle sprite breathing/sparkles
            // (idle delta ~2.9 < 6.0) while preserving strong spikes on real ball/skill motion (>12.0).
            val cols = min(16, rect.width.coerceAtLeast(1))
            val rows = min(20, rect.height.coerceAtLeast(1))
            val out = IntArray(cols * rows * 3)
            var idx = 0
            for (gy in 0 until rows) {
                val y0 = rect.top + (gy * rect.height) / rows
                val y1 = (rect.top + ((gy + 1) * rect.height) / rows).coerceAtLeast(y0 + 1).coerceAtMost(frame.height)
                val stepY = max(1, (y1 - y0) / 6)
                for (gx in 0 until cols) {
                    val x0 = rect.left + (gx * rect.width) / cols
                    val x1 = (rect.left + ((gx + 1) * rect.width) / cols).coerceAtLeast(x0 + 1).coerceAtMost(frame.width)
                    val stepX = max(1, (x1 - x0) / 6)
                    var sr = 0L
                    var sg = 0L
                    var sb = 0L
                    var cnt = 0L
                    var y = y0
                    while (y < y1) {
                        val rowOff = y * frame.width
                        var x = x0
                        while (x < x1) {
                            val p = frame.pixels[rowOff + x]
                            sr += (p ushr 16) and 0xFF
                            sg += (p ushr 8) and 0xFF
                            sb += p and 0xFF
                            cnt++
                            x += stepX
                        }
                        y += stepY
                    }
                    val denom = cnt.coerceAtLeast(1L)
                    out[idx++] = (sr / denom).toInt()
                    out[idx++] = (sg / denom).toInt()
                    out[idx++] = (sb / denom).toInt()
                }
            }
            return out
        }

        internal fun meanRgbDelta255(a: IntArray, b: IntArray): Float {
            if (a.size != b.size || a.isEmpty()) return 255f
            var sum = 0L
            for (i in a.indices) {
                sum += abs(a[i] - b[i])
            }
            return sum.toFloat() / a.size.toFloat()
        }
    }
}
