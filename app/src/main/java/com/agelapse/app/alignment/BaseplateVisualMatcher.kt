package com.agelapse.app.alignment

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Direct sub-pixel visual face matcher against the project Baseplate.
 *
 * Neural landmarks operate on a ~192px tensor with +-2..6 px frame-to-frame jitter, which
 * masks real differences between close selfies in a batch. This matcher measures what the
 * human eye sees when flickering Baseplate <-> Candidate:
 *  1. Sub-pixel locks candidate onto baseplate (via BaseplateRegistrationRefiner) so 2D roll,
 *     shift, and zoom differences vanish before comparison.
 *  2. Evaluates strictly inside an inner-face elliptical mask (zero background, hair edges,
 *     neck, or body pixels) on local-contrast-normalized pixels (invariant to brightness,
 *     exposure, white balance, and smooth directional lighting gradients).
 *  3. Combines:
 *     - Vector gradient-orientation NCC (measures exact sub-pixel edge alignment of eye sockets,
 *       nose bridge, nostrils, and midface structure)
 *     - Multi-zone sub-pixel feature wobble (measures actual pixel jump of nose tip/nostrils,
 *       eye sockets, nasal bridge, and cheekbones after eyes lock)
 *     - Whole-face-interior local-contrast NCC
 */
object BaseplateVisualMatcher {

    const val CANONICAL_SIZE = 192
    private const val CANONICAL_FACE_SIZE = 0.26f
    private const val CANONICAL_EYE_Y = 0.43f

    private val defaultInteriorMaskCache = ConcurrentHashMap<Int, FloatArray>()

    data class VisualMatchResult(
        val visualScore: Float,          // 0.0 .. 1.0 combined direct visual face match
        val edgeSimilarity: Float,       // 0.0 .. 1.0 vector gradient-orientation NCC
        val wobbleScore: Float,          // 0.0 .. 1.0 from multi-zone sub-pixel displacement
        val faceNccScore: Float,         // 0.0 .. 1.0 face-interior local-contrast NCC
        val wobblePx: Float,             // weighted RMS pixel jump across face zones (192px space)
        val refinedAlignment: FaceAlignment
    )

    data class PureVisualMetrics(
        val visualScore: Float,
        val edgeSimilarity: Float,
        val wobbleScore: Float,
        val faceNccScore: Float,
        val wobblePx: Float,
        val delta: BaseplateRegistrationRefiner.RegistrationDelta
    )

    /**
     * Immutable, thread-safe precomputed Baseplate template for fast batch visual matching.
     */
    class PreparedVisualBaseplate internal constructor(
        internal val size: Int,
        internal val baseFullGray: FloatArray,
        internal val baseMatrix: Matrix?,
        internal val baseOtherBoxes: List<FaceBox>,
        internal val preparedRefiner: BaseplateRegistrationRefiner.PreparedBaseplate,
        internal val faceMask: FloatArray,
        internal val supportMask: BooleanArray,
        internal val baseNorm: FloatArray,
        internal val baseSmooth: FloatArray
    )

    private data class FaceZone(
        val cx: Float,
        val cy: Float,
        val radius: Int,
        val weight: Float
    )

    // 6 anatomical zones inside the 192x192 canonical face (eyes at y=82.5, IOD=50px)
    private val FACE_ZONES = listOf(
        FaceZone(cx = 96f, cy = 114f, radius = 16, weight = 0.36f),  // nose tip & nostrils
        FaceZone(cx = 70f, cy = 83f, radius = 14, weight = 0.18f),   // viewer-left eye socket
        FaceZone(cx = 122f, cy = 83f, radius = 14, weight = 0.18f),  // viewer-right eye socket
        FaceZone(cx = 96f, cy = 84f, radius = 12, weight = 0.14f),   // glabella / upper nasal bridge
        FaceZone(cx = 68f, cy = 104f, radius = 12, weight = 0.07f),  // viewer-left upper cheekbone
        FaceZone(cx = 124f, cy = 104f, radius = 12, weight = 0.07f)  // viewer-right upper cheekbone
    )

