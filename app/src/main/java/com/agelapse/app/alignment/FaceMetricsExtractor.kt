package com.agelapse.app.alignment

import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceMetrics
import com.agelapse.app.model.Point3F
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-JVM extractor for rigid bony face-structure matching.
 *
 * Anchors strictly on the 4 bone-anchored eye corners (medial & lateral canthi, zero eyelid
 * contamination) and extracts 22 rigid cranial/midface landmarks (eye corners, eye sockets /
 * orbital rims, glabella, nasal bridge, nose tip, nostrils, upper cheekbones), pure 3D rigid
 * yaw/pitch/nose-depth perspective, dead-shut blink EAR, and contrast-normalized inner-face focus.
 *
 * Completely excludes facial expression (eyelid height, gaze, eyebrows, mouth, smile),
 * lower-face shape (chin, jaw), 2D roll, lighting, background, and body/clothing.
 */
object FaceMetricsExtractor {

    const val SHARPNESS_PATCH_SIZE = 96
    const val SHARPNESS_EYE_FRACTION = 0.38f
    const val SHARPNESS_EYE_Y = 0.42f

    // Eye corners (canthi — bone-anchored via canthal tendons)
    const val IDX_L_EYE_OUTER = 33
    const val IDX_L_EYE_INNER = 133
    const val IDX_R_EYE_INNER = 362
    const val IDX_R_EYE_OUTER = 263

    // Eyelids used ONLY for dead-shut blink safety floor (NOT in bonyLandmarks!)
    private const val IDX_L_EYE_TOP = 159
    private const val IDX_L_EYE_BOT = 145
    private const val IDX_L_EYE_TOP_OUT = 160
    private const val IDX_L_EYE_BOT_OUT = 144
    private const val IDX_L_EYE_TOP_IN = 158
    private const val IDX_L_EYE_BOT_IN = 153
    private const val IDX_R_EYE_TOP = 386
    private const val IDX_R_EYE_BOT = 374
    private const val IDX_R_EYE_TOP_IN = 385
    private const val IDX_R_EYE_BOT_IN = 380
    private const val IDX_R_EYE_TOP_OUT = 387
    private const val IDX_R_EYE_BOT_OUT = 373

    // Bony eye sockets / orbital rims (lateral & infraorbital bone margins)
    private const val IDX_L_ORBITAL_CORNER = 130
    private const val IDX_R_ORBITAL_CORNER = 359
    private const val IDX_L_ORBITAL_LAT = 226
    private const val IDX_R_ORBITAL_LAT = 446
    private const val IDX_L_INFRAORBITAL_MID = 118
    private const val IDX_R_INFRAORBITAL_MID = 347
    private const val IDX_L_INFRAORBITAL_LAT = 117
    private const val IDX_R_INFRAORBITAL_LAT = 346

    // Rigid nasal bone & cartilage
    private const val IDX_GLABELLA = 168
    private const val IDX_NOSE_BRIDGE_TOP = 6
    private const val IDX_NOSE_BRIDGE_MID = 197
    private const val IDX_NOSE_BRIDGE_LOW = 195
    private const val IDX_NOSE_TIP = 4
    private const val IDX_SUBNASALE = 2
    private const val IDX_LEFT_ALAR = 98
    private const val IDX_RIGHT_ALAR = 327

    // Upper cheekbone / zygomatic arch (rigid bone, above lower face)
    private const val IDX_L_ZYGOMA = 123
    private const val IDX_R_ZYGOMA = 352

