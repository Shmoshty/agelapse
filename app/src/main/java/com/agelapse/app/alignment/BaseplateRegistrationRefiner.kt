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
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sub-pixel Direct Image Registration Refiner against the project Baseplate.
 *
 * Neural landmark detectors (468-pt FaceMesh / ML Kit) operate on a ~192px internal tensor,
 * leaving +-2 to 6 px frame-to-frame jitter. This refiner takes the coarse landmark alignment
 * and solves a multi-scale (96 -> 192) robust Huber-IRLS Inverse-Compositional Gauss-Newton
 * 2D similarity warp (tx, ty, dScale, dRoll) directly on lighting-invariant local-contrast
 * pixels of the rigid eye + brow + nose-bridge region against the Baseplate.
 *
 * Cuts eye-line drift by ~10x (to <0.5 px in 512px space) while guarding against divergence
 * with weighted normalized cross-correlation and strict parameter clamps.
 */
object BaseplateRegistrationRefiner {

    private const val FULL_SIZE = 192
    private const val CANONICAL_FACE_SIZE = 0.26f
    private const val CANONICAL_EYE_Y = 0.43f

    private val defaultMaskCache = ConcurrentHashMap<Int, FloatArray>()

    data class RegistrationDelta(
        val tx: Float,       // shift in 192x192 aligned space
        val ty: Float,
        val dScale: Float,   // fractional scale change (s = 1 + dScale)
        val dRollRad: Float, // radians
        val nccBefore: Float,
        val nccAfter: Float,
        val accepted: Boolean
    )

    internal class PreparedLevel(
        val size: Int,
        val scaleRatio: Double,
        val px: Double,
        val py: Double,
        val maxIters: Int,
        val activeCount: Int,
        val activeDx: DoubleArray,
        val activeDy: DoubleArray,
        val activeW: DoubleArray,
        val activeT: DoubleArray,
        val activeJ0: DoubleArray,
        val activeJ1: DoubleArray,
        val activeJ2: DoubleArray,
        val activeJ3: DoubleArray
    )

    internal class PreparedNccData(
        val size: Int,
        val px: Double,
        val py: Double,
        val count: Int,
        val dx: DoubleArray,
        val dy: DoubleArray,
        val w: DoubleArray,
        val baseDiff: DoubleArray,
        val sumW: Double,
        val denA: Double
    )

    /**
     * Immutable, thread-safe precomputed Baseplate pyramid + Jacobians so batch scoring and
     * whole-project refinement never re-render, re-blur, or re-differentiate the Baseplate.
     */
    class PreparedBaseplate internal constructor(
        internal val fullSize: Int,
        internal val baseFullGray: FloatArray,
        internal val baseMatrix: Matrix?,
        internal val baseOtherBoxes: List<FaceBox>,
        internal val maskFull: FloatArray,
        internal val maskHalf: FloatArray,
        internal val baseFullNorm: FloatArray,
        internal val baseHalfNorm: FloatArray,
        internal val levelHalf: PreparedLevel,
        internal val levelFull: PreparedLevel,
        internal val nccData: PreparedNccData
    )

    fun prepareBaseplate(
        baseplateBitmap: Bitmap,
        baseplateAlignment: FaceAlignment,
        baseOtherBoxes: List<FaceBox> = emptyList(),
        fullSize: Int = FULL_SIZE
    ): PreparedBaseplate {
        val baseMatrix = buildCanonicalMatrix(baseplateBitmap.width, baseplateBitmap.height, baseplateAlignment, fullSize)
        val basePatch = renderCanonicalPatch(baseplateBitmap, baseMatrix, fullSize)
        val baseGray = try {
            bitmapToGrayFloat(basePatch)
        } finally {
            basePatch.recycle()
        }
        val excludedBase = if (baseOtherBoxes.isNotEmpty()) {
            buildExcludedMask(
                size = fullSize,
                baseMatrix = baseMatrix,
                baseOtherBoxes = baseOtherBoxes,
                candMatrix = baseMatrix,
                candOtherBoxes = emptyList()
            )
        } else null
        return prepareBaseplateFromGray(
            baseFullGray = baseGray,
            fullSize = fullSize,
            excludedMaskFull = excludedBase,
            baseMatrix = baseMatrix,
            baseOtherBoxes = baseOtherBoxes
        )
    }

