package com.agelapse.app.alignment

import com.agelapse.app.data.ImageUtils
import com.agelapse.app.ui.screens.computeStudioPrefetchOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class PerformanceOptimizationTest {

    private fun synthesizeCanonicalFace(
        size: Int = 192,
        dx: Double = 0.0,
        dy: Double = 0.0,
        rollRad: Double = 0.0,
        scale: Double = 1.0
    ): FloatArray {
        val out = FloatArray(size * size)
        val px = size * 0.5
        val py = size * 0.43
        val c = cos(rollRad)
        val s = sin(rollRad)
        for (y in 0 until size) {
            for (x in 0 until size) {
                val rx = (x - px - dx) / scale
                val ry = (y - py - dy) / scale
                val sx = px + (c * rx + s * ry)
                val sy = py + (-s * rx + c * ry)

                val lEye = exp(-(((sx - 71.0) / 7.0).let { it * it } + ((sy - 82.5) / 4.5).let { it * it }))
                val rEye = exp(-(((sx - 121.0) / 7.0).let { it * it } + ((sy - 82.5) / 4.5).let { it * it }))
                val nose = exp(-(((sx - 96.0) / 5.0).let { it * it } + ((sy - 104.0) / 14.0).let { it * it }))
                val browL = exp(-(((sx - 71.0) / 11.0).let { it * it } + ((sy - 69.0) / 3.0).let { it * it }))
                val browR = exp(-(((sx - 121.0) / 11.0).let { it * it } + ((sy - 69.0) / 3.0).let { it * it }))
                val skin = 165.0 - 95.0 * (lEye + rEye) - 50.0 * (browL + browR) + 35.0 * nose
                out[y * size + x] = skin.coerceIn(10.0, 245.0).toFloat()
            }
        }
        return out
    }

    @Test
    fun preparedRegistrationRefinerMatchesDirectSolveExactly() {
        val base = synthesizeCanonicalFace()
        val cand = synthesizeCanonicalFace(dx = 2.4, dy = -1.8, rollRad = 0.03, scale = 1.02)

        val direct = BaseplateRegistrationRefiner.solveMultiScaleSimilarity(base, cand)
        val prepared = BaseplateRegistrationRefiner.prepareBaseplateFromGray(base)
        val cached = BaseplateRegistrationRefiner.solveWithPreparedBaseplate(prepared, cand)

        assertTrue("Expected registration to be accepted", direct.accepted)
        assertEquals(direct.accepted, cached.accepted)
        assertEquals(direct.tx, cached.tx, 1e-6f)
        assertEquals(direct.ty, cached.ty, 1e-6f)
        assertEquals(direct.dScale, cached.dScale, 1e-6f)
        assertEquals(direct.dRollRad, cached.dRollRad, 1e-6f)
        assertEquals(direct.nccBefore, cached.nccBefore, 1e-6f)
        assertEquals(direct.nccAfter, cached.nccAfter, 1e-6f)
    }

    @Test
    fun preparedVisualMatcherMatchesDirectEvaluateExactly() {
        val base = synthesizeCanonicalFace()
        val cand = synthesizeCanonicalFace(dx = -1.7, dy = 2.1, rollRad = -0.025, scale = 0.985)

        val direct = BaseplateVisualMatcher.evaluateCanonicalGray(base, cand)
        val prepared = BaseplateVisualMatcher.prepareVisualBaseplateFromGray(base)
        val cached = BaseplateVisualMatcher.evaluateWithPreparedBaseplate(prepared, cand)

        assertEquals(direct.visualScore, cached.visualScore, 1e-6f)
        assertEquals(direct.edgeSimilarity, cached.edgeSimilarity, 1e-6f)
        assertEquals(direct.wobbleScore, cached.wobbleScore, 1e-6f)
        assertEquals(direct.faceNccScore, cached.faceNccScore, 1e-6f)
        assertEquals(direct.wobblePx, cached.wobblePx, 1e-6f)
        assertEquals(direct.delta.tx, cached.delta.tx, 1e-6f)
        assertEquals(direct.delta.ty, cached.delta.ty, 1e-6f)
    }

    @Test
    fun studioPrefetchOrderPrioritizesCenterWrapsAndDeduplicates() {
        assertEquals(emptyList<Int>(), computeStudioPrefetchOrder(0, 0))

        // Small project: never duplicates indices
        assertEquals(listOf(1, 2, 0), computeStudioPrefetchOrder(centerIndex = 1, totalCount = 3, ahead = 10, behind = 2))

        // Large project near wrap boundary: center -> +1 -> -1 -> +2..+4 -> -2
        val wrapped = computeStudioPrefetchOrder(centerIndex = 98, totalCount = 100, ahead = 4, behind = 2)
        assertEquals(listOf(98, 99, 97, 0, 1, 2, 96), wrapped)
    }

    @Test
    fun precompiledFilenameTimestampRegexParsesStandardNames() {
        assertNotNull(ImageUtils.parseTimestampFromFileName("PXL_20260907_001256123.jpg"))
        assertNotNull(ImageUtils.parseTimestampFromFileName("IMG_20250115_193045.jpg"))
    }
}