    fun prepareVisualBaseplate(
        baseplateBitmap: Bitmap,
        baseplateAlignment: FaceAlignment,
        baseOtherBoxes: List<FaceBox> = emptyList(),
        size: Int = CANONICAL_SIZE
    ): PreparedVisualBaseplate {
        val baseMatrix = buildCanonicalMatrix(baseplateBitmap.width, baseplateBitmap.height, baseplateAlignment, size)
        val basePatch = renderCanonicalPatch(baseplateBitmap, baseMatrix, size)
        val baseGray = try {
            bitmapToGrayFloat(basePatch)
        } finally {
            basePatch.recycle()
        }
        val excludedBase = if (baseOtherBoxes.isNotEmpty()) {
            buildExcludedMask(
                size = size,
                baseMatrix = baseMatrix,
                baseOtherBoxes = baseOtherBoxes,
                candMatrix = baseMatrix,
                candOtherBoxes = emptyList()
            )
        } else null
        return prepareVisualBaseplateFromGray(
            baseFullGray = baseGray,
            size = size,
            excludedMask = excludedBase,
            baseMatrix = baseMatrix,
            baseOtherBoxes = baseOtherBoxes
        )
    }

    internal fun prepareVisualBaseplateFromGray(
        baseFullGray: FloatArray,
        size: Int = CANONICAL_SIZE,
        excludedMask: BooleanArray? = null,
        baseMatrix: Matrix? = null,
        baseOtherBoxes: List<FaceBox> = emptyList()
    ): PreparedVisualBaseplate {
        val preparedRefiner = BaseplateRegistrationRefiner.prepareBaseplateFromGray(
            baseFullGray = baseFullGray,
            fullSize = size,
            excludedMaskFull = excludedMask,
            baseMatrix = baseMatrix,
            baseOtherBoxes = baseOtherBoxes
        )
        val faceMask = getOrBuildFaceInteriorMask(size, excludedMask)
        val supportMask = BooleanArray(size * size) { i -> faceMask[i] > 1e-4f }
        val baseNorm = maskedLocalContrastNorm(baseFullGray, supportMask, faceMask, size, radius = 6)
        val baseSmooth = maskedBoxBlur(baseNorm, supportMask, size, radius = 1)
        return PreparedVisualBaseplate(
            size = size,
            baseFullGray = baseFullGray,
            baseMatrix = baseMatrix,
            baseOtherBoxes = baseOtherBoxes,
            preparedRefiner = preparedRefiner,
            faceMask = faceMask,
            supportMask = supportMask,
            baseNorm = baseNorm,
            baseSmooth = baseSmooth
        )
    }

    /**
     * Fast batch path: aligns and scores [candidateBitmap] against a precomputed [preparedBaseplate].
     */
    fun matchToPreparedBaseplate(
        preparedBaseplate: PreparedVisualBaseplate,
        candidateBitmap: Bitmap,
        candidateAlignment: FaceAlignment,
        candOtherBoxes: List<FaceBox> = emptyList()
    ): VisualMatchResult {
        val size = preparedBaseplate.size
        val candMatrix = buildCanonicalMatrix(candidateBitmap.width, candidateBitmap.height, candidateAlignment, size)
        val candPatch = renderCanonicalPatch(candidateBitmap, candMatrix, size)
        return try {
            val candGray = bitmapToGrayFloat(candPatch)
            val pure = if (candOtherBoxes.isEmpty()) {
                evaluateWithPreparedBaseplate(preparedBaseplate, candGray)
            } else {
                val excludedMask = buildExcludedMask(
                    size = size,
                    baseMatrix = preparedBaseplate.baseMatrix ?: candMatrix,
                    baseOtherBoxes = preparedBaseplate.baseOtherBoxes,
                    candMatrix = candMatrix,
                    candOtherBoxes = candOtherBoxes
                )
                evaluateCanonicalGray(preparedBaseplate.baseFullGray, candGray, size, excludedMask)
            }
            val refined = if (pure.delta.accepted) {
                BaseplateRegistrationRefiner.applyDeltaToAlignment(candidateAlignment, pure.delta)
            } else {
                candidateAlignment
            }
            VisualMatchResult(
                visualScore = pure.visualScore,
                edgeSimilarity = pure.edgeSimilarity,
                wobbleScore = pure.wobbleScore,
                faceNccScore = pure.faceNccScore,
                wobblePx = pure.wobblePx,
                refinedAlignment = refined
            )
        } finally {
            candPatch.recycle()
        }
    }