    /**
     * Ordered 22 rigid bony landmarks stored as canonical (x, y) pairs in FaceMetrics.
     * Order matches [BONY_LANDMARK_WEIGHTS] 1:1.
     */
    val BONY_LANDMARK_INDICES = intArrayOf(
        // Tier 1: Eye corners / canthi (4 points, 32% weight)
        IDX_L_EYE_OUTER,
        IDX_L_EYE_INNER,
        IDX_R_EYE_INNER,
        IDX_R_EYE_OUTER,
        // Tier 2: Bony eye sockets / orbital rims (8 points, 24% weight)
        IDX_L_ORBITAL_CORNER,
        IDX_R_ORBITAL_CORNER,
        IDX_L_ORBITAL_LAT,
        IDX_R_ORBITAL_LAT,
        IDX_L_INFRAORBITAL_MID,
        IDX_R_INFRAORBITAL_MID,
        IDX_L_INFRAORBITAL_LAT,
        IDX_R_INFRAORBITAL_LAT,
        // Tier 3: Rigid nose bone & cartilage (8 points, 38% weight)
        IDX_GLABELLA,
        IDX_NOSE_BRIDGE_TOP,
        IDX_NOSE_BRIDGE_MID,
        IDX_NOSE_BRIDGE_LOW,
        IDX_NOSE_TIP,
        IDX_SUBNASALE,
        IDX_LEFT_ALAR,
        IDX_RIGHT_ALAR,
        // Tier 4: Upper cheekbones / zygomatic arch (2 points, 6% weight)
        IDX_L_ZYGOMA,
        IDX_R_ZYGOMA
    )

    val BONY_LANDMARK_WEIGHTS = floatArrayOf(
        // Tier 1: Eye corners = 32%
        8.0f, 8.0f, 8.0f, 8.0f,
        // Tier 2: Eye sockets / orbital rims = 24%
        3.5f, 3.5f, 2.5f, 2.5f,
        3.0f, 3.0f, 3.0f, 3.0f,
        // Tier 3: Rigid nose bone & cartilage = 38%
        4.0f, 4.5f, 5.0f, 4.5f,
        8.5f, 4.5f, 3.5f, 3.5f,
        // Tier 4: Upper cheekbones = 6%
        3.0f, 3.0f
    )

    val BONY_FLOAT_COUNT = BONY_LANDMARK_INDICES.size * 2 // 44 floats

    internal val MIRROR_PAIRS = arrayOf(
        0 to 3,   // outer eye canthi
        1 to 2,   // inner eye canthi
        4 to 5,   // orbital corners
        6 to 7,   // lateral orbital rims
        8 to 9,   // mid infraorbital rims
        10 to 11, // lateral infraorbital rims
        18 to 19, // alar wings
        20 to 21  // zygomatic arches
    )
    internal val MIDLINE_INDICES = intArrayOf(12, 13, 14, 15, 16, 17) // glabella through subnasale