    internal fun prepareBaseplateFromGray(
        baseFullGray: FloatArray,
        fullSize: Int = FULL_SIZE,
        excludedMaskFull: BooleanArray? = null,
        baseMatrix: Matrix? = null,
        baseOtherBoxes: List<FaceBox> = emptyList()
    ): PreparedBaseplate {
        val halfSize = fullSize / 2
        val baseHalf = downsample2x(baseFullGray, fullSize)
        val excludedHalf = excludedMaskFull?.let { downsampleExcludedMask2x(it, fullSize) }

        val maskFull = getOrBuildRigidFaceMask(fullSize, excludedMaskFull)
        val maskHalf = getOrBuildRigidFaceMask(halfSize, excludedHalf)

        val baseFullNorm = localContrastNorm(baseFullGray, fullSize, radius = 5, mask = maskFull)
        val baseHalfNorm = localContrastNorm(baseHalf, halfSize, radius = 3, mask = maskHalf)

        val levelHalf = buildPreparedLevel(halfSize, fullSize, baseHalfNorm, maskHalf, maxIters = 12)
        val levelFull = buildPreparedLevel(fullSize, fullSize, baseFullNorm, maskFull, maxIters = 12)
        val nccData = buildPreparedNccData(baseFullNorm, maskFull, fullSize)

        return PreparedBaseplate(
            fullSize = fullSize,
            baseFullGray = baseFullGray,
            baseMatrix = baseMatrix,
            baseOtherBoxes = baseOtherBoxes,
            maskFull = maskFull,
            maskHalf = maskHalf,
            baseFullNorm = baseFullNorm,
            baseHalfNorm = baseHalfNorm,
            levelHalf = levelHalf,
            levelFull = levelFull,
            nccData = nccData
        )
    }

    /**
     * Fast path: refines [candidateBitmap] against a precomputed [preparedBaseplate].
     */
    fun refineToPreparedBaseplate(
        preparedBaseplate: PreparedBaseplate,
        candidateBitmap: Bitmap,
        candidateAlignment: FaceAlignment,
        candOtherBoxes: List<FaceBox> = emptyList()
    ): FaceAlignment {
        val size = preparedBaseplate.fullSize
        val candMatrix = buildCanonicalMatrix(candidateBitmap.width, candidateBitmap.height, candidateAlignment, size)
        val candPatch = renderCanonicalPatch(candidateBitmap, candMatrix, size)
        return try {
            val candGray = bitmapToGrayFloat(candPatch)
            val delta = if (candOtherBoxes.isEmpty()) {
                solveWithPreparedBaseplate(preparedBaseplate, candGray)
            } else {
                val excludedMask = buildExcludedMask(
                    size = size,
                    baseMatrix = preparedBaseplate.baseMatrix ?: candMatrix,
                    baseOtherBoxes = preparedBaseplate.baseOtherBoxes,
                    candMatrix = candMatrix,
                    candOtherBoxes = candOtherBoxes
                )
                solveMultiScaleSimilarity(preparedBaseplate.baseFullGray, candGray, size, excludedMask)
            }
            if (!delta.accepted) {
                candidateAlignment
            } else {
                applyDeltaToAlignment(candidateAlignment, delta)
            }
        } finally {
            candPatch.recycle()
        }
    }

