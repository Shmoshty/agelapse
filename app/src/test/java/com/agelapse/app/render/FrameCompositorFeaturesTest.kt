package com.agelapse.app.render

import com.agelapse.app.alignment.HybridFaceAnalyzer
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.LightingPreset
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.model.TrackerCardLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale

class FrameCompositorFeaturesTest {

    @Test
    fun matchLightingSpectrumScalesMonotonicallyFromOffToFull() {
        val ref = FrameCompositor.LightingReference(
            targetLuma = 0.54f,
            targetR = 0.56f,
            targetG = 0.53f,
            targetB = 0.50f
        )
        val dimWarmPhoto = LightingStats(
            meanLuma = 0.30f,
            meanR = 0.36f,
            meanG = 0.30f,
            meanB = 0.24f
        )

        assertNull(FrameCompositor.computeLightingGains(dimWarmPhoto, ref, LightingPreset.OFF.strength))

        val subtle = FrameCompositor.computeLightingGains(dimWarmPhoto, ref, LightingPreset.SUBTLE.strength)
        val balanced = FrameCompositor.computeLightingGains(dimWarmPhoto, ref, LightingPreset.BALANCED.strength)
        val strong = FrameCompositor.computeLightingGains(dimWarmPhoto, ref, LightingPreset.STRONG.strength)
        val full = FrameCompositor.computeLightingGains(dimWarmPhoto, ref, LightingPreset.FULL.strength)

        assertNotNull(subtle)
        assertNotNull(balanced)
        assertNotNull(strong)
        assertNotNull(full)

        // Green channel tracks overall exposure lift smoothly across every preset
        assertTrue(subtle!![1] > 1.0f)
        assertTrue(balanced!![1] > subtle[1])
        assertTrue(strong!![1] > balanced[1])
        assertTrue(full!![1] > strong[1])

        // Blue channel is boosted more than red to neutralize the warm cast
        assertTrue(full[2] > full[0])

        // Default config uses Balanced (0.60) and matchLighting reflects strength > 0
        assertEquals(LightingPreset.BALANCED.strength, RenderConfig().lightingStrength, 0.0001f)
        assertTrue(RenderConfig().matchLighting)
        assertFalse(RenderConfig(lightingStrength = 0f).matchLighting)
    }

