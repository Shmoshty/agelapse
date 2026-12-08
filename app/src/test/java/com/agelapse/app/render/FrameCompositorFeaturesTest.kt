package com.agelapse.app.render

import com.agelapse.app.model.LightingPreset
import com.agelapse.app.model.LightingStats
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
}