    /**
     * Sub-pixel aligns [candidateBitmap] against [baseplateBitmap] and computes direct visual
     * face-interior structural similarity, returning both the visual score and the refined alignment.
     */
    fun matchToBaseplate(
        baseplateBitmap: Bitmap,
        baseplateAlignment: FaceAlignment,
        candidateBitmap: Bitmap,
        candidateAlignment: FaceAlignment,
        baseOtherBoxes: List<FaceBox> = emptyList(),
        candOtherBoxes: List<FaceBox> = emptyList()
    ): VisualMatchResult {
        val baseMatrix = buildCanonicalMatrix(baseplateBitmap.width, baseplateBitmap.height, baseplateAlignment, CANONICAL_SIZE)
        val candMatrix = buildCanonicalMatrix(candidateBitmap.width, candidateBitmap.height, candidateAlignment, CANONICAL_SIZE)
        val basePatch = renderCanonicalPatch(baseplateBitmap, baseMatrix, CANONICAL_SIZE)
        val candPatch = renderCanonicalPatch(candidateBitmap, candMatrix, CANONICAL_SIZE)
        return try {
            val baseGray = bitmapToGrayFloat(basePatch)
            val candGray = bitmapToGrayFloat(candPatch)
            val excludedMask = buildExcludedMask(
                size = CANONICAL_SIZE,
                baseMatrix = baseMatrix,
                baseOtherBoxes = baseOtherBoxes,
                candMatrix = candMatrix,
                candOtherBoxes = candOtherBoxes
            )
            val pure = evaluateCanonicalGray(baseGray, candGray, CANONICAL_SIZE, excludedMask)
            val refined = if (pure.delta.accepted) {
                BaseplateRegistrationRefiner.applyDeltaToAlignment(candidateAlignment, pure.delta)
            } else {
                candidateAlignment
            }
            VisualMatchResult(
                visualScore = pure.visualScore,
                edgeSimilarity = pure.edgeSimilarity,
                wobbleScore = pure.wobbleScore,
                faceNccScore = pure.faceNccScore,
                wobblePx = pure.wobblePx,
                refinedAlignment = refined
            )
        } finally {
            basePatch.recycle()
            candPatch.recycle()
        }
    }

    fun evaluateWithPreparedBaseplate(
        prepared: PreparedVisualBaseplate,
        candFullGray: FloatArray
    ): PureVisualMetrics {
        val size = prepared.size
        val delta = BaseplateRegistrationRefiner.solveWithPreparedBaseplate(
            prepared = prepared.preparedRefiner,
            candFullGray = candFullGray
        )
        val warpedCandGray = if (delta.accepted) {
            warpGray(candFullGray, size, delta.tx, delta.ty, delta.dScale, delta.dRollRad)
        } else {
            candFullGray
        }

        val faceMask = prepared.faceMask
        val supportMask = prepared.supportMask
        val baseNorm = prepared.baseNorm
        val baseSmooth = prepared.baseSmooth

        val candNorm = maskedLocalContrastNorm(warpedCandGray, supportMask, faceMask, size, radius = 6)
        val candSmooth = maskedBoxBlur(candNorm, supportMask, size, radius = 1)
        return computeVisualSignals(size, faceMask, supportMask, baseNorm, candNorm, baseSmooth, candSmooth, delta)
    }