    @Test
    fun trackerCardsFormatAllEightMetricsAndElapsedDurationCleanly() {
        val zone = ZoneOffset.UTC
        val locale = Locale.US
        val start = LocalDateTime.of(2026, 1, 10, 9, 30).toInstant(zone).toEpochMilli()
        val current = LocalDateTime.of(2026, 3, 25, 20, 15).toInstant(zone).toEpochMilli()

        val allOn = RenderConfig(
            showDayCounterStamp = true,
            showWeekCounterStamp = true,
            showMonthCounterStamp = true,
            showElapsedStamp = true,
            showDateStamp = true,
            showTimeStamp = true,
            showPhotoCounterStamp = true,
            showProgressStamp = true,
            trackerCardLayout = TrackerCardLayout.MERGED
        )

        val stamps = FrameCompositor.formatStamps(
            config = allOn,
            photoMillis = current,
            firstPhotoMillis = start,
            dayStartHour = 4,
            zoneId = zone,
            locale = locale,
            photoIndex = 11,
            totalPhotos = 30
        )

        assertEquals(
            listOf(
                "Day 75",
                "Week 11",
                "Month 3",
                "2m 15d",
                "Mar 25, 2026",
                "8:15 PM",
                "Photo 12/30",
                "40%"
            ),
            stamps
        )

        assertEquals("0d", FrameCompositor.formatElapsedDuration(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 10)))
        assertEquals("5d", FrameCompositor.formatElapsedDuration(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 15)))
        assertEquals("2w 3d", FrameCompositor.formatElapsedDuration(LocalDate.of(2026, 1, 10), LocalDate.of(2026, 1, 27)))
        assertEquals("1y 2m", FrameCompositor.formatElapsedDuration(LocalDate.of(2026, 1, 10), LocalDate.of(2027, 3, 18)))
    }

    @Test
    fun mergedTrackerCardStaysSingleContinuousRowWhenFittingAndWrapsWhenWide() {
        // 3 compact items fit in a single continuous horizontal card row
        val singleRow = FrameCompositor.computeMergedStampRows(
            itemWidths = listOf(110f, 180f, 75f),
            maxContentWidth = 600f,
            itemGap = 28f
        )
        assertEquals(listOf(listOf(0, 1, 2)), singleRow)

        // 5 items on a narrow portrait width wrap cleanly into 2 rows inside one continuous card
        val wrappedRows = FrameCompositor.computeMergedStampRows(
            itemWidths = listOf(120f, 130f, 190f, 140f, 80f),
            maxContentWidth = 360f,
            itemGap = 24f
        )
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4)), wrappedRows)
    }

    @Test
    fun skinMaskLightingSamplingIgnoresEyesMouthAndTransparentEdgesAndMeasuresSpread() {
        val size = HybridFaceAnalyzer.LIGHTING_PATCH_SIZE
        val eyeFraction = HybridFaceAnalyzer.LIGHTING_EYE_FRACTION
        val eyeY = HybridFaceAnalyzer.LIGHTING_EYE_Y

        fun argb(a: Int, r: Int, g: Int, b: Int): Int =
            ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

        val pixels = IntArray(size * size) { argb(0, 0, 0, 0) }
        for (y in 0 until size) {
            val v = (y + 0.5f) / size
            val dy = (v - eyeY) / eyeFraction
            for (x in 0 until size) {
                val u = (x + 0.5f) / size
                val dx = (u - 0.5f) / eyeFraction
                pixels[y * size + x] = when {
                    // Paint extreme black eyes/brows and neon magenta mouth outside skin mask
                    dy in -0.18f..0.16f && (dx in -0.75f..-0.22f || dx in 0.22f..0.75f) -> argb(255, 5, 5, 5)
                    dy in 0.75f..1.25f && dx in -0.55f..0.55f -> argb(255, 250, 10, 250)
                    // Paint graded warm skin inside the skin mask (left brighter than right to create real spread)
                    HybridFaceAnalyzer.isSkinSamplePoint(dx, dy) -> {
                        val grad = ((dx + 0.6f) / 1.2f).coerceIn(0f, 1f)
                        val r = (145 + grad * 55).toInt()
                        val g = (110 + grad * 45).toInt()
                        val b = (85 + grad * 35).toInt()
                        argb(255, r, g, b)
                    }
                    // Transparent out-of-bounds background everywhere else
                    else -> argb(0, 128, 128, 128)
                }
            }
        }

        val stats = HybridFaceAnalyzer.sampleFaceLightingFromPixels(pixels, size, eyeFraction, eyeY)
        assertTrue(stats.sampledV2)
        // Warm skin midtone (R ~ 172/255 = 0.67, G ~ 132/255 = 0.52, B ~ 102/255 = 0.40) unaffected by black eyes or magenta mouth
        assertEquals(0.675f, stats.meanR, 0.03f)
        assertEquals(0.518f, stats.meanG, 0.03f)
        assertEquals(0.400f, stats.meanB, 0.03f)
        assertTrue("Expected measurable contrast spread from skin gradient, got ${stats.lumaSpread}", stats.lumaSpread > 0.08f)
        // Luma matches Rec.709 of interquartile R, G, B
        val expectedLuma = 0.2126f * stats.meanR + 0.7152f * stats.meanG + 0.0722f * stats.meanB
        assertEquals(expectedLuma, stats.meanLuma, 0.002f)
    }

    @Test
    fun contrastMatrixPivotsAroundMidtoneAndProtectsHighlightsAndLegacyStats() {
        // Legacy stats (lumaSpread = 0) keep zero offset for exact backward compatibility
        val legacyRef = FrameCompositor.LightingReference(0.54f, 0.56f, 0.53f, 0.50f, targetSpread = 0f)
        val legacyFrame = LightingStats(0.35f, 0.38f, 0.35f, 0.30f, lumaSpread = 0f, sampledV2 = false)
        val legacyTx = FrameCompositor.computeLightingTransform(legacyFrame, legacyRef, 1f)
        assertNotNull(legacyTx)
        assertEquals(0f, legacyTx!!.offset, 0.0001f)

        val target = FrameCompositor.LightingReference(0.52f, 0.58f, 0.50f, 0.44f, targetSpread = 0.16f)

        // Harsh high-contrast dim photo: positive offset lifts shadows and trims scale so highlights clip less
        val harshDim = LightingStats(0.32f, 0.36f, 0.31f, 0.27f, lumaSpread = 0.30f, sampledV2 = true)
        val harshTx = FrameCompositor.computeLightingTransform(harshDim, target, 1f)!!
        assertTrue("Expected positive shadow-lift offset, got ${harshTx.offset}", harshTx.offset > 0.02f)
        val harshMidG = harshTx.gScale * harshDim.meanG + harshTx.offset
        assertTrue("Midtone should still lift toward target (got $harshMidG)", harshMidG > 0.44f)
        val harshHighlight = harshTx.gScale * 0.80f + harshTx.offset
        assertTrue("Reduced scale should protect bright highlights (got $harshHighlight)", harshHighlight < 1.10f)

        // Flat hazy bright photo: negative offset deepens blacks while landing midtone near target
        val flatBright = LightingStats(0.66f, 0.72f, 0.64f, 0.58f, lumaSpread = 0.07f, sampledV2 = true)
        val flatTx = FrameCompositor.computeLightingTransform(flatBright, target, 1f)!!
        assertTrue("Expected negative haze-cutting offset, got ${flatTx.offset}", flatTx.offset < -0.02f)
        val flatMidG = flatTx.gScale * flatBright.meanG + flatTx.offset
        assertEquals(0.50f, flatMidG, 0.04f)
    }

    @Test
    fun perPhotoLightingReferencesUseLocalMedianWithoutLoopWrappingOrOutlierPull() {
        fun photo(id: String, luma: Float, spread: Float = 0.16f): PhotoEntry {
            val align = FaceAlignment.fromTwoEyes(100f, 100f, 200f, 100f, isManual = false)
            val face = DetectedFace(
                index = 0,
                box = FaceBox(50f, 50f, 250f, 250f),
                alignment = align,
                lighting = LightingStats(luma, luma + 0.04f, luma, luma - 0.04f, spread, sampledV2 = true)
            )
            return PhotoEntry(
                id = id,
                fileName = "$id.jpg",
                width = 400,
                height = 400,
                capturedAtMillis = 1_000L,
                faces = listOf(face),
                selectedFaceIndex = 0
            )
        }

        // 10 bright summer photos (0.64) followed by 10 dim winter photos (0.36), with 1 dark outlier in summer
        val photos = (0 until 20).map { i ->
            val luma = when {
                i == 4 -> 0.16f // single dark outlier in summer
                i < 10 -> 0.64f
                else -> 0.36f
            }
            photo("p$i", luma)
        }

        val refs = FrameCompositor.computePerPhotoLightingReferences(photos, windowRadius = 4, localWeight = 0.55f)
        // Plain timeline edges (no circular wrapping): p0 only looks at summer, p19 only looks at winter
        assertTrue(refs["p0"]!!.targetLuma > refs["p19"]!!.targetLuma + 0.10f)
        // Single dark outlier at p4 does not pull its summer neighbor p3 down
        assertEquals(refs["p0"]!!.targetLuma, refs["p3"]!!.targetLuma, 0.001f)
        // Excluding one photo (p4) leaves neighbor p3 target unchanged
        val withoutOutlier = FrameCompositor.computePerPhotoLightingReferences(
            photos.filterNot { it.id == "p4" },
            windowRadius = 4,
            localWeight = 0.55f
        )
        assertEquals(refs["p3"]!!.targetLuma, withoutOutlier["p3"]!!.targetLuma, 0.005f)
    }

    @Test
    fun manualAlignmentUsesManualLightingWhenPresent() {
        val align = FaceAlignment.fromTwoEyes(100f, 100f, 200f, 100f, isManual = true)
        val sampledManual = LightingStats(0.42f, 0.48f, 0.41f, 0.35f, lumaSpread = 0.15f, sampledV2 = true)
        val manualOnlyPhoto = PhotoEntry(
            id = "m1",
            fileName = "m1.jpg",
            width = 400,
            height = 400,
            capturedAtMillis = 1_000L,
            faces = emptyList(),
            selectedFaceIndex = -1,
            manualAlignment = align,
            manualLighting = sampledManual
        )
        assertEquals(sampledManual, manualOnlyPhoto.activeLighting)

        val clearedManual = manualOnlyPhoto.copy(manualAlignment = null)
        assertEquals(LightingStats(), clearedManual.activeLighting)
    }
}
