package com.agelapse.app.alignment

import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.Point2F
import com.agelapse.app.model.Point3F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class ProcrustesAlignerTest {

    @Test
    fun procrustesRecoversExactScaleRotationAndTranslation() {
        val trueScale = 140.0
        val trueAngleDeg = 23.5
        val rad = Math.toRadians(trueAngleDeg)
        val trueTx = 512.0
        val trueTy = 384.0

        val canonical = listOf(
            Point2F(-0.5f, 0f) to 4.0f,
            Point2F(0.5f, 0f) to 4.0f,
            Point2F(0f, -0.05f) to 2.2f,
            Point2F(0f, 0.56f) to 1.2f,
            Point2F(-0.22f, 0.50f) to 1.0f,
            Point2F(0.22f, 0.50f) to 1.0f
        )

        val pairs = canonical.map { (c, w) ->
            val ox = trueScale * (cos(rad) * c.x - sin(rad) * c.y) + trueTx
            val oy = trueScale * (sin(rad) * c.x + cos(rad) * c.y) + trueTy
            ProcrustesAligner.WeightedLandmark(Point2F(ox.toFloat(), oy.toFloat()), c, w)
        }

        val fit = ProcrustesAligner.solveWeightedProcrustes(pairs)
        assertNotNull(fit)
        assertEquals(trueScale.toFloat(), fit!!.scale, 0.05f)
        assertEquals(trueAngleDeg.toFloat(), Math.toDegrees(fit.rollRad.toDouble()).toFloat(), 0.05f)
        assertEquals(trueTx.toFloat(), fit.tx, 0.05f)
        assertEquals(trueTy.toFloat(), fit.ty, 0.05f)
        assertTrue(fit.residualNormalized < 0.001f)
    }

    @Test
    fun yawCompensationPreventsZoomPumpingOnTurnedHead() {
        val baseMesh = buildSyntheticMesh(eyeDist = 120f, rollDeg = -10f, yawDeg = 0f)
        val turnedMesh = buildSyntheticMesh(eyeDist = 120f, rollDeg = -10f, yawDeg = 24f)

        val frontal = ProcrustesAligner.alignFromMesh468(baseMesh, yawDeg = 0f)!!
        val turned = ProcrustesAligner.alignFromMesh468(turnedMesh, yawDeg = 24f)!!

        // A naive 2D eye-only aligner shrinks observed eye distance by cos(24°) ≈ 0.9135 (~9% zoom error).
        // Our 3D + yaw-compensated aligner keeps effectiveEyeDist close to the true physical 120px.
        assertEquals(120f, frontal.effectiveEyeDist, 2.0f)
        assertTrue(
            "Expected yaw-compensated scale near 120, got ${turned.effectiveEyeDist}",
            turned.effectiveEyeDist > 114f && turned.effectiveEyeDist < 126f
        )
        assertEquals(-10f, frontal.rollDeg, 0.5f)
        assertEquals(-10f, turned.rollDeg, 1.5f)
    }

    @Test
    fun subjectMatchingSelectsMatchingPersonInGroupShot() {
        val babyDescriptor = floatArrayOf(0.9f, 0.2f, 0.1f, 0.0f)
        val parentDescriptor = floatArrayOf(0.1f, 0.2f, 0.9f, 0.3f)

        val parentFace = DetectedFace(
            index = 0,
            box = FaceBox(100f, 100f, 500f, 500f), // Bigger face!
            alignment = FaceAlignment.fromTwoEyes(200f, 250f, 380f, 250f, isManual = false),
            descriptor = parentDescriptor
        )
        val babyFace = DetectedFace(
            index = 1,
            box = FaceBox(520f, 300f, 700f, 480f), // Smaller face!
            alignment = FaceAlignment.fromTwoEyes(570f, 370f, 650f, 370f, isManual = false),
            descriptor = babyDescriptor
        )

        val picked = ProcrustesAligner.pickBestFaceIndex(
            candidates = listOf(parentFace, babyFace),
            referenceDescriptors = listOf(babyDescriptor),
            imageWidth = 1000,
            imageHeight = 1000
        )
        assertEquals(1, picked)
    }

    @Test
    fun autoFillZoomCoversAllCanvasCornersForRotatedPhoto() {
        val alignment = FaceAlignment(
            leftEyeX = 440f,
            leftEyeY = 480f,
            rightEyeX = 560f,
            rightEyeY = 520f,
            eyeCenterX = 500f,
            eyeCenterY = 500f,
            effectiveEyeDist = 126.5f,
            rollDeg = 18.4f
        )
        val noFill = ProcrustesAligner.computeRenderTransform(
            alignment = alignment,
            outputWidth = 1080,
            outputHeight = 1080,
            faceSizeFraction = 0.25f,
            eyeVerticalAnchor = 0.43f,
            srcWidth = 1000,
            srcHeight = 1000,
            autoFillFrame = false
        )
        val withFill = ProcrustesAligner.computeRenderTransform(
            alignment = alignment,
            outputWidth = 1080,
            outputHeight = 1080,
            faceSizeFraction = 0.25f,
            eyeVerticalAnchor = 0.43f,
            srcWidth = 1000,
            srcHeight = 1000,
            autoFillFrame = true
        )
        assertTrue(withFill.scale >= noFill.scale)
    }

    private fun buildSyntheticMesh(eyeDist: Float, rollDeg: Float, yawDeg: Float): List<Point3F> {
        val pts = MutableList(468) { Point3F(500f, 500f, 0f) }
        val rollRad = Math.toRadians(rollDeg.toDouble())
        val yawRad = Math.toRadians(yawDeg.toDouble())
        val cosY = cos(yawRad)
        val sinY = sin(yawRad)
        val cosR = cos(rollRad)
        val sinR = sin(rollRad)

        fun setPt(idx: Int, cx: Float, cy: Float, cz: Float = 0f) {
            // Apply yaw around Y in canonical face coordinates, then roll around Z, then scale & translate
            val yx = cx * cosY + cz * sinY
            val yz = -cx * sinY + cz * cosY
            val rx = yx * cosR - cy * sinR
            val ry = yx * sinR + cy * cosR
            pts[idx] = Point3F(
                x = (500.0 + rx * eyeDist).toFloat(),
                y = (500.0 + ry * eyeDist).toFloat(),
                z = (yz * eyeDist).toFloat()
            )
        }

        setPt(ProcrustesAligner.IDX_LEFT_EYE_OUTER, -0.73f, 0.00f)
        setPt(ProcrustesAligner.IDX_LEFT_EYE_INNER, -0.27f, 0.01f)
        setPt(ProcrustesAligner.IDX_LEFT_EYE_TOP, -0.50f, -0.06f)
        setPt(ProcrustesAligner.IDX_LEFT_EYE_BOTTOM, -0.50f, 0.06f)
        setPt(ProcrustesAligner.IDX_RIGHT_EYE_INNER, 0.27f, 0.01f)
        setPt(ProcrustesAligner.IDX_RIGHT_EYE_OUTER, 0.73f, 0.00f)
        setPt(ProcrustesAligner.IDX_RIGHT_EYE_TOP, 0.50f, -0.06f)
        setPt(ProcrustesAligner.IDX_RIGHT_EYE_BOTTOM, 0.50f, 0.06f)
        setPt(ProcrustesAligner.IDX_GLABELLA, 0.00f, -0.05f)
        setPt(ProcrustesAligner.IDX_NOSE_BRIDGE_TOP, 0.00f, 0.06f)
        setPt(ProcrustesAligner.IDX_NOSE_BRIDGE_MID, 0.00f, 0.22f)
        setPt(ProcrustesAligner.IDX_NOSE_BRIDGE_LOW, 0.00f, 0.34f)
        setPt(ProcrustesAligner.IDX_NOSE_TIP, 0.00f, 0.45f)
        setPt(ProcrustesAligner.IDX_SUBNASALE, 0.00f, 0.56f)
        setPt(ProcrustesAligner.IDX_LEFT_ALAR, -0.22f, 0.50f)
        setPt(ProcrustesAligner.IDX_RIGHT_ALAR, 0.22f, 0.50f)
        setPt(ProcrustesAligner.IDX_LEFT_ORBITAL, -0.78f, 0.01f)
        setPt(ProcrustesAligner.IDX_RIGHT_ORBITAL, 0.78f, 0.01f)
        return pts
    }
}