    /**
     * Pure-JVM entry point for direct float-gray visual face matching and unit testing.
     */
    fun evaluateCanonicalGray(
        baseFullGray: FloatArray,
        candFullGray: FloatArray,
        size: Int = CANONICAL_SIZE,
        excludedMask: BooleanArray? = null
    ): PureVisualMetrics {
        val prepared = prepareVisualBaseplateFromGray(baseFullGray, size, excludedMask)
        return evaluateWithPreparedBaseplate(prepared, candFullGray)
    }

    private fun computeVisualSignals(
        size: Int,
        faceMask: FloatArray,
        supportMask: BooleanArray,
        baseNorm: FloatArray,
        candNorm: FloatArray,
        baseSmooth: FloatArray,
        candSmooth: FloatArray,
        delta: BaseplateRegistrationRefiner.RegistrationDelta
    ): PureVisualMetrics {
        // 4. Signal 1: Vector gradient-orientation NCC on local-contrast-normalized face interior
        val gradNcc = computeVectorGradientNcc(baseSmooth, candSmooth, faceMask, size)
        val edgeSim = ((gradNcc - 0.05f) / 0.90f).coerceIn(0f, 1f)

        // 5. Signal 2: Multi-zone sub-pixel feature wobble (direct flicker-jump measurement)
        val scaleTo192 = size / 192f
        var sumW = 0.0
        var sumWDispSq = 0.0
        for (zone in FACE_ZONES) {
            val zcx = zone.cx * scaleTo192
            val zcy = zone.cy * scaleTo192
            val zRad = (zone.radius * scaleTo192).toInt().coerceAtLeast(6)
            val (dx, dy, peakNcc) = measureZoneShift(baseNorm, candNorm, supportMask, size, zcx, zcy, zRad, maxShift = 6)
            val dispPx = if (peakNcc >= 0.25f) {
                hypot(dx.toDouble(), dy.toDouble()) / scaleTo192
            } else {
                // Uncorrelated zone (heavy pose turn or occlusion) -> strong displacement penalty
                5.0
            }
            sumW += zone.weight.toDouble()
            sumWDispSq += zone.weight.toDouble() * dispPx * dispPx
        }
        val wobblePx = if (sumW > 1e-6) sqrt(sumWDispSq / sumW).toFloat() else 0f
        val wobbleScore = exp((-0.5 * (wobblePx / 2.6) * (wobblePx / 2.6))).toFloat().coerceIn(0f, 1f)

        // 6. Signal 3: Whole-face-interior local-contrast NCC
        val faceNcc = computeMaskedWeightedNcc(baseNorm, candNorm, faceMask, size)
        val faceNccScore = ((faceNcc - 0.05f) / 0.90f).coerceIn(0f, 1f)

        val visualScore = (0.44f * edgeSim + 0.34f * wobbleScore + 0.22f * faceNccScore).coerceIn(0.02f, 1f)

        return PureVisualMetrics(
            visualScore = visualScore,
            edgeSimilarity = edgeSim,
            wobbleScore = wobbleScore,
            faceNccScore = faceNccScore,
            wobblePx = wobblePx,
            delta = delta
        )
    }

    private fun getOrBuildFaceInteriorMask(size: Int, excluded: BooleanArray? = null): FloatArray {
        if (excluded != null) return buildFaceInteriorMask(size, excluded)
        return defaultInteriorMaskCache.getOrPut(size) { buildFaceInteriorMask(size, null) }
    }

