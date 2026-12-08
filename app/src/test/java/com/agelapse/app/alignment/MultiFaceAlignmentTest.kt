package com.agelapse.app.alignment

import com.agelapse.app.data.AgelapseRepository
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Point2F
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class MultiFaceAlignmentTest {

    private fun sampleSyntheticFace(x: Double, y: Double, cx: Double, cy: Double, scale: Double = 1.0): Double {
        val sx = (x - cx) / scale
        val sy = (y - cy) / scale
        val lEye = -110.0 * exp(-(((sx + 25.0) / 7.5).let { it * it } + (sy / 4.5).let { it * it }))
        val rEye = -110.0 * exp(-(((sx - 25.0) / 7.5).let { it * it } + (sy / 4.5).let { it * it }))
        val lPupil = -90.0 * exp(-(((sx + 25.0) / 2.5).let { it * it } + (sy / 2.5).let { it * it }))
        val rPupil = -90.0 * exp(-(((sx - 25.0) / 2.5).let { it * it } + (sy / 2.5).let { it * it }))
        val lBrow = -55.0 * exp(-(((sx + 25.0) / 12.0).let { it * it } + ((sy + 11.0) / 2.5).let { it * it }))
        val rBrow = -55.0 * exp(-(((sx - 25.0) / 12.0).let { it * it } + ((sy + 11.0) / 2.5).let { it * it }))
        val nose = 45.0 * exp(-((sx / 5.0).let { it * it } + ((sy - 22.0) / 14.0).let { it * it }))
        return (lEye + rEye + lPupil + rPupil + lBrow + rBrow + nose)
    }

    @Test
    fun registrationRefinerMatchesSoloQualityWhenNeighborFaceIsAdjacent() {
        val size = 192
        val px = size * 0.5
        val py = size * 0.43

        val trueTx = 2.8
        val trueTy = -2.2
        val trueDs = 0.035
        val trueTh = Math.toRadians(2.0)
        val s = 1.0 + trueDs
        val c = cos(trueTh)
        val sn = sin(trueTh)

        val base = FloatArray(size * size)
        val candSolo = FloatArray(size * size)
        val candMulti = FloatArray(size * size)

        for (y in 0 until size) {
            for (x in 0 until size) {
                val baseVal = (160.0 + sampleSyntheticFace(x.toDouble(), y.toDouble(), px, py)).coerceIn(10.0, 245.0)
                base[y * size + x] = baseVal.toFloat()

                val dx = x - px - trueTx
                val dy = y - py - trueTy
                val bx = px + (c * dx + sn * dy) / s
                val by = py + (-sn * dx + c * dy) / s
                val soloVal = (160.0 + sampleSyntheticFace(bx, by, px, py)).coerceIn(10.0, 245.0)
                candSolo[y * size + x] = soloVal.toFloat()

                // Add a strong, high-contrast adjacent second face right beside the target face
                val neighborCenterX = px + 82.0
                val neighborCenterY = py + 8.0
                val neighborSignal = sampleSyntheticFace(x.toDouble(), y.toDouble(), neighborCenterX, neighborCenterY, scale = 1.15) * 1.4
                val glassesRim = if (abs(x - neighborCenterX) < 38.0 && abs(y - neighborCenterY) < 18.0) -65.0 else 0.0
                val multiVal = (soloVal + neighborSignal + glassesRim).coerceIn(5.0, 250.0)
                candMulti[y * size + x] = multiVal.toFloat()
            }
        }

        val soloDelta = BaseplateRegistrationRefiner.solveMultiScaleSimilarity(base, candSolo, size)
        val multiDelta = BaseplateRegistrationRefiner.solveMultiScaleSimilarity(base, candMulti, size)

        assertTrue("Solo registration should be accepted", soloDelta.accepted)
        assertTrue("Multi-face registration should be accepted", multiDelta.accepted)

        // Adding a neighbor face outside the target face must not degrade the solved alignment
        assertEquals("tx degraded by neighbor face", soloDelta.tx, multiDelta.tx, 0.08f)
        assertEquals("ty degraded by neighbor face", soloDelta.ty, multiDelta.ty, 0.08f)
        assertEquals("scale degraded by neighbor face", soloDelta.dScale, multiDelta.dScale, 0.002f)
        assertEquals("roll degraded by neighbor face", soloDelta.dRollRad, multiDelta.dRollRad, 0.002f)
    }

    @Test
    fun registrationRefinerExcludesCheekToCheekNeighborWhileProtectingCoreEyes() {
        val size = 192
        val px = size * 0.5
        val py = size * 0.43

        val trueTx = -2.4
        val trueTy = 1.9
        val base = FloatArray(size * size)
        val candCheekToCheek = FloatArray(size * size)

        // Very close cheek-to-cheek intrusion at x >= 142 (inside the outer 0.34*192=65px ellipse)
        val intrusionLeft = 142f
        val quad = floatArrayOf(
            intrusionLeft, 30f,
            190f, 30f,
            190f, 150f,
            intrusionLeft, 150f
        )

        for (y in 0 until size) {
            for (x in 0 until size) {
                base[y * size + x] = (160.0 + sampleSyntheticFace(x.toDouble(), y.toDouble(), px, py)).coerceIn(10.0, 245.0).toFloat()
                val soloVal = (160.0 + sampleSyntheticFace(x - trueTx, y - trueTy, px, py)).coerceIn(10.0, 245.0)
                val stripe = if (x >= intrusionLeft && y in 30..150) {
                    if ((x + y) % 4 < 2) 95.0 else -95.0
                } else 0.0
                candCheekToCheek[y * size + x] = (soloVal + stripe).coerceIn(5.0, 250.0).toFloat()
            }
        }

        val excludedMask = BaseplateRegistrationRefiner.rasterizeExcludedQuads(size, listOf(quad))
        assertNotNull(excludedMask)
        // Core eye pixels at (px + 25, py) must NEVER be excluded even if a box reaches inward
        val rightEyeIdx = py.toInt() * size + (px + 25.0).toInt()
        assertFalse(excludedMask!![rightEyeIdx])
        // Intrusion pixel outside core must be excluded
        assertTrue(excludedMask[py.toInt() * size + 152])

        val delta = BaseplateRegistrationRefiner.solveMultiScaleSimilarity(base, candCheekToCheek, size, excludedMask)
        assertTrue("Expected accepted refinement with exclusion mask", delta.accepted)
        assertEquals(trueTx.toFloat(), delta.tx, 0.35f)
        assertEquals(trueTy.toFloat(), delta.ty, 0.35f)
    }

    @Test
    fun selectTargetMeshIndexRejectsNeighborFaceAndPicksCenteredTarget() {
        val targetCropBox = FaceBox(left = 88f, top = 88f, right = 296f, bottom = 296f)

        // Neighbor face sits off to the right edge of the 384x384 crop; target mesh was missed -> must return -1
        val neighborOnly = listOf(FaceBox(left = 260f, top = 90f, right = 380f, bottom = 280f))
        assertEquals(-1, HybridFaceAnalyzer.selectTargetMeshIndex(neighborOnly, targetCropBox))

        // Tiny background face near center -> rejected by scale gate
        val tinyBgFace = listOf(FaceBox(left = 175f, top = 175f, right = 215f, bottom = 215f))
        assertEquals(-1, HybridFaceAnalyzer.selectTargetMeshIndex(tinyBgFace, targetCropBox))

        // Both neighbor and target returned -> picks the centered target mesh (index 1)
        val both = listOf(
            FaceBox(left = 270f, top = 95f, right = 382f, bottom = 285f),
            FaceBox(left = 94f, top = 92f, right = 290f, bottom = 292f)
        )
        assertEquals(1, HybridFaceAnalyzer.selectTargetMeshIndex(both, targetCropBox))
    }

    @Test
    fun computeStraightenRotationDegMatchesEyeLineAndMlKitEulerZSign() {
        // Head tilted counter-clockwise by ~14 deg in image plane:
        // viewer's left eye is lower (y=125), viewer's right eye is higher (y=100), ML Kit headEulerAngleZ = +14f.
        // Straightening in Android Matrix (CW positive) requires +14 deg clockwise rotation!
        val ccwFromEyes = HybridFaceAnalyzer.computeStraightenRotationDeg(
            viewerLeftEye = Point2F(100f, 125f),
            viewerRightEye = Point2F(200f, 100f),
            eulerZDeg = 14f
        )
        assertEquals(14.036f, ccwFromEyes, 0.1f)

        val ccwFromEuler = HybridFaceAnalyzer.computeStraightenRotationDeg(
            viewerLeftEye = null,
            viewerRightEye = null,
            eulerZDeg = 14f
        )
        assertEquals(14f, ccwFromEuler, 0.01f)

        // Head tilted clockwise by ~14 deg -> needs -14 deg CCW rotation
        val cwFromEyes = HybridFaceAnalyzer.computeStraightenRotationDeg(
            viewerLeftEye = Point2F(100f, 100f),
            viewerRightEye = Point2F(200f, 125f),
            eulerZDeg = -14f
        )
        assertEquals(-14.036f, cwFromEyes, 0.1f)
    }

    @Test
    fun deduplicateAndFilterOtherFaceBoxesHandlesNeighborsAndDuplicates() {
        val faceA = FaceBox(100f, 100f, 300f, 300f)
        val faceADup = FaceBox(104f, 102f, 298f, 296f) // Near-duplicate of faceA
        val faceB = FaceBox(280f, 110f, 480f, 310f)    // Distinct cheek-to-cheek neighbor

        val kept = HybridFaceAnalyzer.deduplicateFaceBoxIndices(listOf(faceA, faceADup, faceB))
        assertEquals(listOf(0, 2), kept)

        val othersForA = HybridFaceAnalyzer.filterOtherFaceBoxes(faceA, listOf(faceA, faceADup, faceB))
        assertEquals(listOf(faceB), othersForA)
    }

    @Test
    fun rawAlignmentPreservedAndReanalysisKeepsSelectedFace() {
        val rawAlign = FaceAlignment.fromTwoEyes(440f, 450f, 560f, 450f, isManual = false)
        val refinedAlign = rawAlign.copy(eyeCenterX = 502f, refinedToBaseplate = true)

        val faceA = DetectedFace(
            index = 0,
            box = FaceBox(100f, 100f, 350f, 350f),
            alignment = FaceAlignment.fromTwoEyes(180f, 200f, 270f, 200f, isManual = false)
        )
        val faceB = DetectedFace(
            index = 1,
            box = FaceBox(380f, 300f, 620f, 560f),
            alignment = refinedAlign,
            rawAlignment = rawAlign
        )
        assertEquals(rawAlign, faceB.unrefinedAlignment)

        val entry = PhotoEntry(
            id = "p1",
            fileName = "p1.jpg",
            width = 1000,
            height = 1000,
            capturedAtMillis = 1000L,
            faces = listOf(faceA, faceB),
            selectedFaceIndex = 1
        )
        assertEquals(listOf(faceA.box), AgelapseRepository.extractOtherFaceBoxes(entry))

        // After reanalysis with reversed face order, previously selected face B is preserved by box IoU
        val reordered = listOf(
            faceB.copy(index = 0, box = FaceBox(386f, 305f, 616f, 555f)),
            faceA.copy(index = 1)
        )
        val preservedIdx = AgelapseRepository.resolvePreservedFaceIndex(
            previousSelectedBox = entry.activeFace?.box,
            newFaces = reordered,
            fallbackIndex = 1
        )
        assertEquals(0, preservedIdx)
    }
}