    /**
     * Extracts pure eye-corner-anchored rigid bony face structure metrics from a 468-pt 3D mesh.
     */
    fun extractFromMesh468(
        meshPoints: List<Point3F>,
        alignment: FaceAlignment,
        faceSharpness: Float = 0.75f
    ): FaceMetrics {
        if (meshPoints.size < 468) {
            return FaceMetrics(
                has3DMesh = false,
                faceSharpness = faceSharpness.finiteOr(0.75f).coerceIn(0.05f, 1f)
            )
        }

        // Pure bone-anchored eye-corner frame (zero eyelid/expression contamination)
        val pLOut = meshPoints[IDX_L_EYE_OUTER]
        val pLIn = meshPoints[IDX_L_EYE_INNER]
        val pRIn = meshPoints[IDX_R_EYE_INNER]
        val pROut = meshPoints[IDX_R_EYE_OUTER]

        val lCanX = 0.5f * (pLOut.x + pLIn.x)
        val lCanY = 0.5f * (pLOut.y + pLIn.y)
        val lCanZ = 0.5f * (pLOut.z + pLIn.z)
        val rCanX = 0.5f * (pRIn.x + pROut.x)
        val rCanY = 0.5f * (pRIn.y + pROut.y)
        val rCanZ = 0.5f * (pRIn.z + pROut.z)

        val cx0 = 0.5f * (lCanX + rCanX)
        val cy0 = 0.5f * (lCanY + rCanY)
        val cz0 = 0.5f * (lCanZ + rCanZ)

        val dxEye = (rCanX - lCanX).toDouble()
        val dyEye = (rCanY - lCanY).toDouble()
        val dzEye = (rCanZ - lCanZ).toDouble()
        val dist2D = hypot(dxEye, dyEye).toFloat()
        val dist3D = sqrt(dxEye * dxEye + dyEye * dyEye + dzEye * dzEye).toFloat()
        val canthusIod = (if (dist3D.isFinite() && dist3D >= 4f) dist3D else alignment.effectiveEyeDist)
            .finiteOr(alignment.effectiveEyeDist)
            .coerceAtLeast(4f)

        val rollRad = if (dist2D.isFinite() && dist2D >= 4f) {
            atan2(dyEye, dxEye)
        } else {
            Math.toRadians(alignment.rollDeg.toDouble())
        }
        val c = cos(-rollRad)
        val s = sin(-rollRad)

        fun canon(idx: Int): Point3F {
            val p = meshPoints[idx]
            val dx = p.x - cx0
            val dy = p.y - cy0
            val rx = ((dx * c - dy * s) / canthusIod).toFloat()
            val ry = ((dx * s + dy * c) / canthusIod).toFloat()
            val rz = (p.z - cz0) / canthusIod
            return Point3F(rx, ry, rz)
        }

        // 1. Canonical rigid bony 22 (x, y) landmarks
        val bonyPts = FloatArray(BONY_FLOAT_COUNT)
        for (i in BONY_LANDMARK_INDICES.indices) {
            val pt = canon(BONY_LANDMARK_INDICES[i])
            bonyPts[i * 2] = pt.x.finiteOr(0f).coerceIn(-2.5f, 2.5f)
            bonyPts[i * 2 + 1] = pt.y.finiteOr(0f).coerceIn(-2.5f, 2.5f)
        }

        // 2. Pure 3D rigid bony yaw, pitch, and nose-depth perspective
        val lOuter = canon(IDX_L_EYE_OUTER)
        val lInner = canon(IDX_L_EYE_INNER)
        val rInner = canon(IDX_R_EYE_INNER)
        val rOuter = canon(IDX_R_EYE_OUTER)
        val lOrbCorner = canon(IDX_L_ORBITAL_CORNER)
        val rOrbCorner = canon(IDX_R_ORBITAL_CORNER)
        val lOrbLat = canon(IDX_L_ORBITAL_LAT)
        val rOrbLat = canon(IDX_R_ORBITAL_LAT)
        val lInfraMid = canon(IDX_L_INFRAORBITAL_MID)
        val rInfraMid = canon(IDX_R_INFRAORBITAL_MID)
        val lZygoma = canon(IDX_L_ZYGOMA)
        val rZygoma = canon(IDX_R_ZYGOMA)
        val glabella = canon(IDX_GLABELLA)
        val noseTip = canon(IDX_NOSE_TIP)
        val subnasale = canon(IDX_SUBNASALE)

        fun yawAngleDeg(leftPt: Point3F, rightPt: Point3F, minSpan: Float): Float {
            val span = (rightPt.x - leftPt.x).coerceAtLeast(minSpan)
            return Math.toDegrees(atan2((rightPt.z - leftPt.z).toDouble(), span.toDouble())).toFloat()
        }

        val meshYawDeg =
            0.40f * yawAngleDeg(lOuter, rOuter, 0.4f) +
                0.25f * yawAngleDeg(lOrbCorner, rOrbCorner, 0.4f) +
                0.15f * yawAngleDeg(lOrbLat, rOrbLat, 0.4f) +
                0.20f * yawAngleDeg(lZygoma, rZygoma, 0.4f)

        val bridgePitchDeg = Math.toDegrees(
            atan2((subnasale.z - glabella.z).toDouble(), (subnasale.y - glabella.y).coerceAtLeast(0.2f).toDouble())
        ).toFloat()
        val infraMidY = 0.5f * (lInfraMid.y + rInfraMid.y)
        val infraMidZ = 0.5f * (lInfraMid.z + rInfraMid.z)
        val socketPitchDeg = Math.toDegrees(
            atan2((infraMidZ - glabella.z).toDouble(), (infraMidY - glabella.y).coerceAtLeast(0.12f).toDouble())
        ).toFloat()
        val meshPitchDeg = 0.65f * bridgePitchDeg + 0.35f * socketPitchDeg

        val orbitalMidZ = 0.5f * (lOrbCorner.z + rOrbCorner.z)
        val noseDepthRatio = orbitalMidZ - noseTip.z

        // 3. Geometric EAR used ONLY for dead-shut blink safety floor
        val leftEyeWidth = dist2D(lOuter, lInner).coerceAtLeast(0.08f)
        val leftEyeHeight = (
            dist2D(canon(IDX_L_EYE_TOP_OUT), canon(IDX_L_EYE_BOT_OUT)) +
                1.5f * dist2D(canon(IDX_L_EYE_TOP), canon(IDX_L_EYE_BOT)) +
                dist2D(canon(IDX_L_EYE_TOP_IN), canon(IDX_L_EYE_BOT_IN))
            ) / 3.5f
        val leftEar = leftEyeHeight / leftEyeWidth

        val rightEyeWidth = dist2D(rInner, rOuter).coerceAtLeast(0.08f)
        val rightEyeHeight = (
            dist2D(canon(IDX_R_EYE_TOP_IN), canon(IDX_R_EYE_BOT_IN)) +
                1.5f * dist2D(canon(IDX_R_EYE_TOP), canon(IDX_R_EYE_BOT)) +
                dist2D(canon(IDX_R_EYE_TOP_OUT), canon(IDX_R_EYE_BOT_OUT))
            ) / 3.5f
        val rightEar = rightEyeHeight / rightEyeWidth

        return FaceMetrics(
            has3DMesh = true,
            bonyLandmarks = bonyPts,
            meshYawDeg = meshYawDeg.finiteOr(0f).coerceIn(-65f, 65f),
            meshPitchDeg = meshPitchDeg.finiteOr(0f).coerceIn(-65f, 65f),
            noseDepthRatio = noseDepthRatio.finiteOr(0.35f).coerceIn(-0.5f, 1.8f),
            leftEyeAspectRatio = leftEar.finiteOr(0.28f).coerceIn(0f, 0.8f),
            rightEyeAspectRatio = rightEar.finiteOr(0.28f).coerceIn(0f, 0.8f),
            faceSharpness = faceSharpness.finiteOr(0.75f).coerceIn(0.05f, 1f)
        )
    }