    /**
     * Strict elliptical face-interior weight mask (zero outside eye sockets, nose, brows,
     * and upper/mid cheeks — completely ignores background, hair silhouette, ears, neck, and body).
     */
    internal fun buildFaceInteriorMask(size: Int, excluded: BooleanArray? = null): FloatArray {
        val mask = FloatArray(size * size)
        val cx = size * 0.5f
        val cyEye = size * CANONICAL_EYE_Y
        val cyMask = cyEye + 0.08f * size
        val rxMax = 0.245f * size // ~47px at 192 (0.94 * IOD — safely inside cheek edges!)
        val ryMax = 0.255f * size // ~49px at 192 (from brows down to upper lip / nose base!)

        for (y in 4 until size - 4) {
            val ny = (y - cyMask) / ryMax
            val ny2 = ny * ny
            if (ny2 >= 1f) continue
            val row = y * size
            for (x in 4 until size - 4) {
                val idx = row + x
                if (excluded != null && excluded[idx]) continue
                val nx = (x - cx) / rxMax
                val r2 = nx * nx + ny2
                if (r2 >= 1f) continue
                val edgeFade = if (r2 > 0.70f) ((1f - r2) / 0.30f).coerceIn(0f, 1f) else 1f

                // Emphasize rigid eye sockets + nasal structure where 3D pose jump is most visible
                val dxL = (x - (cx - 0.13f * size)) / (0.095f * size)
                val dyE = (y - cyEye) / (0.075f * size)
                val eyeL = exp((-(dxL * dxL + dyE * dyE)).toDouble()).toFloat()

                val dxR = (x - (cx + 0.13f * size)) / (0.095f * size)
                val eyeR = exp((-(dxR * dxR + dyE * dyE)).toDouble()).toFloat()

                val dxN = (x - cx) / (0.080f * size)
                val dyN = (y - (cyEye + 0.12f * size)) / (0.125f * size)
                val nose = exp((-(dxN * dxN + dyN * dyN)).toDouble()).toFloat()

                mask[idx] = (0.85f + 1.85f * (eyeL + eyeR) + 1.75f * nose) * edgeFade
            }
        }
        return mask
    }

    private fun warpGray(
        src: FloatArray,
        size: Int,
        tx: Float,
        ty: Float,
        ds: Float,
        th: Float
    ): FloatArray {
        val out = FloatArray(size * size)
        val px = size * 0.5
        val py = size * CANONICAL_EYE_Y.toDouble()
        val s = 1.0 + ds
        val sC = s * cos(th.toDouble())
        val sSn = s * sin(th.toDouble())
        for (y in 0 until size) {
            val dyP = y - py
            val row = y * size
            for (x in 0 until size) {
                val dxP = x - px
                val u = px + (sC * dxP - sSn * dyP) + tx
                val v = py + (sSn * dxP + sC * dyP) + ty
                out[row + x] = sampleBilinear(src, size, u, v).toFloat()
            }
        }
        return out
    }

    /**
     * Local contrast normalization using strictly-masked box blur so ZERO pixels outside
     * [supportMask] ever leak into the normalized face interior.
     */
    private fun maskedLocalContrastNorm(
        gray: FloatArray,
        supportMask: BooleanArray,
        weightMask: FloatArray,
        size: Int,
        radius: Int
    ): FloatArray {
        val blur = maskedBoxBlur(gray, supportMask, size, radius)
        val out = FloatArray(size * size)
        var sumW = 0.0
        var sumSq = 0.0
        for (i in gray.indices) {
            if (!supportMask[i]) continue
            val hp = gray[i] - blur[i]
            out[i] = hp
            val w = weightMask[i].toDouble()
            if (w > 1e-4) {
                sumW += w
                sumSq += w * hp * hp
            }
        }
        val std = if (sumW > 1e-6) sqrt(sumSq / sumW).toFloat().coerceAtLeast(1e-3f) else 1f
        val inv = 1f / std
        for (i in out.indices) {
            if (supportMask[i]) out[i] *= inv
        }
        return out
    }