    /**
     * Refines [candidateAlignment] directly against [baseplateBitmap] + [baseplateAlignment].
     * Returns the refined [FaceAlignment] (or the original if refinement did not improve match).
     *
     * Optional [baseOtherBoxes] / [candOtherBoxes] (in the same pixel space as their bitmaps)
     * exclude neighboring faces from the registration mask so extra people in a frame never
     * pull alignment or skew contrast normalization.
     */
    fun refineToBaseplate(
        baseplateBitmap: Bitmap,
        baseplateAlignment: FaceAlignment,
        candidateBitmap: Bitmap,
        candidateAlignment: FaceAlignment,
        baseOtherBoxes: List<FaceBox> = emptyList(),
        candOtherBoxes: List<FaceBox> = emptyList()
    ): FaceAlignment {
        val baseMatrix = buildCanonicalMatrix(baseplateBitmap.width, baseplateBitmap.height, baseplateAlignment, FULL_SIZE)
        val candMatrix = buildCanonicalMatrix(candidateBitmap.width, candidateBitmap.height, candidateAlignment, FULL_SIZE)
        val basePatch = renderCanonicalPatch(baseplateBitmap, baseMatrix, FULL_SIZE)
        val candPatch = renderCanonicalPatch(candidateBitmap, candMatrix, FULL_SIZE)
        return try {
            val baseGray = bitmapToGrayFloat(basePatch)
            val candGray = bitmapToGrayFloat(candPatch)
            val excludedMask = buildExcludedMask(
                size = FULL_SIZE,
                baseMatrix = baseMatrix,
                baseOtherBoxes = baseOtherBoxes,
                candMatrix = candMatrix,
                candOtherBoxes = candOtherBoxes
            )
            val delta = solveMultiScaleSimilarity(baseGray, candGray, FULL_SIZE, excludedMask)
            if (!delta.accepted) {
                candidateAlignment
            } else {
                applyDeltaToAlignment(candidateAlignment, delta)
            }
        } finally {
            basePatch.recycle()
            candPatch.recycle()
        }
    }

    fun solveWithPreparedBaseplate(
        prepared: PreparedBaseplate,
        candFullGray: FloatArray
    ): RegistrationDelta {
        val fullSize = prepared.fullSize
        val halfSize = fullSize / 2
        val candHalf = downsample2x(candFullGray, fullSize)
        val candFullNorm = localContrastNorm(candFullGray, fullSize, radius = 5, mask = prepared.maskFull)
        val candHalfNorm = localContrastNorm(candHalf, halfSize, radius = 3, mask = prepared.maskHalf)
        return solvePreparedInternal(prepared, candHalfNorm, candFullNorm)
    }

    /**
     * Pure-JVM entry point for unit testing and direct float-gray registration.
     */
    fun solveMultiScaleSimilarity(
        baseFullGray: FloatArray,
        candFullGray: FloatArray,
        fullSize: Int = FULL_SIZE,
        excludedMaskFull: BooleanArray? = null
    ): RegistrationDelta {
        val prepared = prepareBaseplateFromGray(baseFullGray, fullSize, excludedMaskFull)
        return solveWithPreparedBaseplate(prepared, candFullGray)
    }