    /**
     * Weighted RMS Euclidean drift (in eye-corner IOD units) across the 22 rigid bony landmarks.
     */
    fun weightedBonyDrift(candPts: FloatArray, basePts: FloatArray): Float {
        if (candPts.size < BONY_FLOAT_COUNT || basePts.size < BONY_FLOAT_COUNT) return 0f
        var sumW = 0.0
        var sumWErrSq = 0.0
        for (i in BONY_LANDMARK_WEIGHTS.indices) {
            val w = BONY_LANDMARK_WEIGHTS[i].toDouble()
            val dx = (candPts[i * 2] - basePts[i * 2]).toDouble()
            val dy = (candPts[i * 2 + 1] - basePts[i * 2 + 1]).toDouble()
            sumW += w
            sumWErrSq += w * (dx * dx + dy * dy)
        }
        return if (sumW > 1e-6) sqrt(sumWErrSq / sumW).toFloat() else 0f
    }

    /**
     * Frontal horizontal symmetry error across rigid bony landmarks for no-baseplate mode.
     */
    fun frontalBonyAsymmetry(pts: FloatArray): Float {
        if (pts.size < BONY_FLOAT_COUNT) return 0f
        var sumW = 0.0
        var sumWErrSq = 0.0
        for (idx in MIDLINE_INDICES) {
            val w = BONY_LANDMARK_WEIGHTS[idx].toDouble()
            val x = pts[idx * 2].toDouble()
            sumW += w
            sumWErrSq += w * x * x
        }
        for ((lIdx, rIdx) in MIRROR_PAIRS) {
            val w = 0.5 * (BONY_LANDMARK_WEIGHTS[lIdx] + BONY_LANDMARK_WEIGHTS[rIdx])
            val dxSym = (pts[lIdx * 2] + pts[rIdx * 2]).toDouble() * 0.5
            val dySym = (pts[lIdx * 2 + 1] - pts[rIdx * 2 + 1]).toDouble() * 0.5
            sumW += w
            sumWErrSq += w * (dxSym * dxSym + dySym * dySym)
        }
        return if (sumW > 1e-6) sqrt(sumWErrSq / sumW).toFloat() else 0f
    }

