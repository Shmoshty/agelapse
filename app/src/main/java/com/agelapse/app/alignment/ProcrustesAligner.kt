package com.agelapse.app.alignment

import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.Point2F
import com.agelapse.app.model.Point3F
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Closed-form weighted 2D Similarity Procrustes + 3D Yaw-Compensated Scale aligner.
 *
 * Why this beats basic 2-eye alignment:
 * 1. Fits across rigid bone-anchored facial landmarks (eye canthi, nasal bridge/glabella,
 *    alar base, subnasale, orbital rims) so smiling, talking, and blinking don't bounce the frame.
 * 2. Uses 3D mesh depth (z) and Euler yaw angle to compensate horizontal foreshortening,
 *    preventing jarring zoom-in/out "pumping" when the subject turns their head slightly.
 * 3. Locks the final anchor to the weighted eye-line midpoint so gaze remains dead-steady.
 */
object ProcrustesAligner {

    /**
     * Weighted landmark pair mapping a detected image point to the canonical normalized face template.
     * In canonical space:
     *   left eye center  = (-0.5, 0.0)
     *   right eye center = (+0.5, 0.0)
     *   unit 1.0 = canonical inter-ocular distance.
     */
    data class WeightedLandmark(
        val observed: Point2F,
        val canonical: Point2F,
        val weight: Float
    )

    // MediaPipe / ML Kit 468-point Face Mesh canonical indices (in viewer image coordinates:
    // "left" = viewer's left = subject's right eye; "right" = viewer's right = subject's left eye).
    const val IDX_LEFT_EYE_OUTER = 33
    const val IDX_LEFT_EYE_INNER = 133
    const val IDX_LEFT_EYE_TOP = 159
    const val IDX_LEFT_EYE_BOTTOM = 145
    const val IDX_RIGHT_EYE_INNER = 362
    const val IDX_RIGHT_EYE_OUTER = 263
    const val IDX_RIGHT_EYE_TOP = 386
    const val IDX_RIGHT_EYE_BOTTOM = 374
    const val IDX_GLABELLA = 168
    const val IDX_NOSE_BRIDGE_TOP = 6
    const val IDX_NOSE_BRIDGE_MID = 197
    const val IDX_NOSE_BRIDGE_LOW = 195
    const val IDX_NOSE_TIP = 4
    const val IDX_SUBNASALE = 2
    const val IDX_LEFT_ALAR = 98
    const val IDX_RIGHT_ALAR = 327
    const val IDX_LEFT_ORBITAL = 130
    const val IDX_RIGHT_ORBITAL = 359

    // Canonical anatomically proportioned template in inter-ocular units (origin = eye midpoint)
    private val CANONICAL_TEMPLATE: Map<Int, Pair<Point2F, Float>> = mapOf(
        IDX_LEFT_EYE_OUTER to (Point2F(-0.73f, 0.00f) to 2.6f),
        IDX_LEFT_EYE_INNER to (Point2F(-0.27f, 0.01f) to 3.0f),
        IDX_RIGHT_EYE_INNER to (Point2F(0.27f, 0.01f) to 3.0f),
        IDX_RIGHT_EYE_OUTER to (Point2F(0.73f, 0.00f) to 2.6f),
        IDX_GLABELLA to (Point2F(0.00f, -0.05f) to 2.2f),
        IDX_NOSE_BRIDGE_TOP to (Point2F(0.00f, 0.06f) to 1.8f),
        IDX_NOSE_BRIDGE_MID to (Point2F(0.00f, 0.22f) to 1.3f),
        IDX_NOSE_BRIDGE_LOW to (Point2F(0.00f, 0.34f) to 1.0f),
        IDX_SUBNASALE to (Point2F(0.00f, 0.56f) to 1.2f),
        IDX_LEFT_ALAR to (Point2F(-0.22f, 0.50f) to 1.0f),
        IDX_RIGHT_ALAR to (Point2F(0.22f, 0.50f) to 1.0f),
        IDX_LEFT_ORBITAL to (Point2F(-0.78f, 0.01f) to 1.2f),
        IDX_RIGHT_ORBITAL to (Point2F(0.78f, 0.01f) to 1.2f)
    )

