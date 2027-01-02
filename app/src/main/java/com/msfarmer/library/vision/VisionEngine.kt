package com.msfarmer.library.vision

import com.msfarmer.library.model.MatchResult
import com.msfarmer.library.model.NormalizedRect
import com.msfarmer.library.model.TemplateId
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin Normalized Cross-Correlation (NCC) + RGB color distance template matcher
 * and frame stagnation detector.
 */
class VisionEngine(
    private val analysisWidth: Int = 360,
    private val defaultSearchMargin: Float = 0.05f,
    private val maxColorDistance: Float = 0.14f,
    private val maxChromaDiff: Float = 0.14f,
    private val maxQuadrantColorDistance: Float = 0.22f
) {

    private var preparedPixelBuffer: IntArray? = null

    private class IdentityImageKey(val image: RgbImage) {
        override fun equals(other: Any?): Boolean = other is IdentityImageKey && image === other.image
        override fun hashCode(): Int = System.identityHashCode(image)
    }

    private data class TemplateStatsCacheKey(
        val id: TemplateId,
        val tplW: Int,
        val tplH: Int,
        val imageKey: IdentityImageKey
    )

    private val templateStatsCache = LinkedHashMap<TemplateStatsCacheKey, TemplateStats>(32, 0.75f, true)
    internal var templateStatsCacheHits: Int = 0
    internal var templateStatsCacheMisses: Int = 0

    private fun getOrComputeTemplateStats(template: VisionTemplate, tplW: Int, tplH: Int): TemplateStats {
        val key = TemplateStatsCacheKey(template.id, tplW, tplH, IdentityImageKey(template.image))
        synchronized(templateStatsCache) {
            val cached = templateStatsCache[key]
            if (cached != null) {
                templateStatsCacheHits++
                return cached
            }
            templateStatsCacheMisses++
            val scaledTemplate = template.image.resize(tplW, tplH)
            val stats = computeTemplateStats(scaledTemplate)
            templateStatsCache[key] = stats
            if (templateStatsCache.size > MAX_TEMPLATE_STATS_CACHE) {
                val it = templateStatsCache.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return stats
        }
    }

    fun prepareFrame(rawFrame: RgbImage): RgbImage {
        if (rawFrame.width <= analysisWidth) return rawFrame
        val (dstW, dstH) = CoordinateMapper.analysisDimensions(rawFrame.width, rawFrame.height, analysisWidth)
        val needed = dstW * dstH
        val buf = preparedPixelBuffer?.takeIf { it.size == needed }
            ?: IntArray(needed).also { preparedPixelBuffer = it }
        return rawFrame.resize(dstW, dstH, buf)
    }

    fun matchTemplate(
        preparedFrame: RgbImage,
        template: VisionTemplate,
        threshold: Float = 0.85f,
        searchMargin: Float = defaultSearchMargin,
        overrideSearchRoi: NormalizedRect? = null
    ): MatchResult {
        val fw = preparedFrame.width
        val fh = preparedFrame.height

        // Target template size in the prepared frame's coordinate space
        val expectedTplW = (template.roi.width * fw).roundToInt().coerceIn(4, fw)
        val expectedTplH = (template.roi.height * fh).roundToInt().coerceIn(4, fh)

        // Expanded search ROI around the saved template ROI; for RESULT_OK_BTN and
        // DIFFICULTY_DETAIL_BTN, widen automatically to cover vertical modal/row positions.
        val expandedRoi = template.roi.expanded(searchMargin)
        val searchRoi = overrideSearchRoi ?: when (template.id) {
            TemplateId.START_QUEST_BTN -> unionRect(expandedRoi, TemplateId.START_QUEST_BTN.defaultRoi)
            TemplateId.RESULT_OK_BTN -> unionRect(expandedRoi, TemplateId.RESULT_OK_BTN.defaultRoi)
            TemplateId.MODAL_OK_BTN -> unionRect(expandedRoi, TemplateId.MODAL_OK_BTN.defaultRoi)
            TemplateId.DIFFICULTY_DETAIL_BTN -> unionRect(expandedRoi, TemplateId.DIFFICULTY_DETAIL_BTN.defaultRoi)
            TemplateId.CLEARED_STAMP -> unionRect(expandedRoi, TemplateId.CLEARED_STAMP.defaultRoi)
            TemplateId.EXTRA_CHANCE_GIVE_UP_BTN -> unionRect(expandedRoi, TemplateId.EXTRA_CHANCE_GIVE_UP_BTN.defaultRoi)
            TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN -> unionRect(expandedRoi, TemplateId.EXTRA_CHANCE_FINAL_CONFIRM_BTN.defaultRoi)
            TemplateId.CONFIRM_YES_BTN -> unionRect(expandedRoi, TemplateId.CONFIRM_YES_BTN.defaultRoi)
            TemplateId.INSUFFICIENT_POINTS_POPUP -> unionRect(expandedRoi, TemplateId.INSUFFICIENT_POINTS_POPUP.defaultRoi)
            TemplateId.USE_GOLDEN_BELL_BTN -> unionRect(expandedRoi, TemplateId.USE_GOLDEN_BELL_BTN.defaultRoi)
            TemplateId.GOLDEN_BELL_ZERO_PT_OPTION -> unionRect(expandedRoi, TemplateId.GOLDEN_BELL_ZERO_PT_OPTION.defaultRoi)
            else -> expandedRoi
        }
        val searchRect = CoordinateMapper.toPixelRect(searchRoi, fw, fh)

        val tplW = expectedTplW.coerceAtMost(searchRect.width)
        val tplH = expectedTplH.coerceAtMost(searchRect.height)
        if (tplW < 3 || tplH < 3 || searchRect.width < tplW || searchRect.height < tplH) {
            return MatchResult(
                templateId = template.id,
                matched = false,
                score = 0f,
                nccScore = 0f,
                colorDistance = 1f,
                centerNormX = template.roi.centerX,
                centerNormY = template.roi.centerY
            )
        }

        val tplStats = getOrComputeTemplateStats(template, tplW, tplH)
        val frameLuma = extractPatchLuma(preparedFrame, searchRect)

        val maxDx = searchRect.width - tplW
        val maxDy = searchRect.height - tplH

        var bestDx = 0
        var bestDy = 0
        var bestNcc = -1f
        var secondDx = -1
        var secondDy = -1
        var secondNcc = -1f

        // Use full 1px search for compact templates or small windows so high-frequency icons
        // (e.g. MENU bars, sharp text) never miss their true 1px peak due to coarse-step aliasing.
        val step = if ((maxDx >= 6 || maxDy >= 6) && tplW > 48 && tplH > 48 && (maxDx * maxDy) > 1200) 2 else 1
        var dy = 0
        while (dy <= maxDy) {
            var dx = 0
            while (dx <= maxDx) {
                val ncc = computeNcc(
                    frameLuma = frameLuma,
                    patchWidth = searchRect.width,
                    dx = dx,
                    dy = dy,
                    tpl = tplStats
                )
                if (ncc > bestNcc) {
                    val distinctFromOldBest = bestNcc > -1f &&
                        (abs(dx - bestDx) >= 4 || abs(dy - bestDy) >= 4)
                    if (distinctFromOldBest && bestNcc > secondNcc) {
                        secondNcc = bestNcc
                        secondDx = bestDx
                        secondDy = bestDy
                    }
                    bestNcc = ncc
                    bestDx = dx
                    bestDy = dy
                } else if (ncc > secondNcc && (abs(dx - bestDx) >= 4 || abs(dy - bestDy) >= 4)) {
                    secondNcc = ncc
                    secondDx = dx
                    secondDy = dy
                }
                dx += step
            }
            dy += step
        }

        // Fine pass around top-2 spatially distinct coarse peaks (separated by >= 4 px)
        if (step > 1) {
            val peak1Dx = bestDx
            val peak1Dy = bestDy
            val peaks = ArrayList<Pair<Int, Int>>(2)
            peaks.add(peak1Dx to peak1Dy)
            if (secondDx >= 0 && secondDy >= 0) {
                peaks.add(secondDx to secondDy)
            }
            for ((px, py) in peaks) {
                val refineMinX = (px - 2).coerceAtLeast(0)
                val refineMaxX = (px + 2).coerceAtMost(maxDx)
                val refineMinY = (py - 2).coerceAtLeast(0)
                val refineMaxY = (py + 2).coerceAtMost(maxDy)
                for (ry in refineMinY..refineMaxY) {
                    for (rx in refineMinX..refineMaxX) {
                        val ncc = computeNcc(
                            frameLuma = frameLuma,
                            patchWidth = searchRect.width,
                            dx = rx,
                            dy = ry,
                            tpl = tplStats
                        )
                        if (ncc > bestNcc) {
                            bestNcc = ncc
                            bestDx = rx
                            bestDy = ry
                        }
                    }
                }
            }
        }

        // Half-pixel phase refinement at the best integer peak to recover NCC lost to
        // 0.3..0.5px downscale phase shifts on crisp icons/strokes without blurring distinct glyphs.
        bestNcc = refineSubPixelPeak(
            frameLuma = frameLuma,
            patchWidth = searchRect.width,
            patchHeight = searchRect.height,
            bestDx = bestDx,
            bestDy = bestDy,
            bestNcc = bestNcc,
            tpl = tplStats
        )

        val clampedNcc = bestNcc.coerceIn(0f, 1f)
        val colorCheck = computeColorMetrics(
            frame = preparedFrame,
            originX = searchRect.left + bestDx,
            originY = searchRect.top + bestDy,
            tplStats = tplStats
        )

        // Forest mist, Volcano heat haze, and Frozen/Blizzard icy frost overlays can tint the bottom
        // playfield border around TURN_INDICATOR (up to ~0.22 RGB dist at 35% frost); tolerate this
        // ONLY on TURN_INDICATOR when NCC shape match is very strong (>= 0.90), keeping strict 0.14f
        // color guardrails untouched on all safety & Orb-adjacent buttons.
        val allowTintedAnchor = template.id == TemplateId.TURN_INDICATOR && clampedNcc >= 0.90f
        val effectiveMaxColorDist = if (allowTintedAnchor) max(maxColorDistance, 0.23f) else maxColorDistance
        val effectiveMaxChromaDiff = if (allowTintedAnchor) max(maxChromaDiff, 0.22f) else maxChromaDiff
        val effectiveMaxQuadDist = if (allowTintedAnchor) max(maxQuadrantColorDistance, 0.28f) else maxQuadrantColorDistance
        val colorRejected = colorCheck.rgbDistance > effectiveMaxColorDist ||
            colorCheck.chromaDiff > effectiveMaxChromaDiff ||
            colorCheck.maxQuadrantRgbDistance > effectiveMaxQuadDist

        // Smoothly combine NCC with color distance penalty; if color mismatch is strong, reject.
        val combinedScore = if (colorRejected) {
            val worstRgbDist = max(colorCheck.rgbDistance, colorCheck.maxQuadrantRgbDistance)
            (clampedNcc * (1f - (worstRgbDist + colorCheck.chromaDiff).coerceAtMost(0.95f)))
                .coerceAtMost(threshold - 0.15f)
                .coerceAtLeast(0f)
        } else {
            val penalty = (colorCheck.rgbDistance * 0.6f + colorCheck.chromaDiff * 0.4f).coerceIn(0f, 0.35f)
            (clampedNcc * (1f - penalty)).coerceIn(0f, 1f)
        }

        val centerPxX = searchRect.left + bestDx + tplW * 0.5f
        val centerPxY = searchRect.top + bestDy + tplH * 0.5f
        val centerNormX = (centerPxX / fw.toFloat()).coerceIn(0f, 1f)
        val centerNormY = (centerPxY / fh.toFloat()).coerceIn(0f, 1f)

        return MatchResult(
            templateId = template.id,
            matched = !colorRejected && combinedScore >= threshold,
            score = combinedScore,
            nccScore = clampedNcc,
            colorDistance = colorCheck.rgbDistance,
            centerNormX = centerNormX,
            centerNormY = centerNormY
        )
    }

    /**
     * Scans vertically across `searchRoi` (default x: 0.74..0.94, y: 0.40..0.85 for DIFFICULTY_DETAIL_BTN)
     * and returns ALL non-overlapping matches sorted top-to-bottom by `centerNormY`.
     */
    fun findAllVerticalMatches(
        preparedFrame: RgbImage,
        template: VisionTemplate,
        threshold: Float = 0.85f,
        searchRoi: NormalizedRect = TemplateId.DIFFICULTY_DETAIL_BTN.defaultRoi,
        minSeparationNormY: Float = 0.06f
    ): List<MatchResult> {
        val fw = preparedFrame.width
        val fh = preparedFrame.height
        val expectedTplW = (template.roi.width * fw).roundToInt().coerceIn(4, fw)
        val expectedTplH = (template.roi.height * fh).roundToInt().coerceIn(4, fh)
        val searchRect = CoordinateMapper.toPixelRect(searchRoi, fw, fh)

        val tplW = expectedTplW.coerceAtMost(searchRect.width)
        val tplH = expectedTplH.coerceAtMost(searchRect.height)
        if (tplW < 3 || tplH < 3 || searchRect.width < tplW || searchRect.height < tplH) {
            return emptyList()
        }

        val tplStats = getOrComputeTemplateStats(template, tplW, tplH)
        val frameLuma = extractPatchLuma(preparedFrame, searchRect)

        val maxDx = searchRect.width - tplW
        val maxDy = searchRect.height - tplH

        // Find best horizontal alignment per row dy
        val rowCandidates = mutableListOf<MatchResult>()
        for (dy in 0..maxDy) {
            var bestDx = 0
            var bestNcc = -1f
            for (dx in 0..maxDx) {
                val ncc = computeNcc(frameLuma, searchRect.width, dx, dy, tplStats)
                if (ncc > bestNcc) {
                    bestNcc = ncc
                    bestDx = dx
                }
            }
            if (bestNcc < threshold - 0.12f) continue
            val refinedNcc = refineSubPixelPeak(
                frameLuma = frameLuma,
                patchWidth = searchRect.width,
                patchHeight = searchRect.height,
                bestDx = bestDx,
                bestDy = dy,
                bestNcc = bestNcc,
                tpl = tplStats
            ).coerceIn(0f, 1f)

            val colorCheck = computeColorMetrics(
                frame = preparedFrame,
                originX = searchRect.left + bestDx,
                originY = searchRect.top + dy,
                tplStats = tplStats
            )
            val colorRejected = colorCheck.rgbDistance > maxColorDistance ||
                colorCheck.chromaDiff > maxChromaDiff ||
                colorCheck.maxQuadrantRgbDistance > maxQuadrantColorDistance
            if (colorRejected) continue

            val penalty = (colorCheck.rgbDistance * 0.6f + colorCheck.chromaDiff * 0.4f).coerceIn(0f, 0.35f)
            val combinedScore = (refinedNcc * (1f - penalty)).coerceIn(0f, 1f)
            if (combinedScore >= threshold) {
                val centerNormX = ((searchRect.left + bestDx + tplW * 0.5f) / fw.toFloat()).coerceIn(0f, 1f)
                val centerNormY = ((searchRect.top + dy + tplH * 0.5f) / fh.toFloat()).coerceIn(0f, 1f)
                rowCandidates.add(
                    MatchResult(
                        templateId = template.id,
                        matched = true,
                        score = combinedScore,
                        nccScore = refinedNcc,
                        colorDistance = colorCheck.rgbDistance,
                        centerNormX = centerNormX,
                        centerNormY = centerNormY
                    )
                )
            }
        }

        // Non-maximum suppression along Y
        val selected = mutableListOf<MatchResult>()
        for (cand in rowCandidates.sortedByDescending { it.score }) {
            val tooClose = selected.any { abs(it.centerNormY - cand.centerNormY) < minSeparationNormY }
            if (!tooClose) {
                selected.add(cand)
            }
        }
        return selected.sortedBy { it.centerNormY }
    }

    private fun unionRect(a: NormalizedRect, b: NormalizedRect): NormalizedRect = NormalizedRect(
        left = min(a.left, b.left),
        top = min(a.top, b.top),
        right = max(a.right, b.right),
        bottom = max(a.bottom, b.bottom)
    )

    private data class TemplateStats(
        val width: Int,
        val height: Int,
        val zeroMeanLuma: FloatArray,
        val normLuma: Float,
        val meanLuma: Float,
        val meanR: Float,
        val meanG: Float,
        val meanB: Float,
        val meanChroma: Float,
        val quadMeanR: FloatArray,
        val quadMeanG: FloatArray,
        val quadMeanB: FloatArray
    )

    private data class ColorMetrics(
        val rgbDistance: Float,
        val chromaDiff: Float,
        val maxQuadrantRgbDistance: Float
    )

    private fun computeTemplateStats(tpl: RgbImage): TemplateStats {
        val tw = tpl.width
        val th = tpl.height
        val n = tw * th
        val midX = (tw / 2).coerceAtLeast(1)
        val midY = (th / 2).coerceAtLeast(1)
        val luma = FloatArray(n)
        var sumLuma = 0f
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        var sumChroma = 0f
        val qSumR = FloatArray(4)
        val qSumG = FloatArray(4)
        val qSumB = FloatArray(4)
        val qCount = IntArray(4)

        var idx = 0
        for (y in 0 until th) {
            val qRow = if (y < midY) 0 else 2
            for (x in 0 until tw) {
                val p = tpl.pixels[idx]
                val r = ((p ushr 16) and 0xFF) / 255f
                val g = ((p ushr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                luma[idx] = yVal
                sumLuma += yVal
                sumR += r
                sumG += g
                sumB += b
                sumChroma += (max(r, max(g, b)) - min(r, min(g, b)))
                val q = qRow + if (x < midX) 0 else 1
                qSumR[q] += r
                qSumG[q] += g
                qSumB[q] += b
                qCount[q]++
                idx++
            }
        }

        val quadMeanR = FloatArray(4) { q -> if (qCount[q] > 0) qSumR[q] / qCount[q] else 0f }
        val quadMeanG = FloatArray(4) { q -> if (qCount[q] > 0) qSumG[q] / qCount[q] else 0f }
        val quadMeanB = FloatArray(4) { q -> if (qCount[q] > 0) qSumB[q] / qCount[q] else 0f }

        val meanLuma = sumLuma / n
        val zeroMean = FloatArray(n)
        var sqSum = 0f
        for (i in 0 until n) {
            val d = luma[i] - meanLuma
            zeroMean[i] = d
            sqSum += d * d
        }

        return TemplateStats(
            width = tw,
            height = th,
            zeroMeanLuma = zeroMean,
            normLuma = sqrt(sqSum),
            meanLuma = meanLuma,
            meanR = sumR / n,
            meanG = sumG / n,
            meanB = sumB / n,
            meanChroma = sumChroma / n,
            quadMeanR = quadMeanR,
            quadMeanG = quadMeanG,
            quadMeanB = quadMeanB
        )
    }

    /**
     * Evaluates half-pixel bilinearly shifted frame patches around (bestDx, bestDy)
     * to recover NCC lost when downscaling introduces a 0.3..0.5px phase offset on sharp icons.
     */
    private fun refineSubPixelPeak(
        frameLuma: FloatArray,
        patchWidth: Int,
        patchHeight: Int,
        bestDx: Int,
        bestDy: Int,
        bestNcc: Float,
        tpl: TemplateStats
    ): Float {
        var best = bestNcc
        val tw = tpl.width
        val th = tpl.height
        val n = tw * th
        val shifted = FloatArray(n)

        val offsets = arrayOf(
            -0.5f to 0f,
            0.5f to 0f,
            0f to -0.5f,
            0f to 0.5f,
            -0.5f to -0.5f,
            0.5f to -0.5f,
            -0.5f to 0.5f,
            0.5f to 0.5f
        )

        for ((ox, oy) in offsets) {
            val fx0 = bestDx + ox
            val fy0 = bestDy + oy
            if (fx0 < 0f || fy0 < 0f || fx0 + tw > patchWidth - 1 || fy0 + th > patchHeight - 1) {
                continue
            }
            val ix = fx0.toInt()
            val iy = fy0.toInt()
            val wx = fx0 - ix
            val wy = fy0 - iy
            val wx0 = 1f - wx
            val wy0 = 1f - wy

            var sumF = 0f
            var idx = 0
            for (y in 0 until th) {
                val r0 = (iy + y) * patchWidth + ix
                val r1 = (iy + y + 1) * patchWidth + ix
                for (x in 0 until tw) {
                    val v = frameLuma[r0 + x] * (wx0 * wy0) +
                        frameLuma[r0 + x + 1] * (wx * wy0) +
                        frameLuma[r1 + x] * (wx0 * wy) +
                        frameLuma[r1 + x + 1] * (wx * wy)
                    shifted[idx++] = v
                    sumF += v
                }
            }
            val meanF = sumF / n
            if (tpl.normLuma < 1e-4f) continue
            var dot = 0f
            var sqF = 0f
            for (i in 0 until n) {
                val df = shifted[i] - meanF
                dot += df * tpl.zeroMeanLuma[i]
                sqF += df * df
            }
            val denom = sqrt(sqF) * tpl.normLuma
            if (denom >= 1e-6f) {
                val ncc = dot / denom
                if (ncc > best) best = ncc
            }
        }
        return best
    }

    private fun extractPatchLuma(frame: RgbImage, rect: PixelRect): FloatArray {
        val w = rect.width
        val h = rect.height
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val srcRow = (rect.top + y) * frame.width + rect.left
            val dstRow = y * w
            for (x in 0 until w) {
                val p = frame.pixels[srcRow + x]
                val r = ((p ushr 16) and 0xFF) / 255f
                val g = ((p ushr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                out[dstRow + x] = 0.299f * r + 0.587f * g + 0.114f * b
            }
        }
        return out
    }

    private fun computeNcc(
        frameLuma: FloatArray,
        patchWidth: Int,
        dx: Int,
        dy: Int,
        tpl: TemplateStats
    ): Float {
        val tw = tpl.width
        val th = tpl.height
        val n = tw * th

        var sumF = 0f
        for (y in 0 until th) {
            val row = (dy + y) * patchWidth + dx
            for (x in 0 until tw) {
                sumF += frameLuma[row + x]
            }
        }
        val meanF = sumF / n

        // Handle flat/low-contrast templates safely
        if (tpl.normLuma < 1e-4f) {
            val meanDiff = abs(meanF - tpl.meanLuma)
            return (1f - meanDiff * 2f).coerceIn(0f, 1f)
        }

        var dot = 0f
        var sqF = 0f
        var ti = 0
        for (y in 0 until th) {
            val row = (dy + y) * patchWidth + dx
            for (x in 0 until tw) {
                val df = frameLuma[row + x] - meanF
                dot += df * tpl.zeroMeanLuma[ti++]
                sqF += df * df
            }
        }

        val denom = sqrt(sqF) * tpl.normLuma
        if (denom < 1e-6f) return 0f
        return dot / denom
    }

    private fun computeColorMetrics(
        frame: RgbImage,
        originX: Int,
        originY: Int,
        tplStats: TemplateStats
    ): ColorMetrics {
        val tw = tplStats.width
        val th = tplStats.height
        val n = tw * th
        val midX = (tw / 2).coerceAtLeast(1)
        val midY = (th / 2).coerceAtLeast(1)
        var sumR = 0f
        var sumG = 0f
        var sumB = 0f
        var sumChroma = 0f
        val qSumR = FloatArray(4)
        val qSumG = FloatArray(4)
        val qSumB = FloatArray(4)
        val qCount = IntArray(4)

        for (y in 0 until th) {
            val row = (originY + y) * frame.width + originX
            val qRow = if (y < midY) 0 else 2
            for (x in 0 until tw) {
                val p = frame.pixels[row + x]
                val r = ((p ushr 16) and 0xFF) / 255f
                val g = ((p ushr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                sumR += r
                sumG += g
                sumB += b
                sumChroma += (max(r, max(g, b)) - min(r, min(g, b)))
                val q = qRow + if (x < midX) 0 else 1
                qSumR[q] += r
                qSumG[q] += g
                qSumB[q] += b
                qCount[q]++
            }
        }

        val meanR = sumR / n
        val meanG = sumG / n
        val meanB = sumB / n
        val meanChroma = sumChroma / n

        val dr = meanR - tplStats.meanR
        val dg = meanG - tplStats.meanG
        val db = meanB - tplStats.meanB
        // Normalize Euclidean RGB distance by sqrt(3) so it lies in [0, 1]
        val rgbDist = sqrt((dr * dr + dg * dg + db * db) / 3f)
        val chromaDiff = abs(meanChroma - tplStats.meanChroma)

        var maxQuadDist = 0f
        for (q in 0 until 4) {
            val cnt = qCount[q]
            if (cnt <= 0) continue
            val qdr = (qSumR[q] / cnt) - tplStats.quadMeanR[q]
            val qdg = (qSumG[q] / cnt) - tplStats.quadMeanG[q]
            val qdb = (qSumB[q] / cnt) - tplStats.quadMeanB[q]
            val qDist = sqrt((qdr * qdr + qdg * qdg + qdb * qdb) / 3f)
            if (qDist > maxQuadDist) maxQuadDist = qDist
        }

        return ColorMetrics(
            rgbDistance = rgbDist,
            chromaDiff = chromaDiff,
            maxQuadrantRgbDistance = maxQuadDist
        )
    }

    companion object {
        private const val MAX_TEMPLATE_STATS_CACHE = 64
    }
}

/**
 * Lightweight frame-to-frame difference detector for loading screens, animations, and scroll stagnation.
 */
class FrameDiffDetector(
    private val sampleCols: Int = 24,
    private val sampleRows: Int = 32
) {
    private var previousSample: FloatArray? = null

    fun computeDiffAndUpdate(frame: RgbImage): Float {
        val current = sample(frame)
        val prev = previousSample
        previousSample = current
        if (prev == null || prev.size != current.size) return 1f

        var sumDiff = 0f
        for (i in current.indices) {
            sumDiff += abs(current[i] - prev[i])
        }
        return (sumDiff / current.size).coerceIn(0f, 1f)
    }

    fun reset() {
        previousSample = null
    }

    private fun sample(frame: RgbImage): FloatArray {
        val cols = sampleCols.coerceAtMost(frame.width)
        val rows = sampleRows.coerceAtMost(frame.height)
        val out = FloatArray(cols * rows * 3)
        var idx = 0
        for (r in 0 until rows) {
            val y = ((r + 0.5f) * frame.height / rows).toInt().coerceIn(0, frame.height - 1)
            val rowOffset = y * frame.width
            for (c in 0 until cols) {
                val x = ((c + 0.5f) * frame.width / cols).toInt().coerceIn(0, frame.width - 1)
                val p = frame.pixels[rowOffset + x]
                out[idx++] = ((p ushr 16) and 0xFF) / 255f
                out[idx++] = ((p ushr 8) and 0xFF) / 255f
                out[idx++] = (p and 0xFF) / 255f
            }
        }
        return out
    }
}
