package com.agelapse.app.render

import com.agelapse.app.model.BlendPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ceil
import kotlin.math.max

class VideoExporterBlendTest {

    private fun countBlendedExportFrames(
        photoCount: Int,
        photoFps: Int,
        blendStrength: Float,
        wrapLoop: Boolean = true
    ): Pair<Int, Int> {
        val outputFps = VideoExporter.resolveOutputFps(photoFps.toFloat(), blendStrength)
        val totalDurationSec = max(1.0, photoCount.toDouble() / photoFps.toDouble())
        val totalVideoFrames = max(outputFps, ceil(totalDurationSec * outputFps).toInt())
        var blendedFrames = 0
        for (vFrame in 0 until totalVideoFrames) {
            val weights = VideoExporter.computeExportFrameWeights(
                videoFrameIndex = vFrame,
                outputFps = outputFps,
                photoFps = photoFps.toFloat(),
                frameCount = photoCount,
                blendStrength = blendStrength,
                wrapLoop = wrapLoop
            )
            assertEquals(
                "Weights must sum to 1.0 on frame $vFrame",
                1.0f,
                weights.sumOf { it.second.toDouble() }.toFloat(),
                0.005f
            )
            if (weights.size >= 2 && weights[1].second >= 0.05f) {
                blendedFrames++
            }
        }
        return blendedFrames to totalVideoFrames
    }

    @Test
    fun thirtyFpsSmoothBlendProducesBlendedFramesInFinalExport() {
        val (blended, total) = countBlendedExportFrames(
            photoCount = 30,
            photoFps = 30,
            blendStrength = BlendPreset.SMOOTH.strength
        )
        assertTrue(
            "Expected visible blended frames at 30 fps Smooth, but got $blended / $total",
            blended >= total / 3
        )
    }

    @Test
    fun thirtyFpsSubtleAndSixtyFpsSmoothAlsoBlendWhileOffStaysCrisp() {
        val (subtle30, totalSubtle30) = countBlendedExportFrames(
            photoCount = 30,
            photoFps = 30,
            blendStrength = BlendPreset.SUBTLE.strength
        )
        assertTrue(
            "Expected blended frames at 30 fps Subtle, got $subtle30 / $totalSubtle30",
            subtle30 >= totalSubtle30 / 4
        )

        val (smooth60, totalSmooth60) = countBlendedExportFrames(
            photoCount = 60,
            photoFps = 60,
            blendStrength = BlendPreset.SMOOTH.strength
        )
        assertTrue(
            "Expected blended frames at 60 fps Smooth, got $smooth60 / $totalSmooth60",
            smooth60 >= totalSmooth60 / 2
        )

        val (off30, _) = countBlendedExportFrames(
            photoCount = 30,
            photoFps = 30,
            blendStrength = BlendPreset.OFF.strength
        )
        assertEquals("Blend OFF must never blend frames", 0, off30)
    }
}