    /**
     * Computes contrast-normalized, directional-lighting-invariant optical focus sharpness
     * strictly inside an inner-face elliptical mask (eyes, brows, upper nose bridge, inner cheeks).
     */
    fun computeInnerFaceSharpnessFromGray(
        gray: FloatArray,
        size: Int = SHARPNESS_PATCH_SIZE,
        eyeFraction: Float = SHARPNESS_EYE_FRACTION,
        eyeYFraction: Float = SHARPNESS_EYE_Y
    ): Float {
        if (gray.size < size * size || size < 32) return 0.7f

        val cx = size * 0.5f
        val cy = size * (eyeYFraction + 0.06f)
        val iod = size * eyeFraction
        val outerRx = 0.86f * iod
        val outerRy = 0.72f * iod
        val evalRx = (outerRx - 5f).coerceAtLeast(8f)
        val evalRy = (outerRy - 5f).coerceAtLeast(8f)

        val outerMask = BooleanArray(size * size)
        val maskF = FloatArray(size * size)
        val maskedGray = FloatArray(size * size)
        var maskCount = 0
        for (y in 0 until size) {
            val ny = (y - cy) / outerRy
            val ny2 = ny * ny
            if (ny2 >= 1f) continue
            val row = y * size
            for (x in 0 until size) {
                val nx = (x - cx) / outerRx
                if (nx * nx + ny2 <= 1f) {
                    val idx = row + x
                    outerMask[idx] = true
                    maskF[idx] = 1f
                    maskedGray[idx] = gray[idx]
                    maskCount++
                }
            }
        }
        if (maskCount < 64) return 0.7f

        val b1 = maskedBoxBlur(maskedGray, maskF, size, radius = 1)
        val b2 = maskedBoxBlur(maskedGray, maskF, size, radius = 2)
        val b4 = maskedBoxBlur(maskedGray, maskF, size, radius = 4)

        var fineSumSq = 0.0
        var coarseSumSq = 0.0
        var evalCount = 0
        for (y in 4 until size - 4) {
            val ny = (y - cy) / evalRy
            val ny2 = ny * ny
            if (ny2 >= 1f) continue
            val row = y * size
            for (x in 4 until size - 4) {
                val nx = (x - cx) / evalRx
                if (nx * nx + ny2 > 1f) continue
                val idx = row + x
                if (!outerMask[idx]) continue

                val hf0 = gray[idx] - b1[idx]
                val hf1 = b1[idx] - b2[idx]
                val fine = 0.55f * hf0 + 0.45f * hf1
                val coarse = b1[idx] - b4[idx]

                fineSumSq += (fine * fine).toDouble()
                coarseSumSq += (coarse * coarse).toDouble()
                evalCount++
            }
        }
        if (evalCount < 32) return 0.7f

        val fineRms = sqrt(fineSumSq / evalCount)
        val coarseRms = sqrt(coarseSumSq / evalCount)
        if (coarseRms < 0.8) return 0.15f

        val ratio = fineRms / (coarseRms + 1.0)
        return (ratio / (ratio + 0.24)).toFloat().coerceIn(0.05f, 1f)
    }

    private fun maskedBoxBlur(
        maskedSrc: FloatArray,
        maskF: FloatArray,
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
                sumV += maskedSrc[row + xi]
                sumW += maskF[row + xi]
            }
            for (x in 0 until size) {
                valTmp[row + x] = sumV
                wTmp[row + x] = sumW
                val remX = (x - radius).coerceIn(0, size - 1)
                val addX = (x + radius + 1).coerceIn(0, size - 1)
                sumV += maskedSrc[row + addX] - maskedSrc[row + remX]
                sumW += maskF[row + addX] - maskF[row + remX]
            }
        }

        for (x in 0 until size) {
            var sumV = 0f
            var sumW = 0f
            for (k in -radius..radius) {
                val yi = k.coerceIn(0, size - 1)
                val idx = yi * size + x
                sumV += valTmp[idx]
                sumW += wTmp[idx]
            }
            for (y in 0 until size) {
                val idx = y * size + x
                out[idx] = if (sumW > 1e-4f) sumV / sumW else 0f
                val remY = (y - radius).coerceIn(0, size - 1)
                val addY = (y + radius + 1).coerceIn(0, size - 1)
                sumV += valTmp[addY * size + x] - valTmp[remY * size + x]
                sumW += wTmp[addY * size + x] - wTmp[remY * size + x]
            }
        }
        return out
    }

    private fun dist2D(a: Point3F, b: Point3F): Float =
        hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback
}