    private fun maskedBoxBlur(
        src: FloatArray,
        supportMask: BooleanArray,
        size: Int,
        radius: Int
    ): FloatArray {
        val valTmp = FloatArray(size * size)
        val wTmp = FloatArray(size * size)
        val out = FloatArray(size * size)

        for (y in 0 until size) {
            val row = y * size
            var sumV = 0f
            var sumW = 0f
            for (k in -radius..radius) {
                val xi = k.coerceIn(0, size - 1)
                val idx = row + xi
                if (supportMask[idx]) {
                    sumV += src[idx]
                    sumW += 1f
                }
            }
            for (x in 0 until size) {
                valTmp[row + x] = sumV
                wTmp[row + x] = sumW
                val remIdx = row + (x - radius).coerceIn(0, size - 1)
                val addIdx = row + (x + radius + 1).coerceIn(0, size - 1)
                if (supportMask[addIdx]) {
                    sumV += src[addIdx]
                    sumW += 1f
                }
                if (supportMask[remIdx]) {
                    sumV -= src[remIdx]
                    sumW -= 1f
                }
            }
        }

        for (x in 0 until size) {
            var sumV = 0f
            var sumW = 0f
            for (k in -radius..radius) {
                val idx = k.coerceIn(0, size - 1) * size + x
                sumV += valTmp[idx]
                sumW += wTmp[idx]
            }
            for (y in 0 until size) {
                val idx = y * size + x
                out[idx] = if (supportMask[idx] && sumW > 1e-4f) sumV / sumW else 0f
                val remIdx = (y - radius).coerceIn(0, size - 1) * size + x
                val addIdx = (y + radius + 1).coerceIn(0, size - 1) * size + x
                sumV += valTmp[addIdx] - valTmp[remIdx]
                sumW += wTmp[addIdx] - wTmp[remIdx]
            }
        }
        return out
    }

    /**
     * Vector gradient-orientation normalized cross-correlation strictly inside [mask].
     * Invariant to global brightness/contrast and smooth illumination gradients.
     */
    private fun computeVectorGradientNcc(
        base: FloatArray,
        cand: FloatArray,
        mask: FloatArray,
        size: Int
    ): Float {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (y in 2 until size - 2) {
            val row = y * size
            val rowUp = (y - 1) * size
            val rowDn = (y + 1) * size
            for (x in 2 until size - 2) {
                val idx = row + x
                val w = mask[idx].toDouble()
                if (w <= 1e-4) continue
                // Require 4-neighbors inside face mask so mask boundary itself never creates a fake edge
                if (mask[idx - 1] <= 1e-4f || mask[idx + 1] <= 1e-4f ||
                    mask[rowUp + x] <= 1e-4f || mask[rowDn + x] <= 1e-4f
                ) continue

                val gxa = 0.5 * (base[idx + 1] - base[idx - 1])
                val gya = 0.5 * (base[rowDn + x] - base[rowUp + x])
                val gxb = 0.5 * (cand[idx + 1] - cand[idx - 1])
                val gyb = 0.5 * (cand[rowDn + x] - cand[rowUp + x])

                dot += w * (gxa * gxb + gya * gyb)
                normA += w * (gxa * gxa + gya * gya)
                normB += w * (gxb * gxb + gyb * gyb)
            }
        }
        val denom = sqrt(normA * normB)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }

    private fun computeMaskedWeightedNcc(
        base: FloatArray,
        cand: FloatArray,
        mask: FloatArray,
        size: Int
    ): Float {
        var sumW = 0.0
        var meanA = 0.0
        var meanB = 0.0
        for (i in base.indices) {
            val w = mask[i].toDouble()
            if (w <= 1e-4) continue
            sumW += w
            meanA += w * base[i]
            meanB += w * cand[i]
        }
        if (sumW <= 1e-6) return 0f
        meanA /= sumW
        meanB /= sumW

        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (i in base.indices) {
            val w = mask[i].toDouble()
            if (w <= 1e-4) continue
            val da = base[i] - meanA
            val db = cand[i] - meanB
            num += w * da * db
            denA += w * da * da
            denB += w * db * db
        }
        val denom = sqrt(denA * denB)
        return if (denom > 1e-9) (num / denom).toFloat() else 0f
    }