    /**
     * Solves weighted 2D similarity Procrustes from canonical template -> observed image points:
     *   observed ≈ scale * R(theta) * canonical + (tx, ty)
     *
     * Returns (scale, rollRad, tx, ty) where (tx, ty) is the image location of canonical origin (0, 0).
     */
    data class SimilarityTransform(
        val scale: Float,
        val rollRad: Float,
        val tx: Float,
        val ty: Float,
        val residualNormalized: Float
    )

    fun solveWeightedProcrustes(pairs: List<WeightedLandmark>): SimilarityTransform? {
        if (pairs.size < 2) return null

        var sumW = 0.0
        var meanCx = 0.0
        var meanCy = 0.0
        var meanOx = 0.0
        var meanOy = 0.0

        for (p in pairs) {
            val w = p.weight.toDouble().coerceAtLeast(0.0)
            if (w <= 0.0) continue
            sumW += w
            meanCx += w * p.canonical.x
            meanCy += w * p.canonical.y
            meanOx += w * p.observed.x
            meanOy += w * p.observed.y
        }
        if (sumW <= 1e-6) return null

        meanCx /= sumW
        meanCy /= sumW
        meanOx /= sumW
        meanOy /= sumW

        var denom = 0.0
        var aSum = 0.0
        var bSum = 0.0

        for (p in pairs) {
            val w = p.weight.toDouble().coerceAtLeast(0.0)
            if (w <= 0.0) continue
            val cx = p.canonical.x - meanCx
            val cy = p.canonical.y - meanCy
            val ox = p.observed.x - meanOx
            val oy = p.observed.y - meanOy
            denom += w * (cx * cx + cy * cy)
            aSum += w * (cx * ox + cy * oy)
            bSum += w * (cx * oy - cy * ox)
        }

        if (denom <= 1e-9) return null

        val a = aSum / denom
        val b = bSum / denom
        val scale = hypot(a, b)
        if (!scale.isFinite() || scale < 2.0) return null

        val rollRad = atan2(b, a)
        // Map canonical origin (0, 0) into observed image coordinates:
        // O_origin = meanO - [a -b; b a] * meanC
        val tx = meanOx - (a * meanCx - b * meanCy)
        val ty = meanOy - (b * meanCx + a * meanCy)

        // Compute normalized RMS fit residual for alignment quality scoring
        var errSq = 0.0
        for (p in pairs) {
            val w = p.weight.toDouble().coerceAtLeast(0.0)
            val predX = a * p.canonical.x - b * p.canonical.y + tx
            val predY = b * p.canonical.x + a * p.canonical.y + ty
            val dx = p.observed.x - predX
            val dy = p.observed.y - predY
            errSq += w * (dx * dx + dy * dy)
        }
        val rmsPx = sqrt(errSq / sumW)
        val residualNormalized = (rmsPx / scale).toFloat()

        return SimilarityTransform(
            scale = scale.toFloat(),
            rollRad = rollRad.toFloat(),
            tx = tx.toFloat(),
            ty = ty.toFloat(),
            residualNormalized = residualNormalized
        )
    }