    private fun solvePreparedInternal(
        prepared: PreparedBaseplate,
        candHalfNorm: FloatArray,
        candFullNorm: FloatArray
    ): RegistrationDelta {
        val nccScratch = DoubleArray(prepared.nccData.count)
        val nccBefore = computePreparedWeightedNcc(prepared.nccData, candFullNorm, 0f, 0f, 0f, 0f, nccScratch)

        var tx = 0.0
        var ty = 0.0
        var ds = 0.0
        var th = 0.0

        val hMat = DoubleArray(16)
        val bVec = DoubleArray(4)

        for (levelIdx in 0 until 2) {
            val level = if (levelIdx == 0) prepared.levelHalf else prepared.levelFull
            val iImg = if (levelIdx == 0) candHalfNorm else candFullNorm
            val size = level.size
            val scaleRatio = level.scaleRatio
            val px = level.px
            val py = level.py
            val count = level.activeCount
            val aDx = level.activeDx
            val aDy = level.activeDy
            val aW = level.activeW
            val aT = level.activeT
            val aJ0 = level.activeJ0
            val aJ1 = level.activeJ1
            val aJ2 = level.activeJ2
            val aJ3 = level.activeJ3

            for (iter in 0 until level.maxIters) {
                val s = 1.0 + ds
                val c = cos(th)
                val sn = sin(th)
                val sC = s * c
                val sSn = s * sn
                val txLoc = px + tx * scaleRatio
                val tyLoc = py + ty * scaleRatio

                var h00 = 0.0; var h01 = 0.0; var h02 = 0.0; var h03 = 0.0
                var h11 = 0.0; var h12 = 0.0; var h13 = 0.0
                var h22 = 0.0; var h23 = 0.0
                var h33 = 0.0
                var b0 = 0.0; var b1 = 0.0; var b2 = 0.0; var b3 = 0.0

                for (k in 0 until count) {
                    val dxP = aDx[k]
                    val dyP = aDy[k]
                    val u = txLoc + (sC * dxP - sSn * dyP)
                    val v = tyLoc + (sSn * dxP + sC * dyP)

                    val sampled = sampleBilinear(iImg, size, u, v)
                    val err = sampled - aT[k]
                    val absE = abs(err)
                    // Robust Huber weight ignores acne, lighting reflections, and expression edges
                    val huber = if (absE < 1.2) 1.0 else 1.2 / (absE + 1e-6)
                    val w = aW[k] * huber

                    val j0 = aJ0[k]
                    val j1 = aJ1[k]
                    val j2 = aJ2[k]
                    val j3 = aJ3[k]

                    val wj0 = w * j0
                    val wj1 = w * j1
                    val wj2 = w * j2
                    val wj3 = w * j3

                    h00 += wj0 * j0; h01 += wj0 * j1; h02 += wj0 * j2; h03 += wj0 * j3
                    h11 += wj1 * j1; h12 += wj1 * j2; h13 += wj1 * j3
                    h22 += wj2 * j2; h23 += wj2 * j3
                    h33 += wj3 * j3

                    b0 += wj0 * err
                    b1 += wj1 * err
                    b2 += wj2 * err
                    b3 += wj3 * err
                }

                // Regularize Hessian cleanly (symmetric 4x4)
                hMat[0] = h00 + 1e-3; hMat[1] = h01; hMat[2] = h02; hMat[3] = h03
                hMat[4] = h01; hMat[5] = h11 + 1e-3; hMat[6] = h12; hMat[7] = h13
                hMat[8] = h02; hMat[9] = h12; hMat[10] = h22 + 1e-2; hMat[11] = h23
                hMat[12] = h03; hMat[13] = h13; hMat[14] = h23; hMat[15] = h33 + 1e-2
                bVec[0] = b0; bVec[1] = b1; bVec[2] = b2; bVec[3] = b3

                val dp = solve4x4(hMat, bVec) ?: break
                val stepTx = -dp[0] / scaleRatio
                val stepTy = -dp[1] / scaleRatio
                val stepDs = -dp[2]
                val stepTh = -dp[3]

                tx = (tx + stepTx).coerceIn(-16.0, 16.0)
                ty = (ty + stepTy).coerceIn(-16.0, 16.0)
                ds = (ds + stepDs).coerceIn(-0.14, 0.14)
                th = (th + stepTh).coerceIn(-0.14, 0.14) // +-8 degrees max

                if (abs(stepTx) < 0.015 && abs(stepTy) < 0.015 && abs(stepDs) < 1.5e-4 && abs(stepTh) < 1.5e-4) {
                    break
                }
            }
        }

        val nccAfter = computePreparedWeightedNcc(
            prepared.nccData,
            candFullNorm,
            tx.toFloat(),
            ty.toFloat(),
            ds.toFloat(),
            th.toFloat(),
            nccScratch
        )
        val accepted = nccAfter.isFinite() && nccAfter > 0.15f && nccAfter >= (nccBefore - 0.005f)

        return RegistrationDelta(
            tx = tx.toFloat(),
            ty = ty.toFloat(),
            dScale = ds.toFloat(),
            dRollRad = th.toFloat(),
            nccBefore = nccBefore,
            nccAfter = nccAfter,
            accepted = accepted
        )
    }