    /**
     * Coarse-to-fine local NCC search measuring actual pixel shift (dx, dy) of one anatomical
     * face zone between sub-pixel-locked [baseNorm] and [candNorm].
     */
    private fun measureZoneShift(
        baseNorm: FloatArray,
        candNorm: FloatArray,
        supportMask: BooleanArray,
        size: Int,
        zcx: Float,
        zcy: Float,
        radius: Int,
        maxShift: Int
    ): Triple<Float, Float, Float> {
        val x0 = (zcx - radius).toInt().coerceAtLeast(maxShift + 2)
        val x1 = (zcx + radius).toInt().coerceAtMost(size - maxShift - 3)
        val y0 = (zcy - radius).toInt().coerceAtLeast(maxShift + 2)
        val y1 = (zcy + radius).toInt().coerceAtMost(size - maxShift - 3)
        if (x1 <= x0 + 4 || y1 <= y0 + 4) return Triple(0f, 0f, 0f)

        val radSq = (radius * radius).toFloat()
        val maxSamples = (((y1 - y0) / 2) + 1) * (((x1 - x0) / 2) + 1)
        val zoneIdx = IntArray(maxSamples)
        val zoneBaseVal = DoubleArray(maxSamples)
        var zoneCount = 0
        for (y in y0..y1 step 2) {
            val fy = y - zcy
            val fy2 = fy * fy
            val rowB = y * size
            for (x in x0..x1 step 2) {
                val fx = x - zcx
                if (fx * fx + fy2 > radSq) continue
                val idxB = rowB + x
                if (!supportMask[idxB]) continue
                zoneIdx[zoneCount] = idxB
                zoneBaseVal[zoneCount] = baseNorm[idxB].toDouble()
                zoneCount++
            }
        }
        if (zoneCount < 12) return Triple(0f, 0f, 0f)

        fun zoneNcc(dx: Int, dy: Int): Float {
            val shift = dy * size + dx
            var num = 0.0
            var denA = 0.0
            var denB = 0.0
            var cnt = 0
            for (k in 0 until zoneCount) {
                val idxC = zoneIdx[k] + shift
                if (!supportMask[idxC]) continue
                val a = zoneBaseVal[k]
                val b = candNorm[idxC].toDouble()
                num += a * b
                denA += a * a
                denB += b * b
                cnt++
            }
            if (cnt < 12) return -1f
            val denom = sqrt(denA * denB)
            return if (denom > 1e-9) (num / denom).toFloat() else 0f
        }

        // Coarse pass (step 2)
        var bestDx = 0
        var bestDy = 0
        var bestVal = -2f
        var dy = -maxShift
        while (dy <= maxShift) {
            var dx = -maxShift
            while (dx <= maxShift) {
                val v = zoneNcc(dx, dy)
                if (v > bestVal) {
                    bestVal = v
                    bestDx = dx
                    bestDy = dy
                }
                dx += 2
            }
            dy += 2
        }

        // Fine 1px pass around coarse peak
        val cDx = bestDx
        val cDy = bestDy
        for (fdy in (cDy - 1).coerceAtLeast(-maxShift)..(cDy + 1).coerceAtMost(maxShift)) {
            for (fdx in (cDx - 1).coerceAtLeast(-maxShift)..(cDx + 1).coerceAtMost(maxShift)) {
                val v = zoneNcc(fdx, fdy)
                if (v > bestVal) {
                    bestVal = v
                    bestDx = fdx
                    bestDy = fdy
                }
            }
        }

        // Sub-pixel parabolic refinement
        var subDx = bestDx.toFloat()
        var subDy = bestDy.toFloat()
        if (abs(bestDx) < maxShift) {
            val vL = zoneNcc(bestDx - 1, bestDy)
            val vR = zoneNcc(bestDx + 1, bestDy)
            val denom = 2f * (vL - 2f * bestVal + vR)
            if (abs(denom) > 1e-4f) {
                subDx += ((vL - vR) / denom).coerceIn(-0.5f, 0.5f)
            }
        }
        if (abs(bestDy) < maxShift) {
            val vU = zoneNcc(bestDx, bestDy - 1)
            val vD = zoneNcc(bestDx, bestDy + 1)
            val denom = 2f * (vU - 2f * bestVal + vD)
            if (abs(denom) > 1e-4f) {
                subDy += ((vU - vD) / denom).coerceIn(-0.5f, 0.5f)
            }
        }
        return Triple(subDx, subDy, bestVal)
    }