    /**
     * Aligns a face from its full 468-point 3D Attention Face Mesh (in full image coordinates).
     */
    fun alignFromMesh468(
        meshPoints: List<Point3F>,
        yawDeg: Float = 0f,
        pitchDeg: Float = 0f,
        leftEyeOpenProb: Float = 1f,
        rightEyeOpenProb: Float = 1f
    ): FaceAlignment? {
        if (meshPoints.size < 468) return null

        val pairs = ArrayList<WeightedLandmark>(CANONICAL_TEMPLATE.size + 2)
        for ((idx, entry) in CANONICAL_TEMPLATE) {
            val pt = meshPoints[idx]
            pairs.add(
                WeightedLandmark(
                    observed = Point2F(pt.x, pt.y),
                    canonical = entry.first,
                    weight = entry.second
                )
            )
        }

        // Add eye center anchors computed from eye canthi + eyelid centers (reduced weight if blinking)
        val leftCenter = eyeCenterFromMesh(
            meshPoints[IDX_LEFT_EYE_OUTER],
            meshPoints[IDX_LEFT_EYE_INNER],
            meshPoints[IDX_LEFT_EYE_TOP],
            meshPoints[IDX_LEFT_EYE_BOTTOM],
            leftEyeOpenProb
        )
        val rightCenter = eyeCenterFromMesh(
            meshPoints[IDX_RIGHT_EYE_OUTER],
            meshPoints[IDX_RIGHT_EYE_INNER],
            meshPoints[IDX_RIGHT_EYE_TOP],
            meshPoints[IDX_RIGHT_EYE_BOTTOM],
            rightEyeOpenProb
        )

        pairs.add(WeightedLandmark(Point2F(leftCenter.x, leftCenter.y), Point2F(-0.5f, 0f), 4.0f))
        pairs.add(WeightedLandmark(Point2F(rightCenter.x, rightCenter.y), Point2F(0.5f, 0f), 4.0f))

        val fit = solveWeightedProcrustes(pairs) ?: return null

        // 3D Euclidean inter-ocular distance compensates head yaw foreshortening naturally!
        val dx3 = rightCenter.x - leftCenter.x
        val dy3 = rightCenter.y - leftCenter.y
        val dz3 = rightCenter.z - leftCenter.z
        val dist2D = hypot(dx3.toDouble(), dy3.toDouble()).toFloat().coerceAtLeast(4f)
        val dist3D = sqrt((dx3 * dx3 + dy3 * dy3 + dz3 * dz3).toDouble()).toFloat().coerceAtLeast(dist2D)

        // Blend Procrustes scale with 3D yaw-invariant scale & Euler yaw check
        val clampedYawRad = Math.toRadians(abs(yawDeg).coerceIn(0f, 38f).toDouble())
        val eulerScaleBoost = (1.0 / cos(clampedYawRad).coerceAtLeast(0.78)).toFloat()
        val mesh3DRatio = (dist3D / dist2D).coerceIn(1.0f, 1.28f)
        val yawScaleFactor = (0.65f * mesh3DRatio + 0.35f * eulerScaleBoost).coerceIn(1.0f, 1.28f)

        // Procrustes already averages horizontal & vertical cues; apply partial remaining yaw factor
        val effectiveScale = (fit.scale * (1f + 0.55f * (yawScaleFactor - 1f))).coerceAtLeast(4f)

        // Lock eye-line midpoint strongly to rigid canthus midpoint blended with Procrustes origin
        // so gaze stays rock-solid even during big smiles or slight pitch changes.
        val rawMidX = (leftCenter.x + rightCenter.x) * 0.5f
        val rawMidY = (leftCenter.y + rightCenter.y) * 0.5f
        val anchorX = 0.72f * rawMidX + 0.28f * fit.tx
        val anchorY = 0.72f * rawMidY + 0.28f * fit.ty

        val rollDeg = Math.toDegrees(fit.rollRad.toDouble()).toFloat()
        val quality = (1.0f - (fit.residualNormalized * 3.5f).coerceIn(0f, 0.7f)) *
            (1.0f - (abs(yawDeg) / 90f).coerceIn(0f, 0.35f))

        return FaceAlignment(
            leftEyeX = leftCenter.x,
            leftEyeY = leftCenter.y,
            rightEyeX = rightCenter.x,
            rightEyeY = rightCenter.y,
            eyeCenterX = anchorX,
            eyeCenterY = anchorY,
            effectiveEyeDist = effectiveScale,
            rollDeg = rollDeg,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            used3DMesh = true,
            isManual = false,
            qualityScore = quality.coerceIn(0.1f, 1.0f)
        )
    }