    private fun buildPreparedLevel(
        size: Int,
        fullSize: Int,
        tImg: FloatArray,
        mask: FloatArray,
        maxIters: Int
    ): PreparedLevel {
        val scaleRatio = size.toDouble() / fullSize.toDouble()
        val px = size * 0.5
        val py = size * CANONICAL_EYE_Y.toDouble()

        val txGrad = FloatArray(size * size)
        val tyGrad = FloatArray(size * size)
        computeGradients(tImg, size, txGrad, tyGrad)

        var activeCount = 0
        for (y in 1 until size - 1) {
            val row = y * size
            for (x in 1 until size - 1) {
                if (mask[row + x] > 1e-5f) activeCount++
            }
        }

        val activeDx = DoubleArray(activeCount)
        val activeDy = DoubleArray(activeCount)
        val activeW = DoubleArray(activeCount)
        val activeT = DoubleArray(activeCount)
        val activeJ0 = DoubleArray(activeCount)
        val activeJ1 = DoubleArray(activeCount)
        val activeJ2 = DoubleArray(activeCount)
        val activeJ3 = DoubleArray(activeCount)

        var k = 0
        for (y in 1 until size - 1) {
            val dyP = y - py
            val dyPf = dyP.toFloat()
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                val wBase = mask[idx]
                if (wBase <= 1e-5f) continue
                val dxP = x - px
                val dxPf = dxP.toFloat()
                val gx = txGrad[idx]
                val gy = tyGrad[idx]

                activeDx[k] = dxP
                activeDy[k] = dyP
                activeW[k] = wBase.toDouble()
                activeT[k] = tImg[idx].toDouble()
                activeJ0[k] = gx.toDouble()
                activeJ1[k] = gy.toDouble()
                activeJ2[k] = (gx * dxPf + gy * dyPf).toDouble()
                activeJ3[k] = (-gx * dyPf + gy * dxPf).toDouble()
                k++
            }
        }

