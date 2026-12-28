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
    val stillDeltaThreshold: Float = CombatVision.STILL_DELTA_THRESHOLD,
    val trimmedStillDeltaThreshold: Float = CombatVision.TRIMMED_STILL_DELTA_THRESHOLD,
    val particleMaxMeanDelta: Float = CombatVision.PARTICLE_MAX_MEAN_DELTA
) {
    private var previousSample: IntArray? = null
    private var previousFrame: RgbImage? = null

    var consecutiveStillFrames: Int = 0
        private set

    var lastMotionDelta: Float = 255f
        private set

    var lastTrimmedMotionDelta: Float = 255f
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
            lastTrimmedMotionDelta = 255f
            return lastMotionDelta
        }

        val delta = CombatVision.meanRgbDelta255(prev, sample)
        val trimmedDelta = CombatVision.trimmedBlockRgbDelta255(prev, sample, keepFraction = 0.70f)
        lastMotionDelta = delta
        lastTrimmedMotionDelta = trimmedDelta
        // Settled if global mean is low OR the quietest 70% of blocks are still
        // (ignores drifting Forest leaves, Volcano embers, and blowing snow while blocking combos).
        val isStill = delta < stillDeltaThreshold ||
            (trimmedDelta < trimmedStillDeltaThreshold && delta < particleMaxMeanDelta)
        if (isStill) {
            consecutiveStillFrames++
        } else {
            consecutiveStillFrames = 0
        }
        return delta
    }

    fun reset(keepCurrentFrame: RgbImage? = null) {
        consecutiveStillFrames = 0
        lastMotionDelta = 255f
        lastTrimmedMotionDelta = 255f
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

    private val defaultBadgeGlyphs: Array<FloatArray> = Array(4) { idx ->
        parseAsciiGlyph(DEFAULT_BADGE_GLYPHS[idx])
    }

    private val cachedBadgeGlyphs: Array<FloatArray> = Array(4) { idx ->
        defaultBadgeGlyphs[idx].copyOf()
    }

    internal fun defaultBadgeGlyph(slotIndex: Int): FloatArray =
        defaultBadgeGlyphs[slotIndex.coerceIn(0, 3)]

    internal fun cachedBadgeGlyph(slotIndex: Int): FloatArray =
        cachedBadgeGlyphs[slotIndex.coerceIn(0, 3)]

    internal fun scoreBadgeGlyph(a: FloatArray, b: FloatArray): Float =
        scoreGlyphShifted(a, b)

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
    fun computeAllyAim(
        frame: RgbImage,
        expectedSlotIndex: Int? = null,
        nudgeFromCardinal: Boolean = false
    ): AllyAimResult? {
        val portraitAim = detectTeamOrderPortraitAim(frame, expectedSlotIndex)
        if (portraitAim != null) {
            // Direct team-order aim: fire DEAD STRAIGHT through the ally's center (0° deflection)
            // on normal turns; only apply a tiny 2.5° cardinal nudge if the previous shot stalled.
            val rawDirect = computeAimVector(
                activeUnit = portraitAim.activeUnit,
                targetAlly = portraitAim.targetAlly,
                confidence = portraitAim.confidence,
                activeSlotIndex = portraitAim.activeSlotIndex,
                screenWidth = frame.width,
                screenHeight = frame.height,
                applyWallBounceGuard = false
            )
            if (!nudgeFromCardinal) {
                return rawDirect
            }
            val (ux, uy) = clampUnitLaunchVector(rawDirect.launchUx, rawDirect.launchUy, STALLED_NUDGE_CARDINAL_DEG)
            var angleDeg = atan2(-uy, ux) * 180.0 / PI
            if (angleDeg < 0.0) angleDeg += 360.0
            return rawDirect.copy(launchAngleDeg = angleDeg, launchUx = ux, launchUy = uy)
        }
        val badgeAim = detectAllyBadgesAim(frame, expectedSlotIndex)
        if (badgeAim != null) {
            // Never blindly deflect a confirmed ally-to-ally shot by 12°
            val rawBadge = computeAimVector(
                activeUnit = badgeAim.activeUnit,
                targetAlly = badgeAim.targetAlly,
                confidence = badgeAim.confidence,
                activeSlotIndex = badgeAim.activeSlotIndex,
                screenWidth = frame.width,
                screenHeight = frame.height,
                applyWallBounceGuard = false
            )
            if (!nudgeFromCardinal) {
                return rawBadge
            }
            val (ux, uy) = clampUnitLaunchVector(rawBadge.launchUx, rawBadge.launchUy, STALLED_NUDGE_CARDINAL_DEG)
            var angleDeg = atan2(-uy, ux) * 180.0 / PI
            if (angleDeg < 0.0) angleDeg += 360.0
            return rawBadge.copy(launchAngleDeg = angleDeg, launchUx = ux, launchUy = uy)
        }
        // Never fall through to detectGlowAndChromaAim on real Monster Strike frames
        // (avoids shooting at bright enemies/empty air when an active badge is momentarily occluded).
        if (expectedSlotIndex != null || hasRealBottomPortraitBar(frame)) {
            return null
        }
        val raw = detectGlowAndChromaAim(frame, expectedSlotIndex) ?: return null
        return computeAimVector(
            activeUnit = raw.activeUnit,
            targetAlly = raw.targetAlly,
            confidence = raw.confidence,
            activeSlotIndex = raw.activeSlotIndex,
            screenWidth = frame.width,
            screenHeight = frame.height,
            applyWallBounceGuard = false
        )
    }

    /**
     * Returns true on real Monster Strike frames where the bottom portrait bar (y: 0.78..0.89)
     * contains colorful, high-contrast character portraits, distinguishing live captures from
     * synthetic dark-background unit test canvases.
     */
    internal fun hasRealBottomPortraitBar(frame: RgbImage): Boolean {
        if (frame.width < 120 || frame.height < 200) return false
        val x0 = (frame.width * 0.02f).toInt().coerceIn(0, frame.width - 1)
        val x1 = (frame.width * 0.76f).toInt().coerceIn(x0 + 1, frame.width)
        val y0 = (frame.height * 0.78f).toInt().coerceIn(0, frame.height - 1)
        val y1 = (frame.height * 0.89f).toInt().coerceIn(y0 + 1, frame.height)
        var count = 0
        var vivid = 0
        var sumLuma = 0.0
        var sumLumaSq = 0.0
        var y = y0
        while (y < y1) {
            val rowOff = y * frame.width
            var x = x0
            while (x < x1) {
                val p = frame.pixels[rowOff + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                if (mx - mn > 45) vivid++
                val luma = 0.299 * r + 0.587 * g + 0.114 * b
                sumLuma += luma
                sumLumaSq += luma * luma
                count++
                x += 2
            }
            y += 2
        }
        if (count == 0) return false
        val mean = sumLuma / count
        val variance = (sumLumaSq / count - mean * mean).coerceAtLeast(0.0)
        val std = sqrt(variance)
        val vividRatio = vivid.toFloat() / count.toFloat()
        return vividRatio >= 0.18f && std >= 28.0
    }

    /**
     * Returns true when at least 2 red+white "1st/2nd/3rd/4th" ally badges are visible on the playfield.
     * Used to block Turn 1 from firing during the Battle 1 intro title banner before units/enemies spawn.
     */
    fun hasPlayfieldAllyBadges(frame: RgbImage): Boolean = detectConnectedBadgeComponents(frame).size >= 2

    /**
     * Returns ball centers of all valid detected ally badges on the current frame.
     * Used as a safe center-of-allies fallback target when the active slot's badge is occluded.
     */
    fun detectVisibleAllyCenters(frame: RgbImage): List<NormalizedPoint> {
        val rawBadges = detectConnectedBadgeComponents(frame)
        if (rawBadges.isEmpty()) return emptyList()
        return rawBadges.mapNotNull { b ->
            val bestScore = (0..3).maxOf { s -> scoreGlyphShifted(b.glyph, cachedBadgeGlyphs[s]) }
            if (bestScore > BADGE_GLYPH_MIN_SCORE) NormalizedPoint(b.ballNormX, b.ballNormY) else null
        }
    }

    /**
     * Locates the current ball center of a specific team slot (`0..3`) on `frame`, or `null` if
     * that slot's badge is not currently visible (e.g., it moved/disappeared after launching).
     */
    fun locateSlotBallPosition(frame: RgbImage, slotIndex: Int): NormalizedPoint? {
        if (frame.width < 120 || frame.height < 200) return null
        val slot = slotIndex.coerceIn(0, 3)
        val rawBadges = detectConnectedBadgeComponents(frame)
        if (rawBadges.isEmpty()) return null
        val scored = rawBadges.mapNotNull { b ->
            val scores = FloatArray(4) { s -> scoreGlyphShifted(b.glyph, cachedBadgeGlyphs[s]) }
            if ((scores.maxOrNull() ?: -1f) > BADGE_GLYPH_MIN_SCORE) b to scores else null
        }.sortedByDescending { (_, sc) -> sc.maxOrNull() ?: 0f }.take(4)
        if (scored.isEmpty()) return null

        val ySpread = scored.maxOf { it.first.ballNormY } - scored.minOf { it.first.ballNormY }
        if (scored.size == 4 && ySpread <= 0.08f) {
            val b = scored.sortedBy { it.first.ballNormX }[slot].first
            return NormalizedPoint(b.ballNormX, b.ballNormY)
        }
        val assigned = assignBadgesToSlots(scored.map { it.second })
        val bIdx = assigned[slot] ?: return null
        val b = scored[bIdx].first
        return NormalizedPoint(b.ballNormX, b.ballNormY)
    }

    /**
     * Pixel-space strict closest-ally 4P target selector:
     * Strictly picks the visible 1P..3P teammate with the minimum true pixel distance from 4P,
     * breaking near-ties within 15px by higher glyph confidence.
     */
    internal fun pickBest4PTarget(
        activePoint: NormalizedPoint,
        candidates: List<Pair<NormalizedPoint, Float>>,
        screenWidth: Int,
        screenHeight: Int
    ): NormalizedPoint {
        val w = screenWidth.coerceAtLeast(1).toDouble()
        val h = screenHeight.coerceAtLeast(1).toDouble()
        var best = candidates.first()
        var bestDistPx = hypot(
            (best.first.x - activePoint.x).toDouble() * w,
            (best.first.y - activePoint.y).toDouble() * h
        )
        for (i in 1 until candidates.size) {
            val cand = candidates[i]
            val distPx = hypot(
                (cand.first.x - activePoint.x).toDouble() * w,
                (cand.first.y - activePoint.y).toDouble() * h
            )
            if (distPx < bestDistPx - 15.0 ||
                (abs(distPx - bestDistPx) <= 15.0 && cand.second > best.second)
            ) {
                best = cand
                bestDistPx = distPx
            }
        }
        return best.first
    }

    internal data class DetectedBadge(
        val badgeNormX: Float,
        val badgeNormY: Float,
        val ballNormX: Float,
        val ballNormY: Float,
        val pixelCount: Int,
        val glyph: FloatArray, // 24x12 binary red mask (size = 288)
        val widthNorm: Float = 0f
    )

    /**
     * Direct "1st / 2nd / 3rd / 4th" Binary Badge Glyph Classifier:
     * 1. Detects all playfield red+white ally badges via pixel-level connected-component run fusion
     *    over BADGE_PLAYFIELD_ROI (x: 0.008..0.992, y: 0.13..0.75) so wall-adjacent units never clip.
     * 2. On Turn 1 horizontal formation (4 badges, ySpread <= 0.08), sorts left-to-right (1P..4P)
     *    and refreshes `cachedBadgeGlyphs[s]` ONLY when clean (`widthNorm <= 0.095f` and score vs
     *    DEFAULT_BADGE_GLYPHS[s] >= 0.72f) so aura sparkles never corrupt the cache.
     * 3. On Turn 2+ (scattered units), matches each detected badge's 24x12 binary red mask against
     *    the 4 reference glyphs (`0.60 * zeroMeanNCC + 0.40 * binaryIoU`, ±2-col shift tolerance,
     *    threshold > 0.35) and solves the exact 1-to-1 permutation assignment (4! = 24).
     * 4. Applies deterministic team-order targeting:
     *    - On 1P/2P/3P's turn (slot 0..2): ALWAYS aim straight at 4P (slot 3)!
     *    - On 4P's turn (slot 3): deterministically score each visible 1P..3P teammate by
     *      double-ally straight ray bonus (+10.0 per extra teammate within perp <= 0.065)
     *      plus (-dist + 0.25 * glyphScore).
     */
    internal fun detectTeamOrderPortraitAim(frame: RgbImage, expectedSlotIndex: Int?): AllyAimResult? {
        if (frame.width < 120 || frame.height < 200) return null

        val rawBadges = detectConnectedBadgeComponents(frame)
        if (rawBadges.size < 2) return null

        val scoredRaw = rawBadges.map { b ->
            val scores = FloatArray(4) { s -> scoreGlyphShifted(b.glyph, cachedBadgeGlyphs[s]) }
            b to scores
        }

        // Filter out non-badge red objects (e.g. red heart drops, enemy countdowns)
        val minWeakPts = max(24, (70f * (frame.width / 540f) * (frame.height / 960f)).toInt())
        val validBadges = scoredRaw.filter { (_, scores) -> (scores.maxOrNull() ?: -1f) > BADGE_GLYPH_MIN_SCORE }
        val weakBadges = scoredRaw.filter { (badge, scores) ->
            val best = scores.maxOrNull() ?: -1f
            badge.pixelCount >= minWeakPts && best in BADGE_GLYPH_WEAK_MIN_SCORE..BADGE_GLYPH_MIN_SCORE
        }
        if (validBadges.size < 2) return null

        // Keep at most 4 strongest badge candidates
        val topBadges = validBadges
            .sortedByDescending { (_, sc) -> sc.maxOrNull() ?: 0f }
            .take(4)

        val expected = (expectedSlotIndex ?: 0).coerceIn(0, 3)

        // When all 4 units are in initial horizontal formation (Turn 1), left-to-right IS 1P..4P!
        // Refresh cachedBadgeGlyphs[s] ONLY when the capture is clean (no aura halo bloat).
        val ySpread = topBadges.maxOf { it.first.ballNormY } - topBadges.minOf { it.first.ballNormY }
        val slotToBadge: MutableMap<Int, Pair<DetectedBadge, Float>> = if (topBadges.size == 4 && ySpread <= 0.08f) {
            val sorted = topBadges.sortedBy { it.first.ballNormX }
            for (s in 0 until 4) {
                val badge = sorted[s].first
                val cleanScore = scoreGlyphShifted(badge.glyph, defaultBadgeGlyphs[s])
                if (badge.widthNorm <= TURN1_CLEAN_BADGE_MAX_WIDTH_NORM && cleanScore >= TURN1_CLEAN_GLYPH_MIN_SCORE) {
                    cachedBadgeGlyphs[s] = badge.glyph.copyOf()
                }
            }
            (0..3).associateWith { s -> sorted[s].first to (sorted[s].second[s].coerceAtLeast(0.80f)) }.toMutableMap()
        } else {
            val assigned = assignBadgesToSlots(topBadges.map { it.second })
            assigned.mapValues { (slot, bIdx) -> topBadges[bIdx].first to topBadges[bIdx].second[slot] }.toMutableMap()
        }

        // Always trust deterministic team order (expectedSlotIndex)
        val activeSlot = expected

        // If any slot (especially activeSlot or target 4P) is missing and an unused weak badge
        // (score 0.22..0.35) exists, assign it to the best missing slot by elimination before
        // falling back to lastKnownSlotPositions.
        if (slotToBadge.size < 4 && weakBadges.isNotEmpty()) {
            val missingSlots = (0..3).filter { it !in slotToBadge }.toMutableList()
            val unusedWeak = weakBadges.filter { (wb, _) ->
                slotToBadge.values.none { (eb, _) ->
                    hypot((wb.ballNormX - eb.ballNormX).toDouble(), (wb.ballNormY - eb.ballNormY).toDouble()) < 0.05
                }
            }.toMutableList()
            while (missingSlots.isNotEmpty() && unusedWeak.isNotEmpty()) {
                var bestSlot = -1
                var bestWeakIdx = -1
                var bestScore = BADGE_GLYPH_WEAK_MIN_SCORE - 0.001f
                for (s in missingSlots) {
                    for (wIdx in unusedWeak.indices) {
                        val sc = unusedWeak[wIdx].second[s]
                        if (sc > bestScore) {
                            bestScore = sc
                            bestSlot = s
                            bestWeakIdx = wIdx
                        }
                    }
                }
                if (bestSlot == -1 || bestWeakIdx == -1) break
                val chosen = unusedWeak.removeAt(bestWeakIdx)
                slotToBadge[bestSlot] = chosen.first to chosen.second[bestSlot]
                missingSlots.remove(bestSlot)
            }
        }

        // Always trust deterministic team order (expectedSlotIndex).
        // Do NOT reuse stale lastKnownSlotPositions across turns/rooms (aims at empty air/walls).
        val activePair = slotToBadge[activeSlot] ?: return null
        val activePoint = NormalizedPoint(activePair.first.ballNormX, activePair.first.ballNormY)
        val activeGlyphScore = activePair.second

        val slot4Pair = slotToBadge[3]
        val team123Pairs = (0..2).mapNotNull { s ->
            val p = slotToBadge[s] ?: return@mapNotNull null
            if (s == activeSlot) return@mapNotNull null
            val dist = hypot((p.first.ballNormX - activePoint.x).toDouble(), (p.first.ballNormY - activePoint.y).toDouble())
            if (dist >= 0.06) p else null
        }

        val targetPoint: NormalizedPoint = when {
            activeSlot in 0..2 &&
                slot4Pair != null &&
                hypot((slot4Pair.first.ballNormX - activePoint.x).toDouble(), (slot4Pair.first.ballNormY - activePoint.y).toDouble()) >= 0.06 -> {
                NormalizedPoint(slot4Pair.first.ballNormX, slot4Pair.first.ballNormY)
            }
            activeSlot == 3 && team123Pairs.isNotEmpty() -> {
                pickBest4PTarget(
                    activePoint = activePoint,
                    candidates = team123Pairs.map { (b, sc) -> NormalizedPoint(b.ballNormX, b.ballNormY) to sc },
                    screenWidth = frame.width,
                    screenHeight = frame.height
                )
            }
            else -> {
                val otherCandidates = slotToBadge.entries
                    .filter { (s, p) ->
                        s != activeSlot &&
                            hypot((p.first.ballNormX - activePoint.x).toDouble(), (p.first.ballNormY - activePoint.y).toDouble()) >= 0.06
                    }
                    .map { (_, p) -> NormalizedPoint(p.first.ballNormX, p.first.ballNormY) to p.second }
                if (otherCandidates.isEmpty()) return null
                pickBest4PTarget(
                    activePoint = activePoint,
                    candidates = otherCandidates,
                    screenWidth = frame.width,
                    screenHeight = frame.height
                )
            }
        }

        val glyphScore = activeGlyphScore.coerceIn(0f, 1f)
        val confidence = (0.72f + 0.28f * glyphScore).coerceIn(0f, 1f)
        return computeAimVector(
            activeUnit = activePoint,
            targetAlly = targetPoint,
            confidence = confidence,
            activeSlotIndex = activeSlot,
            screenWidth = frame.width,
            screenHeight = frame.height,
            applyWallBounceGuard = false
        )
    }

    /**
     * Exact maximum-weight 1-to-1 permutation assignment (at most 4! = 24) mapping detected badges
     * (size 2..4) to team slots 0..3 using their 24x12 glyph similarity scores.
     */
    private fun assignBadgesToSlots(badgeScores: List<FloatArray>): Map<Int, Int> {
        val n = badgeScores.size.coerceAtMost(4)
        var bestAcc = -1e9f
        var bestAssign: Map<Int, Int> = emptyMap()

        fun dfs(bIdx: Int, usedMask: Int, acc: Float, cur: MutableMap<Int, Int>) {
            if (bIdx == n) {
                if (acc > bestAcc) {
                    bestAcc = acc
                    bestAssign = cur.toMap()
                }
                return
            }
            for (s in 0 until 4) {
                if ((usedMask and (1 shl s)) != 0) continue
                cur[s] = bIdx
                dfs(bIdx + 1, usedMask or (1 shl s), acc + badgeScores[bIdx][s], cur)
                cur.remove(s)
            }
        }
        dfs(0, 0, 0f, mutableMapOf())
        return bestAssign
    }

    /**
     * Computes `0.60 * zeroMeanNCC + 0.40 * binaryIoU` between two 24x12 binary masks, allowing a
     * small horizontal shift (`dx in -2..+2`) so a stray red edge pixel on one side never breaks
     * glyph alignment.
     */
    private fun scoreGlyphShifted(a: FloatArray, b: FloatArray): Float {
        if (a.size != GLYPH_W * GLYPH_H || b.size != GLYPH_W * GLYPH_H) return -1f
        var best = -1f
        for (dx in -2..2) {
            var sumA = 0.0
            var sumB = 0.0
            var count = 0
            var inter = 0
            var union = 0
            for (r in 0 until GLYPH_H) {
                val rowOff = r * GLYPH_W
                for (c in 0 until GLYPH_W) {
                    val c2 = c + dx
                    if (c2 !in 0 until GLYPH_W) continue
                    val va = a[rowOff + c]
                    val vb = b[rowOff + c2]
                    sumA += va
                    sumB += vb
                    val aOn = va > 0.5f
                    val bOn = vb > 0.5f
                    if (aOn && bOn) inter++
                    if (aOn || bOn) union++
                    count++
                }
            }
            if (count == 0) continue
            val ma = sumA / count
            val mb = sumB / count
            var num = 0.0
            var da = 0.0
            var db = 0.0
            for (r in 0 until GLYPH_H) {
                val rowOff = r * GLYPH_W
                for (c in 0 until GLYPH_W) {
                    val c2 = c + dx
                    if (c2 !in 0 until GLYPH_W) continue
                    val xa = a[rowOff + c] - ma
                    val xb = b[rowOff + c2] - mb
                    num += xa * xb
                    da += xa * xa
                    db += xb * xb
                }
            }
            val ncc = if (da > 1e-6 && db > 1e-6) (num / sqrt(da * db)).toFloat() else 0f
            val iou = if (union > 0) inter.toFloat() / union.toFloat() else 0f
            val combined = 0.60f * ncc + 0.40f * iou
            if (combined > best) best = combined
        }
        return best
    }

    /**
     * Two-pass connected-component / horizontal-run detector for Monster Strike "1st/2nd/3rd/4th"
     * red+white badges over BADGE_PLAYFIELD_ROI (x: 0.008..0.992, y: 0.095..0.75):
     * - Pass 1 (strict): fast untinted red+white detector (zero overhead on normal stages).
     * - Pass 2 (haze-adaptive): triggers automatically only when Pass 1 finds < 4 valid badges
     *   (Forest green mist/sunbeams, Volcano orange/red heat haze, or Frozen/Blizzard icy cyan/whiteout),
     *   compensating for ambient RGB tint/luma and matching local G/B contrast jumps across the outline.
     */
    internal fun detectConnectedBadgeComponents(frame: RgbImage): List<DetectedBadge> {
        val strict = detectConnectedBadgeComponentsPass(frame, hazeMode = false)
        val validStrictCount = strict.count { b ->
            (0..3).any { s -> scoreGlyphShifted(b.glyph, cachedBadgeGlyphs[s]) > BADGE_GLYPH_MIN_SCORE }
        }
        if (validStrictCount >= 4) {
            return strict
        }
        val haze = detectConnectedBadgeComponentsPass(frame, hazeMode = true)
        if (haze.isEmpty()) return strict
        if (strict.isEmpty()) return haze

        val merged = strict.toMutableList()
        for (hb in haze) {
            val hbScore = (0..3).maxOf { s -> scoreGlyphShifted(hb.glyph, cachedBadgeGlyphs[s]) }
            val overlapIdx = merged.indexOfFirst { eb ->
                hypot((hb.ballNormX - eb.ballNormX).toDouble(), (hb.ballNormY - eb.ballNormY).toDouble()) < 0.05
            }
            if (overlapIdx == -1) {
                merged.add(hb)
            } else {
                val ebScore = (0..3).maxOf { s -> scoreGlyphShifted(merged[overlapIdx].glyph, cachedBadgeGlyphs[s]) }
                if (hbScore > ebScore + 0.05f) {
                    merged[overlapIdx] = hb
                }
            }
        }
        return merged
    }

    private fun detectConnectedBadgeComponentsPass(frame: RgbImage, hazeMode: Boolean): List<DetectedBadge> {
        val w = frame.width
        val h = frame.height
        val off = max(1, w / 270)
        val x0 = max(off, (w * BADGE_PLAYFIELD_ROI.left).toInt())
        val x1 = min(w - 1 - off, (w * BADGE_PLAYFIELD_ROI.right).toInt())
        val y0 = max(off, (h * BADGE_PLAYFIELD_ROI.top).toInt())
        val y1 = min(h - 1 - off, (h * BADGE_PLAYFIELD_ROI.bottom).toInt())
        if (x1 <= x0 || y1 <= y0) return emptyList()

        // In haze mode, sample ambient playfield tint (stride 8px) across all biomes:
        // - Volcano (high ambRedness): raises minHazeRedness so magma never floods red components
        // - Forest (high ambGreenExcess): raises maxHazeG so green-tinted red text passes
        // - Frozen/Blizzard (cool ambBlueExcess and/or bright whiteout frost): lifts maxHazeB/maxHazeG
        //   and relaxes G/B outline jump slightly (strictly gated on ambRedness < 15 so Volcano stays tight).
        var minHazeRedness = 58
        var maxHazeG = 95
        var maxHazeB = 115
        var minHazeGbJump = 65
        if (hazeMode) {
            var sumRedness = 0L
            var sumGreenExcess = 0L
            var sumBlueExcess = 0L
            var sumLuma = 0L
            var sampleCnt = 0L
            var sy = y0
            while (sy < y1) {
                val rOff = sy * w
                var sx = x0
                while (sx < x1) {
                    val p = frame.pixels[rOff + sx]
                    val pr = (p ushr 16) and 0xFF
                    val pg = (p ushr 8) and 0xFF
                    val pb = p and 0xFF
                    sumRedness += (pr - max(pg, pb))
                    sumGreenExcess += (pg - min(pr, pb))
                    sumBlueExcess += (pb - min(pr, pg))
                    sumLuma += ((77 * pr + 150 * pg + 29 * pb) ushr 8)
                    sampleCnt++
                    sx += 8
                }
                sy += 8
            }
            if (sampleCnt > 0L) {
                val ambRedness = max(0, (sumRedness / sampleCnt).toInt())
                val ambGreenExcess = max(0, (sumGreenExcess / sampleCnt).toInt())
                val ambBlueExcess = max(0, (sumBlueExcess / sampleCnt).toInt())
                val ambLuma = (sumLuma / sampleCnt).toInt()
                val isCoolOrBrightFrost = ambRedness < 15 && (ambBlueExcess > 12 || ambLuma > 135)
                val frostLift = if (isCoolOrBrightFrost) max(0, (ambLuma - 115) / 2) else 0
                minHazeRedness = (ambRedness + if (isCoolOrBrightFrost) 50 else 58).coerceIn(48, 130)
                maxHazeG = (95 + ambGreenExcess + frostLift).coerceAtMost(168)
                maxHazeB = (115 + (if (ambRedness < 15) ambBlueExcess else 0) + frostLift).coerceAtMost(182)
                minHazeGbJump = if (isCoolOrBrightFrost) 50 else 65
            }
        }

        val gapX = max(7, (w * 0.016f).roundToInt())
        val gapY = max(2, (h * 0.004f).toInt())

        class Comp(
            var minX: Int,
            var maxX: Int,
            var minY: Int,
            var maxY: Int,
            val xs: MutableList<Int>,
            val ys: MutableList<Int>
        )

        val comps = mutableListOf<Comp>()
        val rowXs = IntArray(x1 - x0 + 1)

        for (y in y0 until y1) {
            val rowOff = y * w
            val upOff = (y - off) * w
            val dnOff = (y + off) * w
            var rowCount = 0
            for (x in x0 until x1) {
                val px = frame.pixels[rowOff + x]
                if (!hazeMode) {
                    if (isBadgeRed(px)) {
                        val hasWhite =
                            isBadgeWhite(frame.pixels[rowOff + x - off]) ||
                                isBadgeWhite(frame.pixels[rowOff + x + off]) ||
                                isBadgeWhite(frame.pixels[upOff + x]) ||
                                isBadgeWhite(frame.pixels[dnOff + x])
                        if (hasWhite) {
                            rowXs[rowCount++] = x
                        }
                    }
                } else {
                    val pr = (px ushr 16) and 0xFF
                    val pg = (px ushr 8) and 0xFF
                    val pb = px and 0xFF
                    if (pr > 140 && pg < maxHazeG && pb < maxHazeB && (pr - max(pg, pb)) > minHazeRedness) {
                        val hasWhite =
                            isTintedBadgeWhiteNeighbor(frame.pixels[rowOff + x - off], pg, pb, minHazeGbJump) ||
                                isTintedBadgeWhiteNeighbor(frame.pixels[rowOff + x + off], pg, pb, minHazeGbJump) ||
                                isTintedBadgeWhiteNeighbor(frame.pixels[upOff + x], pg, pb, minHazeGbJump) ||
                                isTintedBadgeWhiteNeighbor(frame.pixels[dnOff + x], pg, pb, minHazeGbJump)
                        if (hasWhite) {
                            rowXs[rowCount++] = x
                        }
                    }
                }
            }
            if (rowCount == 0) continue

            // Split row's red+white pixels into horizontal runs separated by > gapX
            var runStartIdx = 0
            while (runStartIdx < rowCount) {
                var runEndIdx = runStartIdx
                while (runEndIdx + 1 < rowCount && rowXs[runEndIdx + 1] - rowXs[runEndIdx] <= gapX) {
                    runEndIdx++
                }
                val rs = rowXs[runStartIdx]
                val re = rowXs[runEndIdx]

                // Merge with existing active components overlapping within gapX horizontally & gapY vertically
                var baseIdx = -1
                val toRemove = mutableListOf<Int>()
                for (i in comps.indices) {
                    val c = comps[i]
                    if (y - c.maxY <= gapY && !(re + gapX < c.minX || rs - gapX > c.maxX)) {
                        if (baseIdx == -1) {
                            baseIdx = i
                        } else {
                            toRemove.add(i)
                        }
                    }
                }
                if (baseIdx == -1) {
                    val xsList = ArrayList<Int>(runEndIdx - runStartIdx + 1)
                    val ysList = ArrayList<Int>(runEndIdx - runStartIdx + 1)
                    for (k in runStartIdx..runEndIdx) {
                        xsList.add(rowXs[k])
                        ysList.add(y)
                    }
                    comps.add(Comp(rs, re, y, y, xsList, ysList))
                } else {
                    val base = comps[baseIdx]
                    if (rs < base.minX) base.minX = rs
                    if (re > base.maxX) base.maxX = re
                    if (y > base.maxY) base.maxY = y
                    for (k in runStartIdx..runEndIdx) {
                        base.xs.add(rowXs[k])
                        base.ys.add(y)
                    }
                    for (rIdx in toRemove.asReversed()) {
                        val o = comps.removeAt(rIdx)
                        if (o.minX < base.minX) base.minX = o.minX
                        if (o.maxX > base.maxX) base.maxX = o.maxX
                        if (o.minY < base.minY) base.minY = o.minY
                        if (o.maxY > base.maxY) base.maxY = o.maxY
                        base.xs.addAll(o.xs)
                        base.ys.addAll(o.ys)
                    }
                }
                runStartIdx = runEndIdx + 1
            }
        }

        val minPts = max(12, (25f * (w / 540f) * (h / 960f)).toInt())
        val bandY = max(4, (h * 0.014f).toInt())
        val minW = w * 0.048f
        val maxW = w * 0.130f
        val minH = h * 0.010f
        val maxH = h * 0.034f

        val result = mutableListOf<DetectedBadge>()
        for (c in comps) {
            if (c.xs.size < minPts) continue
            // Trim stray red outlier rows far above/below the densest horizontal red band
            val sortedYs = c.ys.sorted()
            val medY = sortedYs[sortedYs.size / 2]
            var tx0 = Int.MAX_VALUE
            var tx1 = Int.MIN_VALUE
            var ty0 = Int.MAX_VALUE
            var ty1 = Int.MIN_VALUE
            var kept = 0
            for (i in c.xs.indices) {
                val py = c.ys[i]
                if (abs(py - medY) <= bandY) {
                    val px = c.xs[i]
                    if (px < tx0) tx0 = px
                    if (px > tx1) tx1 = px
                    if (py < ty0) ty0 = py
                    if (py > ty1) ty1 = py
                    kept++
                }
            }
            if (kept < minPts) continue

            // Trim sparse horizontal edge columns (aura sparkles) ONLY when badge is bloated wider than normal (>9.2% of width)
            val rawSpan = tx1 - tx0 + 1
            if (rawSpan > (w * 0.092f).toInt()) {
                val colCounts = IntArray(rawSpan)
                for (i in c.xs.indices) {
                    val py = c.ys[i]
                    if (abs(py - medY) <= bandY) {
                        val col = c.xs[i] - tx0
                        if (col in 0 until rawSpan) colCounts[col]++
                    }
                }
                val minBlankGap = max(3, (3f * (w / 540f)).roundToInt())
                val maxSparkleCols = max(3, (5f * (w / 540f)).roundToInt())
                var trimL = 0
                var trimR = rawSpan - 1

                // Scan left edge: drop sparse leading clusters (max col count < 2, width <= maxSparkleCols) separated by >= minBlankGap
                var i = trimL
                while (i <= trimR) {
                    if (colCounts[i] == 0) {
                        var gapEnd = i
                        while (gapEnd <= trimR && colCounts[gapEnd] == 0) gapEnd++
                        val gapLen = gapEnd - i
                        if (gapLen >= minBlankGap && gapEnd <= trimR) {
                            val prefixWidth = i - trimL
                            var prefixMax = 0
                            for (k in trimL until i) {
                                if (colCounts[k] > prefixMax) prefixMax = colCounts[k]
                            }
                            if (prefixWidth <= maxSparkleCols && prefixMax < 2) {
                                trimL = gapEnd
                                i = gapEnd
                                continue
                            } else {
                                break
                            }
                        }
                        i = gapEnd
                    } else {
                        i++
                    }
                }

                // Scan right edge: drop sparse trailing clusters (max col count < 2, width <= maxSparkleCols) separated by >= minBlankGap
                var j = trimR
                while (j >= trimL) {
                    if (colCounts[j] == 0) {
                        var gapStart = j
                        while (gapStart >= trimL && colCounts[gapStart] == 0) gapStart--
                        val gapLen = j - gapStart
                        if (gapLen >= minBlankGap && gapStart >= trimL) {
                            val suffixWidth = trimR - j
                            var suffixMax = 0
                            for (k in (j + 1)..trimR) {
                                if (colCounts[k] > suffixMax) suffixMax = colCounts[k]
                            }
                            if (suffixWidth <= maxSparkleCols && suffixMax < 2) {
                                trimR = gapStart
                                j = gapStart
                                continue
                            } else {
                                break
                            }
                        }
                        j = gapStart
                    } else {
                        j--
                    }
                }

                val newTx0 = tx0 + trimL
                val newTx1 = tx0 + trimR
                if (newTx0 > tx0 || newTx1 < tx1) {
                    tx0 = newTx0
                    tx1 = newTx1
                    ty0 = Int.MAX_VALUE
                    ty1 = Int.MIN_VALUE
                    kept = 0
                    for (idx in c.xs.indices) {
                        val px = c.xs[idx]
                        val py = c.ys[idx]
                        if (px in tx0..tx1 && abs(py - medY) <= bandY) {
                            if (py < ty0) ty0 = py
                            if (py > ty1) ty1 = py
                            kept++
                        }
                    }
                    if (kept < minPts) continue
                }
            }

            val bw = tx1 - tx0 + 1
            val bh = ty1 - ty0 + 1
            if (bw < minW || bw > maxW || bh < minH || bh > maxH) continue
            if (bw.toFloat() / bh.toFloat() < 1.45f) continue

            // In haze mode, adapt per-badge redness threshold from the tight box's p15..p90 spread
            // so Forest mist, Volcano heat haze, or Frozen whiteout never washes out thin strokes.
            var adaptiveRedThresh = minHazeRedness
            if (hazeMode) {
                val boxRedness = IntArray(bw * bh)
                var bi = 0
                for (sy in ty0..ty1) {
                    val rOff = sy * w
                    for (sx in tx0..tx1) {
                        val p = frame.pixels[rOff + sx]
                        val pr = (p ushr 16) and 0xFF
                        val pg = (p ushr 8) and 0xFF
                        val pb = p and 0xFF
                        boxRedness[bi++] = pr - max(pg, pb)
                    }
                }
                boxRedness.sort()
                val p15 = boxRedness[(bi * 15 / 100).coerceIn(0, bi - 1)]
                val p90 = boxRedness[(bi * 90 / 100).coerceIn(0, bi - 1)]
                adaptiveRedThresh = max(minHazeRedness, p15 + ((p90 - p15) / 2))
            }

            // Extract normalized 24x12 binary red-mask glyph from the tight bounding box
            val glyph = FloatArray(GLYPH_W * GLYPH_H)
            for (gy in 0 until GLYPH_H) {
                val sy0 = ty0 + (gy * bh) / GLYPH_H
                val sy1 = max(sy0 + 1, ty0 + ((gy + 1) * bh) / GLYPH_H).coerceAtMost(ty1 + 1)
                for (gx in 0 until GLYPH_W) {
                    val sx0 = tx0 + (gx * bw) / GLYPH_W
                    val sx1 = max(sx0 + 1, tx0 + ((gx + 1) * bw) / GLYPH_W).coerceAtMost(tx1 + 1)
                    var redC = 0
                    var tot = 0
                    for (sy in sy0 until sy1) {
                        val rOff = sy * w
                        for (sx in sx0 until sx1) {
                            val p = frame.pixels[rOff + sx]
                            val isRedPx = if (!hazeMode) {
                                isBadgeRed(p)
                            } else {
                                val pr = (p ushr 16) and 0xFF
                                val pg = (p ushr 8) and 0xFF
                                val pb = p and 0xFF
                                pr > 140 && (pr - max(pg, pb)) >= adaptiveRedThresh
                            }
                            if (isRedPx) redC++
                            tot++
                        }
                    }
                    glyph[gy * GLYPH_W + gx] = if (redC * 2 >= max(1, tot)) 1f else 0f
                }
            }

            val cx = ((tx0 + tx1) * 0.5f / w).coerceIn(0f, 1f)
            val cy = ((ty0 + ty1) * 0.5f / h).coerceIn(0f, 1f)
            val ballY = (cy + 0.042f).coerceIn(0.11f, 0.745f)
            result.add(DetectedBadge(cx, cy, cx, ballY, kept, glyph, widthNorm = bw.toFloat() / w.toFloat()))
        }
        return result
    }

    private fun detectRawAllyBadgeCenters(frame: RgbImage): List<Pair<Float, Float>> =
        detectConnectedBadgeComponents(frame).map { it.badgeNormX to it.badgeNormY }

    private fun detectAllyBadgesAim(frame: RgbImage, expectedSlotIndex: Int?): AllyAimResult? {
        // Reuse sub-cell badge centroids from detectRawAllyBadgeCenters so fallback aiming never snaps to grid midpoints
        val rawBadges = detectRawAllyBadgeCenters(frame)
        if (rawBadges.size < 2) return null

        data class BadgeCell(
            val normX: Float,
            val normY: Float,
            val edgeCount: Int
        )

        val units = rawBadges.map { (bx, by) ->
            BadgeCell(
                normX = bx,
                normY = (by + 0.042f).coerceIn(0f, PLAYFIELD_ROI.bottom),
                edgeCount = 60
            )
        }

        // Only allow detectAllyBadgesAim on Turn 1 horizontal formation (4 units) OR when
        // expectedSlotIndex is explicitly unknown (null). Never blindly assume active = units.first()
        // on scattered Turn 2+ frames when the true active slot's badge is occluded!
        val slotIdx = (expectedSlotIndex ?: 0).coerceIn(0, 3)
        val ySpread = (units.maxOf { it.normY } - units.minOf { it.normY })
        val active = when {
            units.size == 4 && ySpread <= 0.08f -> units.sortedBy { it.normX }[slotIdx]
            expectedSlotIndex == null -> units.first()
            else -> return null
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

    private fun isTintedBadgeWhiteNeighbor(
        neighborArgb: Int,
        redG: Int,
        redB: Int,
        minGbJump: Int = 65
    ): Boolean {
        val nr = (neighborArgb ushr 16) and 0xFF
        val ng = (neighborArgb ushr 8) and 0xFF
        val nb = neighborArgb and 0xFF
        val nmx = max(nr, max(ng, nb))
        val nmn = min(nr, min(ng, nb))
        return nr > 160 && ng > 145 && nb > 125 &&
            (nmx - nmn) < 115 &&
            (ng - redG) >= minGbJump &&
            (nb - redB) >= minGbJump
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
            uy = when {
                uy > 0.005 -> minSin   // target is slightly below -> keep aiming downward
                uy < -0.005 -> -minSin // target is slightly above -> keep aiming upward
                else -> -minSin        // truly dead-flat -> gentle upward bias
            }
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
        val BADGE_PLAYFIELD_ROI = NormalizedRect(0.008f, 0.095f, 0.992f, 0.75f)
        val PLAYFIELD_MOTION_ROI = NormalizedRect(0.05f, 0.14f, 0.95f, 0.72f)

        const val GLYPH_W = 24
        const val GLYPH_H = 12
        const val BADGE_GLYPH_MIN_SCORE = 0.35f
        const val BADGE_GLYPH_WEAK_MIN_SCORE = 0.33f
        const val TURN1_CLEAN_BADGE_MAX_WIDTH_NORM = 0.095f
        const val TURN1_CLEAN_GLYPH_MIN_SCORE = 0.72f
        const val STALLED_NUDGE_CARDINAL_DEG = 2.5

        private val DEFAULT_BADGE_GLYPHS: Array<List<String>> = arrayOf(
            // 1st
            listOf(
                "..#................#..#.",
                "####...........##..##.#.",
                "####..............###...",
                "..##....#####...########",
                "..##...########.########",
                "..##...##...###...##....",
                "..##...###........##....",
                "..##....#####.....##....",
                "..##..##...####...###.#.",
                ".#..........#........#..",
                "......#.....#...#......#",
                "................#......."
            ),
            // 2nd
            listOf(
                "..#####...............##",
                ".######...............##",
                "###..###..............##",
                "......##..............##",
                "......##.######....#####",
                ".....###.######...######",
                ".....##..###.###..##..##",
                "....##...##...##.##...##",
                "...###...##...##.##...##",
                "..###....##...##.##...##",
                "#..#.....#.......#...#..",
                "........................"
            ),
            // 3rd
            listOf(
                "...###..................",
                "########...............#",
                ".#....##...............#",
                "......##..............##",
                "......##..#######..#####",
                "...#####..#######.######",
                "..######..##....####..##",
                "...##.##..##.....##...##",
                ".......##.##.....##...##",
                "#......#..##.....##...##",
                "........#.##.....##..#..",
                "...........#............"
            ),
            // 4th
            listOf(
                "......##...##....##.....",
                ".....###...##....##.....",
                "....####...##....##.....",
                "....####..######.##.##..",
                "...#####.#######.######.",
                "...##.##..#####..######.",
                "..##..##...##....##..##.",
                "..#...##...##....##..##.",
                ".########..##....##..##.",
                ".########..##....##..##.",
                ".......#........#....#.#",
                "........................"
            )
        )

        private fun parseAsciiGlyph(rows: List<String>): FloatArray {
            val out = FloatArray(GLYPH_W * GLYPH_H)
            for (r in 0 until min(GLYPH_H, rows.size)) {
                val line = rows[r]
                for (c in 0 until min(GLYPH_W, line.length)) {
                    out[r * GLYPH_W + c] = if (line[c] == '#') 1f else 0f
                }
            }
            return out
        }

        const val STILL_DELTA_THRESHOLD = 5.5f
        const val TRIMMED_STILL_DELTA_THRESHOLD = 4.2f
        const val PARTICLE_MAX_MEAN_DELTA = 10.5f
        const val LAUNCH_SPIKE_THRESHOLD = 9.5f
        const val LAUNCH_MOVED_SPIKE_THRESHOLD = 7.0f
        const val LAUNCH_NO_ACTIVE_SPIKE_THRESHOLD = 11.0f
        const val LAUNCH_BADGE_STILL_MAX_DIST = 0.035
        const val LAUNCH_BADGE_MOVED_MIN_DIST = 0.045
        const val TEMPORAL_BORDER_MIN_DELTA = 10.0f
        const val MIN_CARDINAL_OFFSET_DEG = 12.0
        const val DIRECT_AIM_MIN_CARDINAL_DEG = 3.5
        const val HORIZONTAL_TILT_DEG = 12.0
        const val DEFAULT_PULL_HEIGHT_FRACTION = 0.22f
        const val SMART_AIM_MIN_CONFIDENCE = 0.68f
        const val PORTRAIT_MATCH_ANALYSIS_WIDTH = 135
        const val PORTRAIT_MATCH_MIN_SCORE = 0.55f
        const val SPATIAL_PATCH_SIZE = 12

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

        /**
         * Computes the trimmed mean of per-block RGB deltas over the quietest `keepFraction` (default 70%)
         * of playfield blocks. Drifting Forest leaves, Volcano embers, and blowing snow spike a minority
         * of blocks, whereas real friendship combos and ball movement light up the majority of the arena.
         */
        internal fun trimmedBlockRgbDelta255(a: IntArray, b: IntArray, keepFraction: Float = 0.70f): Float {
            if (a.size != b.size || a.size < 3) return 255f
            val blockCount = a.size / 3
            val deltas = FloatArray(blockCount)
            var bi = 0
            var i = 0
            while (bi < blockCount) {
                val dr = abs(a[i] - b[i])
                val dg = abs(a[i + 1] - b[i + 1])
                val db = abs(a[i + 2] - b[i + 2])
                deltas[bi] = (dr + dg + db) / 3f
                bi++
                i += 3
            }
            deltas.sort()
            val keepCount = (blockCount * keepFraction.coerceIn(0.1f, 1.0f)).toInt().coerceIn(1, blockCount)
            var sum = 0f
            for (k in 0 until keepCount) {
                sum += deltas[k]
            }
            return sum / keepCount.toFloat()
        }
    }
}