    /**
     * Fallback aligner using Stage-1 ML Kit landmarks + contours when 468-point mesh cannot lock
     * (e.g., extreme angle or very small face). Still applies multi-landmark Procrustes + yaw compensation.
     */
    fun alignFromLandmarksFallback(
        leftEye: Point2F,
        rightEye: Point2F,
        noseBase: Point2F? = null,
        noseBridgeTop: Point2F? = null,
        yawDeg: Float = 0f,
        pitchDeg: Float = 0f
    ): FaceAlignment {
        val pairs = mutableListOf(
            WeightedLandmark(leftEye, Point2F(-0.5f, 0f), 4.0f),
            WeightedLandmark(rightEye, Point2F(0.5f, 0f), 4.0f)
        )
        if (noseBridgeTop != null) {
            pairs.add(WeightedLandmark(noseBridgeTop, Point2F(0f, -0.02f), 1.6f))
        }
        if (noseBase != null) {
            pairs.add(WeightedLandmark(noseBase, Point2F(0f, 0.55f), 1.2f))
        }

        val fit = solveWeightedProcrustes(pairs)
        val dx = rightEye.x - leftEye.x
        val dy = rightEye.y - leftEye.y
        val rawDist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(4f)
        val clampedYawRad = Math.toRadians(abs(yawDeg).coerceIn(0f, 35f).toDouble())
        val yawCompensation = (1.0 / cos(clampedYawRad).coerceAtLeast(0.80)).toFloat()

        val scale = ((fit?.scale ?: rawDist) * (1f + 0.6f * (yawCompensation - 1f))).coerceAtLeast(4f)
        val rollDeg = if (fit != null) {
            Math.toDegrees(fit.rollRad.toDouble()).toFloat()
        } else {
            Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        }
        val midX = (leftEye.x + rightEye.x) * 0.5f
        val midY = (leftEye.y + rightEye.y) * 0.5f
        val anchorX = if (fit != null) 0.8f * midX + 0.2f * fit.tx else midX
        val anchorY = if (fit != null) 0.8f * midY + 0.2f * fit.ty else midY

        return FaceAlignment(
            leftEyeX = leftEye.x,
            leftEyeY = leftEye.y,
            rightEyeX = rightEye.x,
            rightEyeY = rightEye.y,
            eyeCenterX = anchorX,
            eyeCenterY = anchorY,
            effectiveEyeDist = scale,
            rollDeg = rollDeg,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg,
            used3DMesh = false,
            isManual = false,
            qualityScore = (0.75f - (abs(yawDeg) / 100f)).coerceIn(0.2f, 0.85f)
        )
    }

    private fun eyeCenterFromMesh(
        outer: Point3F,
        inner: Point3F,
        top: Point3F,
        bottom: Point3F,
        openProb: Float
    ): Point3F {
        // Canthi (inner + outer eye corners) are bone-anchored and barely move during blinks.
        // Blend 75% canthus midpoint + 25% eyelid midpoint (scaled by open probability).
        val canthusX = (outer.x + inner.x) * 0.5f
        val canthusY = (outer.y + inner.y) * 0.5f
        val canthusZ = (outer.z + inner.z) * 0.5f
        val lidX = (top.x + bottom.x) * 0.5f
        val lidY = (top.y + bottom.y) * 0.5f
        val lidZ = (top.z + bottom.z) * 0.5f
        val lidWeight = (0.28f * openProb.coerceIn(0f, 1f))
        val cWeight = 1f - lidWeight
        return Point3F(
            x = cWeight * canthusX + lidWeight * lidX,
            y = cWeight * canthusY + lidWeight * lidY,
            z = cWeight * canthusZ + lidWeight * lidZ
        )
    }

    /**
     * Picks the best matching face index in a newly detected photo given reference descriptors
     * from existing confirmed faces in the same project.
     * Falls back to the most prominent frontal centered face if no references exist.
     */
    fun pickBestFaceIndex(
        candidates: List<DetectedFace>,
        referenceDescriptors: List<FloatArray>,
        imageWidth: Int,
        imageHeight: Int
    ): Int {
        if (candidates.isEmpty()) return -1
        if (candidates.size == 1) return 0

        val validRefs = referenceDescriptors.filter { it.isNotEmpty() }
        if (validRefs.isNotEmpty()) {
            var bestIdx = 0
            var bestScore = Float.NEGATIVE_INFINITY
            for ((i, face) in candidates.withIndex()) {
                if (face.descriptor.isEmpty()) continue
                var maxSim = -1f
                var avgSim = 0f
                for (ref in validRefs) {
                    val sim = cosineSimilarity(face.descriptor, ref)
                    if (sim > maxSim) maxSim = sim
                    avgSim += sim
                }
                avgSim /= validRefs.size
                // Blend nearest reference + average reference + gentle frontal bonus
                val score = 0.55f * maxSim + 0.45f * avgSim + 0.08f * face.alignment.qualityScore
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            if (bestScore > 0.25f) return bestIdx
        }

        // No prior reference: prefer largest prominent centered frontal face
        val cxImg = imageWidth * 0.5f
        val cyImg = imageHeight * 0.45f
        val diag = hypot(imageWidth.toDouble(), imageHeight.toDouble()).toFloat().coerceAtLeast(1f)
        var bestIdx = 0
        var bestScore = Float.NEGATIVE_INFINITY
        for ((i, face) in candidates.withIndex()) {
            val areaNorm = (face.box.width * face.box.height) / (imageWidth.toFloat() * imageHeight.toFloat()).coerceAtLeast(1f)
            val distNorm = hypot((face.box.centerX - cxImg).toDouble(), (face.box.centerY - cyImg).toDouble()).toFloat() / diag
            val score = sqrt(areaNorm.toDouble()).toFloat() * 1.4f - distNorm * 0.45f + face.alignment.qualityScore * 0.3f
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }
        return bestIdx
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        val len = minOf(a.size, b.size)
        if (len == 0) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in 0 until len) {
            val av = a[i].toDouble()
            val bv = b[i].toDouble()
            dot += av * bv
            normA += av * av
            normB += bv * bv
        }
        val denom = sqrt(normA * normB)
        return if (denom > 1e-9) (dot / denom).toFloat() else 0f
    }