        return PreparedLevel(
            size = size,
            scaleRatio = scaleRatio,
            px = px,
            py = py,
            maxIters = maxIters,
            activeCount = activeCount,
            activeDx = activeDx,
            activeDy = activeDy,
            activeW = activeW,
            activeT = activeT,
            activeJ0 = activeJ0,
            activeJ1 = activeJ1,
            activeJ2 = activeJ2,
            activeJ3 = activeJ3
        )
    }

    private fun buildPreparedNccData(
        base: FloatArray,
        mask: FloatArray,
        size: Int
    ): PreparedNccData {
        val px = size * 0.5
        val py = size * CANONICAL_EYE_Y.toDouble()
        var count = 0
        var sumW = 0.0
        var meanA = 0.0
        for (y in 1 until size - 1) {
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                val w = mask[idx].toDouble()
                if (w <= 1e-4) continue
                count++
                sumW += w
                meanA += w * base[idx]
            }
        }
        if (sumW > 1e-6) meanA /= sumW

        val dxArr = DoubleArray(count)
        val dyArr = DoubleArray(count)
        val wArr = DoubleArray(count)
        val baseDiffArr = DoubleArray(count)
        var denA = 0.0
        var k = 0
        for (y in 1 until size - 1) {
            val dyP = y - py
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                val w = mask[idx].toDouble()
                if (w <= 1e-4) continue
                val da = base[idx] - meanA
                dxArr[k] = x - px
                dyArr[k] = dyP
                wArr[k] = w
                baseDiffArr[k] = da
                denA += w * da * da
                k++
            }
        }
        return PreparedNccData(
            size = size,
            px = px,
            py = py,
            count = count,
            dx = dxArr,
            dy = dyArr,
            w = wArr,
            baseDiff = baseDiffArr,
            sumW = sumW,
            denA = denA
        )
    }

    private fun computePreparedWeightedNcc(
        data: PreparedNccData,
        cand: FloatArray,
        tx: Float,
        ty: Float,
        ds: Float,
        th: Float,
        sampledScratch: DoubleArray
    ): Float {
        if (data.sumW <= 1e-6) return 0f
        val size = data.size
        val px = data.px
        val py = data.py
        val s = 1.0 + ds
        val sC = s * cos(th.toDouble())
        val sSn = s * sin(th.toDouble())
        val ox = px + tx
        val oy = py + ty
        val count = data.count
        val dxArr = data.dx
        val dyArr = data.dy
        val wArr = data.w
        val baseDiffArr = data.baseDiff

        var meanB = 0.0
        for (k in 0 until count) {
            val dxP = dxArr[k]
            val dyP = dyArr[k]
            val u = ox + (sC * dxP - sSn * dyP)
            val v = oy + (sSn * dxP + sC * dyP)
            val sample = sampleBilinear(cand, size, u, v)
            sampledScratch[k] = sample
            meanB += wArr[k] * sample
        }
        meanB /= data.sumW

        var num = 0.0
        var denB = 0.0
        for (k in 0 until count) {
            val w = wArr[k]
            val db = sampledScratch[k] - meanB
            num += w * baseDiffArr[k] * db
            denB += w * db * db
        }
        val denom = sqrt(data.denA * denB)
        return if (denom > 1e-9) (num / denom).toFloat() else 0f
    }

    private fun getOrBuildRigidFaceMask(size: Int, excluded: BooleanArray? = null): FloatArray {
        if (excluded != null) return buildRigidFaceMask(size, excluded)
        return defaultMaskCache.getOrPut(size) { buildRigidFaceMask(size, null) }
    }

    /**
     * Folds a solved registration delta from 192x192 canonical space cleanly back into
     * original full-image pixel coordinates inside [FaceAlignment].
     */
    fun applyDeltaToAlignment(base: FaceAlignment, delta: RegistrationDelta): FaceAlignment {
        val sCoarse = (FULL_SIZE * CANONICAL_FACE_SIZE) / base.effectiveEyeDist.coerceAtLeast(4f)
        val rad = Math.toRadians(base.rollDeg.toDouble())
        val cosR = cos(rad)
        val sinR = sin(rad)
        val dcx = ((cosR * delta.tx - sinR * delta.ty) / sCoarse).toFloat()
        val dcy = ((sinR * delta.tx + cosR * delta.ty) / sCoarse).toFloat()

        val newCx = base.eyeCenterX + dcx
        val newCy = base.eyeCenterY + dcy
        val newDist = (base.effectiveEyeDist * (1f + delta.dScale)).coerceAtLeast(4f)
        val dRollDeg = Math.toDegrees(delta.dRollRad.toDouble()).toFloat()
        val newRoll = base.rollDeg + dRollDeg

        // Update visual left/right eye anchor points consistently with the refined similarity transform
        val newRad = Math.toRadians(newRoll.toDouble())
        val halfEye = (newDist * 0.5f)
        val ex = (cos(newRad) * halfEye).toFloat()
        val ey = (sin(newRad) * halfEye).toFloat()

        return base.copy(
            leftEyeX = newCx - ex,
            leftEyeY = newCy - ey,
            rightEyeX = newCx + ex,
            rightEyeY = newCy + ey,
            eyeCenterX = newCx,
            eyeCenterY = newCy,
            effectiveEyeDist = newDist,
            rollDeg = newRoll,
            refinedToBaseplate = true
        )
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
        return rasterizeExcludedQuads(size, quads)
    }

    internal fun rasterizeExcludedQuads(size: Int, quads: List<FloatArray>): BooleanArray? {
        if (quads.isEmpty()) return null
        val cx = size * 0.5f
        val cy = size * CANONICAL_EYE_Y
        // Protect the target's core eyes and upper nasal bridge even if another face's box clips close
        val coreHalfW = 0.21f * size
        val coreHalfH = 0.11f * size
        val excluded = BooleanArray(size * size)
        var any = false
        for (y in 0 until size) {
            val row = y * size
            val inCoreY = abs(y - cy) <= coreHalfH
            for (x in 0 until size) {
                if (inCoreY && abs(x - cx) <= coreHalfW) continue
                val xf = x.toFloat()
                val yf = y.toFloat()
                for (q in quads) {
                    if (pointInConvexQuad(xf, yf, q)) {
                        excluded[row + x] = true
                        any = true
                        break
                    }
                }
            }
        }
        return if (any) excluded else null
    }

    private fun pointInConvexQuad(px: Float, py: Float, q: FloatArray): Boolean {
        var pos = false
        var neg = false
        for (i in 0 until 4) {
            val x1 = q[i * 2]
            val y1 = q[i * 2 + 1]
            val j = (i + 1) and 3
            val x2 = q[j * 2]
            val y2 = q[j * 2 + 1]
            val cross = (x2 - x1) * (py - y1) - (y2 - y1) * (px - x1)
            if (cross > 0f) pos = true else if (cross < 0f) neg = true
            if (pos && neg) return false
        }
        return true
    }

    private fun downsampleExcludedMask2x(src: BooleanArray, size: Int): BooleanArray {
        val half = size / 2
        val out = BooleanArray(half * half)
        for (y in 0 until half) {
            val r0 = (y * 2) * size
            val r1 = (y * 2 + 1) * size
            val dstRow = y * half
            for (x in 0 until half) {
                val x2 = x * 2
                out[dstRow + x] = src[r0 + x2] || src[r0 + x2 + 1] || src[r1 + x2] || src[r1 + x2 + 1]
            }
        }
        return out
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

    private fun downsample2x(src: FloatArray, size: Int): FloatArray {
        val half = size / 2
        val out = FloatArray(half * half)
        for (y in 0 until half) {
            val y2 = y * 2
            val r0 = y2 * size
            val r1 = (y2 + 1) * size
            val dstRow = y * half
            for (x in 0 until half) {
                val x2 = x * 2
                out[dstRow + x] = 0.25f * (src[r0 + x2] + src[r0 + x2 + 1] + src[r1 + x2] + src[r1 + x2 + 1])
            }
        }
        return out
    }

    private fun localContrastNorm(gray: FloatArray, size: Int, radius: Int, mask: FloatArray): FloatArray {
        val blur = boxBlurFloat(gray, size, radius)
        val out = FloatArray(gray.size)
        var sumW = 0.0
        var sumSq = 0.0
        for (i in gray.indices) {
            val hp = gray[i] - blur[i]
            out[i] = hp
            val w = mask[i].toDouble()
            if (w > 1e-4) {
                sumW += w
                sumSq += w * hp * hp
            }
        }
        val std = if (sumW > 1e-6) {
            sqrt(sumSq / sumW).toFloat().coerceAtLeast(1e-3f)
        } else {
            var fallbackSq = 0.0
            for (v in out) fallbackSq += (v * v).toDouble()
            sqrt(fallbackSq / out.size.coerceAtLeast(1)).toFloat().coerceAtLeast(1e-3f)
        }
        val inv = 1f / std
        for (i in out.indices) out[i] *= inv
        return out
    }

    private fun boxBlurFloat(src: FloatArray, size: Int, radius: Int): FloatArray {
        val tmp = FloatArray(size * size)
        val out = FloatArray(size * size)
        val div = (radius * 2 + 1).toFloat()
        for (y in 0 until size) {
            val row = y * size
            var sum = 0f
            for (k in -radius..radius) sum += src[row + k.coerceIn(0, size - 1)]
            for (x in 0 until size) {
                tmp[row + x] = sum / div
                val rem = src[row + (x - radius).coerceIn(0, size - 1)]
                val add = src[row + (x + radius + 1).coerceIn(0, size - 1)]
                sum += add - rem
            }
        }
        for (x in 0 until size) {
            var sum = 0f
            for (k in -radius..radius) sum += tmp[k.coerceIn(0, size - 1) * size + x]
            for (y in 0 until size) {
                out[y * size + x] = sum / div
                val rem = tmp[(y - radius).coerceIn(0, size - 1) * size + x]
                val add = tmp[(y + radius + 1).coerceIn(0, size - 1) * size + x]
                sum += add - rem
            }
        }
        return out
    }

    private fun buildRigidFaceMask(size: Int, excluded: BooleanArray? = null): FloatArray {
        val mask = FloatArray(size * size)
        val cx = size * 0.5f
        val cy = size * CANONICAL_EYE_Y
        val border = (size / 12).coerceAtLeast(6)
        // Strict elliptical support around eyes, brows, and upper nasal bridge so neighboring faces
        // and busy backgrounds outside the target face carry exactly zero registration weight.
        val rxMax = 0.34f * size
        val ryMax = 0.24f * size
        val cyMask = cy + 0.04f * size

        for (y in border until size - border) {
            val row = y * size
            val ny = (y - cyMask) / ryMax
            val ny2 = ny * ny
            if (ny2 >= 1f) continue
            for (x in border until size - border) {
                val idx = row + x
                if (excluded != null && excluded[idx]) continue
                val nx = (x - cx) / rxMax
                val r2 = nx * nx + ny2
                if (r2 >= 1f) continue
                val edgeFade = if (r2 > 0.72f) ((1f - r2) / 0.28f).coerceIn(0f, 1f) else 1f

                // Eye-dominant rigid lock (~75% integral weight) so gaze stays rock-steady
                val dxL = (x - (cx - 0.13f * size)) / (0.095f * size)
                val dyE = (y - cy) / (0.068f * size)
                val eyeL = exp((-(dxL * dxL + dyE * dyE)).toDouble()).toFloat()

                val dxR = (x - (cx + 0.13f * size)) / (0.095f * size)
                val eyeR = exp((-(dxR * dxR + dyE * dyE)).toDouble()).toFloat()

                // Rigid upper nasal bridge / glabella stabilizer (~20% weight; unaffected by smiles/jaw)
                val dxN = (x - cx) / (0.065f * size)
                val dyN = (y - (cy + 0.06f * size)) / (0.085f * size)
                val upperBridge = exp((-(dxN * dxN + dyN * dyN)).toDouble()).toFloat()

                // Light orbital anchor (~5% weight); zero lower-face/mouth/jaw weight so expressions never pull eyes
                val dxO = (x - cx) / (0.20f * size)
                val dyO = (y - (cy + 0.02f * size)) / (0.11f * size)
                val orbital = exp((-(dxO * dxO + dyO * dyO)).toDouble()).toFloat()

                mask[idx] = (3.5f * (eyeL + eyeR) + 1.1f * upperBridge + 0.25f * orbital) * edgeFade
            }
        }
        return mask
    }

    private fun computeGradients(img: FloatArray, size: Int, gx: FloatArray, gy: FloatArray) {
        for (y in 1 until size - 1) {
            val row = y * size
            val rowUp = (y - 1) * size
            val rowDn = (y + 1) * size
            for (x in 1 until size - 1) {
                gx[row + x] = 0.5f * (img[row + x + 1] - img[row + x - 1])
                gy[row + x] = 0.5f * (img[rowDn + x] - img[rowUp + x])
            }
        }
    }

    private fun sampleBilinear(img: FloatArray, size: Int, x: Double, y: Double): Double {
        val x0 = floor(x).toInt().coerceIn(0, size - 2)
        val y0 = floor(y).toInt().coerceIn(0, size - 2)
        val dx = (x - x0).coerceIn(0.0, 1.0)
        val dy = (y - y0).coerceIn(0.0, 1.0)
        val r0 = y0 * size + x0
        val r1 = (y0 + 1) * size + x0
        val top = img[r0] * (1.0 - dx) + img[r0 + 1] * dx
        val bot = img[r1] * (1.0 - dx) + img[r1 + 1] * dx
        return top * (1.0 - dy) + bot * dy
    }

    private fun solve4x4(aIn: DoubleArray, bIn: DoubleArray): DoubleArray? {
        val m = Array(4) { r -> DoubleArray(5) { c -> if (c < 4) aIn[r * 4 + c] else bIn[r] } }
        for (col in 0 until 4) {
            var pivotRow = col
            var maxVal = abs(m[col][col])
            for (r in col + 1 until 4) {
                val v = abs(m[r][col])
                if (v > maxVal) {
                    maxVal = v
                    pivotRow = r
                }
            }
            if (maxVal < 1e-12) return null
            if (pivotRow != col) {
                val tmp = m[col]
                m[col] = m[pivotRow]
                m[pivotRow] = tmp
            }
            val pivot = m[col][col]
            for (r in col + 1 until 4) {
                val factor = m[r][col] / pivot
                for (c in col until 5) {
                    m[r][c] -= factor * m[col][c]
                }
            }
        }
        val x = DoubleArray(4)
        for (r in 3 downTo 0) {
            var sum = m[r][4]
            for (c in r + 1 until 4) sum -= m[r][c] * x[c]
            x[r] = sum / m[r][r]
            if (!x[r].isFinite()) return null
        }
        return x
    }
}