    private fun buildCanonicalMatrix(
        srcWidth: Int,
        srcHeight: Int,
        alignment: FaceAlignment,
        size: Int
    ): Matrix {
        val params = ProcrustesAligner.computeRenderTransform(
            alignment = alignment,
            outputWidth = size,
            outputHeight = size,
            faceSizeFraction = CANONICAL_FACE_SIZE,
            eyeVerticalAnchor = CANONICAL_EYE_Y,
            srcWidth = srcWidth,
            srcHeight = srcHeight,
            autoFillFrame = false
        )
        return Matrix().apply {
            postTranslate(-params.pivotSrcX, -params.pivotSrcY)
            postRotate(params.rotationDeg)
            postScale(params.scale, params.scale)
            postTranslate(params.targetX, params.targetY)
        }
    }

    private fun renderCanonicalPatch(src: Bitmap, matrix: Matrix, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.rgb(128, 128, 128))
        canvas.drawBitmap(src, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun buildExcludedMask(
        size: Int,
        baseMatrix: Matrix,
        baseOtherBoxes: List<FaceBox>,
        candMatrix: Matrix,
        candOtherBoxes: List<FaceBox>
    ): BooleanArray? {
        if (baseOtherBoxes.isEmpty() && candOtherBoxes.isEmpty()) return null
        val quads = ArrayList<FloatArray>(baseOtherBoxes.size + candOtherBoxes.size)
        fun addBoxes(matrix: Matrix, boxes: List<FaceBox>) {
            val corners = FloatArray(8)
            for (b in boxes) {
                val padX = b.width * 0.08f
                val padY = b.height * 0.08f
                corners[0] = b.left - padX; corners[1] = b.top - padY
                corners[2] = b.right + padX; corners[3] = b.top - padY
                corners[4] = b.right + padX; corners[5] = b.bottom + padY
                corners[6] = b.left - padX; corners[7] = b.bottom + padY
                val mapped = FloatArray(8)
                matrix.mapPoints(mapped, corners)
                quads.add(mapped)
            }
        }
        addBoxes(baseMatrix, baseOtherBoxes)
        addBoxes(candMatrix, candOtherBoxes)
        return BaseplateRegistrationRefiner.rasterizeExcludedQuads(size, quads)
    }

    private fun bitmapToGrayFloat(bmp: Bitmap): FloatArray {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        return FloatArray(w * h) { i ->
            val c = px[i]
            0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
        }
    }

    private fun sampleBilinear(img: FloatArray, size: Int, x: Double, y: Double): Double {
        val x0 = floor(x).toInt().coerceIn(0, size - 2)
        val y0 = floor(y).toInt().coerceAtLeast(0).coerceAtMost(size - 2)
        val dx = (x - x0).coerceIn(0.0, 1.0)
        val dy = (y - y0).coerceIn(0.0, 1.0)
        val r0 = y0 * size + x0
        val r1 = (y0 + 1) * size + x0
        val top = img[r0] * (1.0 - dx) + img[r0 + 1] * dx
        val bot = img[r1] * (1.0 - dx) + img[r1 + 1] * dx
        return top * (1.0 - dy) + bot * dy
    }
}