    /**
     * Computes the exact 2D affine matrix parameters to map source image -> output canvas
     * so the face eyes sit at (targetCx, targetCy) with horizontal inter-ocular span = targetEyeDist.
     */
    data class RenderTransformParams(
        val scale: Float,
        val rotationDeg: Float,
        val pivotSrcX: Float,
        val pivotSrcY: Float,
        val targetX: Float,
        val targetY: Float
    )

    fun computeRenderTransform(
        alignment: FaceAlignment,
        outputWidth: Int,
        outputHeight: Int,
        faceSizeFraction: Float,
        eyeVerticalAnchor: Float,
        srcWidth: Int,
        srcHeight: Int,
        autoFillFrame: Boolean,
        offsetXFraction: Float = 0f,
        offsetYFraction: Float = 0f
    ): RenderTransformParams {
        val minDim = minOf(outputWidth, outputHeight).toFloat()
        val desiredEyeDist = minDim * faceSizeFraction.coerceIn(0.08f, 0.52f)
        var scale = (desiredEyeDist / alignment.effectiveEyeDist.coerceAtLeast(4f)).coerceIn(0.05f, 12f)
        val rotDeg = -alignment.rollDeg
        val targetX = outputWidth * (0.5f + offsetXFraction.coerceIn(-0.30f, 0.30f))
        val targetY = outputHeight * (eyeVerticalAnchor + offsetYFraction).coerceIn(0.18f, 0.78f)

        if (autoFillFrame && srcWidth > 0 && srcHeight > 0) {
            // Compute minimum additional scale factor so all 4 canvas corners stay inside the rotated source photo.
            val rad = Math.toRadians(alignment.rollDeg.toDouble())
            val cosR = cos(rad).toFloat()
            val sinR = sin(rad).toFloat()
            val corners = arrayOf(
                0f to 0f,
                outputWidth.toFloat() to 0f,
                outputWidth.toFloat() to outputHeight.toFloat(),
                0f to outputHeight.toFloat()
            )
            var minRequiredScale = scale
            for ((cx, cy) in corners) {
                val dx = cx - targetX
                val dy = cy - targetY
                // Inverse rotate into source space around (eyeCenterX, eyeCenterY)
                val rx = dx * cosR - dy * sinR
                val ry = dx * sinR + dy * cosR

                // We need: 0 <= eyeCenterX + rx/s <= srcWidth  and  0 <= eyeCenterY + ry/s <= srcHeight
                if (rx < -1e-3f) {
                    val avail = alignment.eyeCenterX.coerceAtLeast(1f)
                    minRequiredScale = maxOf(minRequiredScale, -rx / avail)
                } else if (rx > 1e-3f) {
                    val avail = (srcWidth - alignment.eyeCenterX).coerceAtLeast(1f)
                    minRequiredScale = maxOf(minRequiredScale, rx / avail)
                }
                if (ry < -1e-3f) {
                    val avail = alignment.eyeCenterY.coerceAtLeast(1f)
                    minRequiredScale = maxOf(minRequiredScale, -ry / avail)
                } else if (ry > 1e-3f) {
                    val avail = (srcHeight - alignment.eyeCenterY).coerceAtLeast(1f)
                    minRequiredScale = maxOf(minRequiredScale, ry / avail)
                }
            }
            // Cap auto-zoom boost at 2.2x so an edge-cropped face doesn't zoom into pure pixels
            scale = minRequiredScale.coerceAtMost(scale * 2.2f)
        }

        return RenderTransformParams(
            scale = scale,
            rotationDeg = rotDeg,
            pivotSrcX = alignment.eyeCenterX,
            pivotSrcY = alignment.eyeCenterY,
            targetX = targetX,
            targetY = targetY
        )
    }
}
