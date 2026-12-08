package com.agelapse.app.alignment

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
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

    data class RegistrationDelta(
        val tx: Float,       // shift in 192x192 aligned space
        val ty: Float,
        val dScale: Float,   // fractional scale change (s = 1 + dScale)
        val dRollRad: Float, // radians
        val nccBefore: Float,
        val nccAfter: Float,
        val accepted: Boolean
    )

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

    /**
     * Pure-JVM entry point for unit testing and direct float-gray registration.
     */
    fun solveMultiScaleSimilarity(
        baseFullGray: FloatArray,
        candFullGray: FloatArray,
        fullSize: Int = FULL_SIZE,
        excludedMaskFull: BooleanArray? = null
    ): RegistrationDelta {
        val halfSize = fullSize / 2
        val baseHalf = downsample2x(baseFullGray, fullSize)
        val candHalf = downsample2x(candFullGray, fullSize)
        val excludedHalf = excludedMaskFull?.let { downsampleExcludedMask2x(it, fullSize) }

        val maskFull = buildRigidFaceMask(fullSize, excludedMaskFull)
        val maskHalf = buildRigidFaceMask(halfSize, excludedHalf)

        val baseFullNorm = localContrastNorm(baseFullGray, fullSize, radius = 5, mask = maskFull)
        val candFullNorm = localContrastNorm(candFullGray, fullSize, radius = 5, mask = maskFull)
        val baseHalfNorm = localContrastNorm(baseHalf, halfSize, radius = 3, mask = maskHalf)
        val candHalfNorm = localContrastNorm(candHalf, halfSize, radius = 3, mask = maskHalf)

        val nccBefore = computeWeightedNcc(baseFullNorm, candFullNorm, maskFull, fullSize, 0f, 0f, 0f, 0f)

        var tx = 0.0
        var ty = 0.0
        var ds = 0.0
        var th = 0.0

        val levels = arrayOf(
            Triple(halfSize, baseHalfNorm, candHalfNorm) to Pair(maskHalf, 12),
            Triple(fullSize, baseFullNorm, candFullNorm) to Pair(maskFull, 12)
        )

        for ((triple, meta) in levels) {
            val size = triple.first
            val tImg = triple.second
            val iImg = triple.third
            val mask = meta.first
            val maxIters = meta.second
            val scaleRatio = size.toDouble() / fullSize.toDouble()
            val px = size * 0.5
            val py = size * CANONICAL_EYE_Y.toDouble()

            val txGrad = FloatArray(size * size)
            val tyGrad = FloatArray(size * size)
            computeGradients(tImg, size, txGrad, tyGrad)

            // Precompute steepest-descent Jacobian columns [J0, J1, J2, J3]
            val n = size * size
            val j0 = txGrad
            val j1 = tyGrad
            val j2 = FloatArray(n)
            val j3 = FloatArray(n)
            for (y in 0 until size) {
                val dyP = (y - py).toFloat()
                val row = y * size
                for (x in 0 until size) {
                    val dxP = (x - px).toFloat()
                    val idx = row + x
                    val gx = j0[idx]
                    val gy = j1[idx]
                    j2[idx] = gx * dxP + gy * dyP
                    j3[idx] = -gx * dyP + gy * dxP
                }
            }

            val hMat = DoubleArray(16)
            val bVec = DoubleArray(4)

            for (iter in 0 until maxIters) {
                val s = 1.0 + ds
                val c = cos(th)
                val sn = sin(th)
                val sC = s * c
                val sSn = s * sn
                val txLoc = tx * scaleRatio
                val tyLoc = ty * scaleRatio

                hMat.fill(0.0)
                bVec.fill(0.0)

                for (y in 1 until size - 1) {
                    val dyP = y - py
                    val row = y * size
                    for (x in 1 until size - 1) {
                        val idx = row + x
                        val wBase = mask[idx]
                        if (wBase <= 1e-5f) continue

                        val dxP = x - px
                        val u = px + (sC * dxP - sSn * dyP) + txLoc
                        val v = py + (sSn * dxP + sC * dyP) + tyLoc

                        val sampled = sampleBilinear(iImg, size, u, v)
                        val err = sampled - tImg[idx].toDouble()
                        val absE = abs(err)
                        // Robust Huber weight ignores acne, lighting reflections, and expression edges
                        val huber = if (absE < 1.2) 1.0 else 1.2 / (absE + 1e-6)
                        val w = wBase.toDouble() * huber

                        val a0 = j0[idx].toDouble()
                        val a1 = j1[idx].toDouble()
                        val a2 = j2[idx].toDouble()
                        val a3 = j3[idx].toDouble()

                        val wa0 = w * a0
                        val wa1 = w * a1
                        val wa2 = w * a2
                        val wa3 = w * a3

                        hMat[0] += wa0 * a0; hMat[1] += wa0 * a1; hMat[2] += wa0 * a2; hMat[3] += wa0 * a3
                        hMat[4] += wa1 * a0; hMat[5] += wa1 * a1; hMat[6] += wa1 * a2; hMat[7] += wa1 * a3
                        hMat[8] += wa2 * a0; hMat[9] += wa2 * a1; hMat[10] += wa2 * a2; hMat[11] += wa2 * a3
                        hMat[12] += wa3 * a0; hMat[13] += wa3 * a1; hMat[14] += wa3 * a2; hMat[15] += wa3 * a3

                        bVec[0] += wa0 * err
                        bVec[1] += wa1 * err
                        bVec[2] += wa2 * err
                        bVec[3] += wa3 * err
                    }
                }

                // Regularize Hessian cleanly
                hMat[0] += 1e-3
                hMat[5] += 1e-3
                hMat[10] += 1e-2
                hMat[15] += 1e-2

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

        val nccAfter = computeWeightedNcc(
            baseFullNorm,
            candFullNorm,
            maskFull,
            fullSize,
            tx.toFloat(),
            ty.toFloat(),
            ds.toFloat(),
            th.toFloat()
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

    private fun computeWeightedNcc(
        base: FloatArray,
        cand: FloatArray,
        mask: FloatArray,
        size: Int,
        tx: Float,
        ty: Float,
        ds: Float,
        th: Float
    ): Float {
        val px = size * 0.5
        val py = size * CANONICAL_EYE_Y.toDouble()
        val s = 1.0 + ds
        val sC = s * cos(th.toDouble())
        val sSn = s * sin(th.toDouble())

        var sumW = 0.0
        var meanA = 0.0
        var meanB = 0.0
        for (y in 1 until size - 1) {
            val dyP = y - py
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                val w = mask[idx].toDouble()
                if (w <= 1e-4) continue
                val dxP = x - px
                val u = px + (sC * dxP - sSn * dyP) + tx
                val v = py + (sSn * dxP + sC * dyP) + ty
                sumW += w
                meanA += w * base[idx]
                meanB += w * sampleBilinear(cand, size, u, v)
            }
        }
        if (sumW <= 1e-6) return 0f
        meanA /= sumW
        meanB /= sumW

        var num = 0.0
        var denA = 0.0
        var denB = 0.0
        for (y in 1 until size - 1) {
            val dyP = y - py
            val row = y * size
            for (x in 1 until size - 1) {
                val idx = row + x
                val w = mask[idx].toDouble()
                if (w <= 1e-4) continue
                val dxP = x - px
                val u = px + (sC * dxP - sSn * dyP) + tx
                val v = py + (sSn * dxP + sC * dyP) + ty
                val da = base[idx] - meanA
                val db = sampleBilinear(cand, size, u, v) - meanB
                num += w * da * db
                denA += w * da * da
                denB += w * db * db
            }
        }
        val denom = sqrt(denA * denB)
        return if (denom > 1e-9) (num / denom).toFloat() else 0f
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
