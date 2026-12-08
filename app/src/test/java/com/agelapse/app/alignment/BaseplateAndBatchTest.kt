package com.agelapse.app.alignment

import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.render.FrameCompositor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

class BaseplateAndBatchTest {

    private fun makePhoto(
        id: String,
        millis: Long,
        yaw: Float = 0f,
        pitch: Float = 0f,
        roll: Float = 0f,
        eyeOpen: Float = 0.95f,
        smiling: Float = 0.2f,
        sharpness: Float = 0.85f
    ): PhotoEntry {
        val align = FaceAlignment(
            leftEyeX = 440f,
            leftEyeY = 450f,
            rightEyeX = 560f,
            rightEyeY = 450f,
            eyeCenterX = 500f,
            eyeCenterY = 450f,
            effectiveEyeDist = 120f,
            rollDeg = roll,
            yawDeg = yaw,
            pitchDeg = pitch,
            used3DMesh = true,
            qualityScore = 0.9f
        )
        val face = DetectedFace(
            index = 0,
            box = FaceBox(350f, 300f, 650f, 650f),
            alignment = align,
            descriptor = floatArrayOf(0.8f, 0.5f, 0.2f),
            leftEyeOpenProb = eyeOpen,
            rightEyeOpenProb = eyeOpen,
            smilingProb = smiling,
            sharpnessScore = sharpness
        )
        return PhotoEntry(
            id = id,
            fileName = "$id.jpg",
            width = 1000,
            height = 1000,
            capturedAtMillis = millis,
            faces = listOf(face),
            selectedFaceIndex = 0
        )
    }

    @Test
    fun baseplateScorerPicksClosestPoseOpenEyesAndSharpShot() {
        val baseplate = makePhoto("base", 1000L, yaw = 2f, pitch = -1f, eyeOpen = 0.95f, smiling = 0.15f)
        val blinking = makePhoto("blink", 2000L, yaw = 2f, pitch = -1f, eyeOpen = 0.05f, sharpness = 0.95f)
        val turnedHead = makePhoto("turned", 2001L, yaw = 24f, pitch = 8f, eyeOpen = 0.95f, sharpness = 0.95f)
        val blurry = makePhoto("blur", 2002L, yaw = 2f, pitch = -1f, eyeOpen = 0.95f, sharpness = 0.08f)
        val greatMatch = makePhoto("best", 2003L, yaw = 3f, pitch = -1f, eyeOpen = 0.92f, smiling = 0.18f, sharpness = 0.90f)

        val picked = BaseplateScorer.pickBest(
            candidates = listOf(blinking, turnedHead, blurry, greatMatch),
            baseplate = baseplate
        )
        assertNotNull(picked)
        assertEquals("best", picked!!.entry.id)
        assertEquals(3, picked.originalIndex)
    }

    @Test
    fun smartDayGroupingSeparatesYesterdayAndTenFromTodayIntoTwoBatches() {
        val zone = ZoneOffset.UTC
        val yesterday = LocalDateTime.of(2026, 12, 4, 18, 0).toInstant(zone).toEpochMilli()
        val todayBase = LocalDateTime.of(2026, 12, 5, 10, 0).toInstant(zone).toEpochMilli()

        val items = buildList {
            add(makePhoto("y1", yesterday))
            for (i in 1..10) {
                add(makePhoto("t$i", todayBase + i * 60_000L))
            }
        }

        val groups = BaseplateScorer.groupByCalendarDay(items, zone) { it.capturedAtMillis }
        assertEquals(2, groups.size)
        assertEquals(1, groups[0].second.size)
        assertEquals("y1", groups[0].second.first().id)
        assertEquals(10, groups[1].second.size)
    }

    @Test
    fun fourAmDayCutoffKeepsLateNightSelfieSeparateFromNextEvening() {
        val zone = ZoneOffset.UTC
        // Late-night Sep 6 selfie taken at 12:12 AM on Sep 7, plus Sep 7 evening selfie at 10:00 PM
        val lateNight = LocalDateTime.of(2026, 9, 7, 0, 12).toInstant(zone).toEpochMilli()
        val nextEvening = LocalDateTime.of(2026, 9, 7, 22, 0).toInstant(zone).toEpochMilli()

        val items = listOf(makePhoto("night", lateNight), makePhoto("evening", nextEvening))

        // Midnight cutoff merges them into 1 day
        val midnightGroups = BaseplateScorer.groupByCalendarDay(items, zone, dayStartHour = 0) { it.capturedAtMillis }
        assertEquals(1, midnightGroups.size)

        // 4:00 AM cutoff keeps them on 2 distinct project days!
        val fourAmGroups = BaseplateScorer.groupByCalendarDay(items, zone, dayStartHour = 4) { it.capturedAtMillis }
        assertEquals(2, fourAmGroups.size)
        assertEquals("night", fourAmGroups[0].second.first().id)
        assertEquals("evening", fourAmGroups[1].second.first().id)
    }

    @Test
    fun filenameTimestampFallbackParsesPixelAndCaptureNames() {
        assertNotNull(ImageUtils.parseTimestampFromFileName("PXL_20260907_001256123.jpg"))
        assertNotNull(ImageUtils.parseTimestampFromFileName("capture-20260907T001256-113.jpg"))
        assertNotNull(ImageUtils.parseTimestampFromFileName("IMG_20260907_221500.jpg"))
    }

    @Test
    fun batchAdvisorRecommendsFromTrackRecord80thPercentile() {
        assertEquals(BatchAdvisor.STARTING_RECOMMENDATION, BatchAdvisor.recommendBatchSize(emptyList()))
        assertEquals(BatchAdvisor.STARTING_RECOMMENDATION, BatchAdvisor.recommendBatchSize(listOf(2, 3)))

        // With 5 batches where winners were shots [2, 3, 2, 6, 3], sorted = [2, 2, 3, 3, 6], 80th pct = index 3 = 3
        val history = listOf(2, 3, 2, 6, 3)
        assertEquals(3, BatchAdvisor.recommendBatchSize(history))

        // If user typically needs up to shot 7 to nail their baseplate, advisor recommends 7
        val harder = listOf(4, 6, 7, 5, 8)
        assertEquals(7, BatchAdvisor.recommendBatchSize(harder))
    }

    @Test
    fun renderTransformAppliesHorizontalAndVerticalOffsets() {
        val align = FaceAlignment.fromTwoEyes(440f, 450f, 560f, 450f)
        val t = ProcrustesAligner.computeRenderTransform(
            alignment = align,
            outputWidth = 1000,
            outputHeight = 1000,
            faceSizeFraction = 0.26f,
            eyeVerticalAnchor = 0.43f,
            srcWidth = 1000,
            srcHeight = 1000,
            autoFillFrame = false,
            offsetXFraction = 0.10f,
            offsetYFraction = -0.05f
        )
        assertEquals(600f, t.targetX, 0.5f)
        assertEquals(380f, t.targetY, 0.5f)
    }

    @Test
    fun registrationRefinerRecoversShiftScaleRollUnderLightingChange() {
        val size = 192
        val px = size * 0.5
        val py = size * 0.43

        // Synthetic textured face signal (eyes, eyebrows, nose bridge)
        fun sampleFace(x: Double, y: Double): Double {
            val lEye = -110.0 * exp(-(((x - (px - 25.0)) / 7.5).let { it * it } + ((y - py) / 4.5).let { it * it }))
            val rEye = -110.0 * exp(-(((x - (px + 25.0)) / 7.5).let { it * it } + ((y - py) / 4.5).let { it * it }))
            val lPupil = -90.0 * exp(-(((x - (px - 25.0)) / 2.5).let { it * it } + ((y - py) / 2.5).let { it * it }))
            val rPupil = -90.0 * exp(-(((x - (px + 25.0)) / 2.5).let { it * it } + ((y - py) / 2.5).let { it * it }))
            val lBrow = -55.0 * exp(-(((x - (px - 25.0)) / 12.0).let { it * it } + ((y - (py - 11.0)) / 2.5).let { it * it }))
            val rBrow = -55.0 * exp(-(((x - (px + 25.0)) / 12.0).let { it * it } + ((y - (py - 11.0)) / 2.5).let { it * it }))
            val nose = 45.0 * exp(-(((x - px) / 5.0).let { it * it } + ((y - (py + 22.0)) / 14.0).let { it * it }))
            return (160.0 + lEye + rEye + lPupil + rPupil + lBrow + rBrow + nose).coerceIn(10.0, 245.0)
        }

        val trueTx = 3.2
        val trueTy = -2.7
        val trueDs = 0.045
        val trueTh = Math.toRadians(2.4)
        val s = 1.0 + trueDs
        val c = cos(trueTh)
        val sn = sin(trueTh)

        val base = FloatArray(size * size)
        val cand = FloatArray(size * size)
        for (y in 0 until size) {
            for (x in 0 until size) {
                base[y * size + x] = sampleFace(x.toDouble(), y.toDouble()).toFloat()
                // Inverse warp so cand(W(x; trueParams)) == base(x) (with 35% darker lighting!)
                val dx = x - px - trueTx
                val dy = y - py - trueTy
                val bx = px + (c * dx + sn * dy) / s
                val by = py + (-sn * dx + c * dy) / s
                cand[y * size + x] = (sampleFace(bx, by) * 0.68 + 14.0).toFloat()
            }
        }

        val delta = BaseplateRegistrationRefiner.solveMultiScaleSimilarity(base, cand, size)
        assertTrue("Expected accepted refinement, ncc=${delta.nccBefore} -> ${delta.nccAfter}", delta.accepted)
        assertEquals(trueTx.toFloat(), delta.tx, 0.35f)
        assertEquals(trueTy.toFloat(), delta.ty, 0.35f)
        assertEquals(trueDs.toFloat(), delta.dScale, 0.01f)
        assertEquals(trueTh.toFloat(), delta.dRollRad, 0.012f)
    }

    @Test
    fun blendWeightsWrapSeamlesslyAndSupportStrongMultiFrameBlending() {
        // Seamless loop wrap from frame 9 back into frame 0 at 100% Liquid blend
        val wrap = FrameCompositor.computeBlendWeights(
            exactPos = 9.75f,
            frameCount = 10,
            blendStrength = 1.0f,
            wrapLoop = true
        )
        assertEquals(2, wrap.size)
        assertTrue(wrap.any { it.first == 9 } && wrap.any { it.first == 0 })
        assertEquals(1.0f, wrap.sumOf { it.second.toDouble() }.toFloat(), 0.005f)

        // Strong 150% Dreamy blend spans 3+ frames smoothly around the wrap seam
        val dreamy = FrameCompositor.computeBlendWeights(
            exactPos = 9.5f,
            frameCount = 10,
            blendStrength = 1.5f,
            wrapLoop = true
        )
        assertTrue("Expected multi-frame blend (>=3 layers), got ${dreamy.size}", dreamy.size >= 3)
        assertTrue(dreamy.any { it.first == 0 })
        assertEquals(1.0f, dreamy.sumOf { it.second.toDouble() }.toFloat(), 0.005f)
    }

    @Test
    fun defaultProjectShowsNewestFirstInGridWhileTimelapsePlaysChronologically() {
        val p1 = makePhoto("day1", 1_000L)
        val p2 = makePhoto("day2", 2_000L)
        val p3 = makePhoto("day3", 3_000L)
        val project = com.agelapse.app.model.Project(
            name = "Test",
            photos = listOf(p2, p1, p3)
        )

        assertEquals(com.agelapse.app.model.SortOrder.REVERSE_CHRONOLOGICAL, project.sortOrder)
        // Main grid order has newest frames at the top
        assertEquals(listOf("day3", "day2", "day1"), project.orderedPhotos.map { it.id })
        // Timelapse active sequence always flows chronologically (oldest -> newest)
        assertEquals(listOf("day1", "day2", "day3"), project.activePhotos.map { it.id })
        // Auto-selected baseplate stays anchored to earliest photo
        assertEquals("day1", project.activeBaseplate?.id)
    }

    @Test
    fun modularStampsStackIndependentlyAndHonorAdjustableDayCutoff() {
        val zone = ZoneOffset.UTC
        val locale = java.util.Locale.US
        // Day 1: Sep 5 at 10:00 PM
        val day1Evening = LocalDateTime.of(2026, 9, 5, 22, 0).toInstant(zone).toEpochMilli()
        // Late-night Sep 6 selfie taken at 12:15 AM on Sep 7 (before 4 AM cutoff -> still Sep 6 / Day 2!)
        val day2LateNight = LocalDateTime.of(2026, 9, 7, 0, 15).toInstant(zone).toEpochMilli()
        // Morning Sep 6 at 9:00 AM (only 11 hours after Day 1 evening, but past 4 AM cutoff -> Day 2!)
        val day2Morning = LocalDateTime.of(2026, 9, 6, 9, 0).toInstant(zone).toEpochMilli()

        val none = com.agelapse.app.model.RenderConfig(showDayCounterStamp = false, showDateStamp = false)
        val dayOnly = com.agelapse.app.model.RenderConfig(showDayCounterStamp = true, showDateStamp = false)
        val dateOnly = com.agelapse.app.model.RenderConfig(showDayCounterStamp = false, showDateStamp = true)
        val stacked = com.agelapse.app.model.RenderConfig(showDayCounterStamp = true, showDateStamp = true)

        assertEquals(emptyList<String>(), FrameCompositor.formatStamps(none, day2LateNight, day1Evening, 4, zone, locale))
        assertEquals(listOf("Day 2"), FrameCompositor.formatStamps(dayOnly, day2LateNight, day1Evening, 4, zone, locale))
        assertEquals(listOf("Sep 6, 2026"), FrameCompositor.formatStamps(dateOnly, day2LateNight, day1Evening, 4, zone, locale))
        assertEquals(listOf("Day 2", "Sep 6, 2026"), FrameCompositor.formatStamps(stacked, day2LateNight, day1Evening, 4, zone, locale))

        // Same 12:15 AM Sep 7 photo with 12 AM cutoff moves to Day 3 / Sep 7
        assertEquals(listOf("Day 3", "Sep 7, 2026"), FrameCompositor.formatStamps(stacked, day2LateNight, day1Evening, 0, zone, locale))

        // 11-hour overnight gap past 4 AM cutoff correctly advances from Day 1 to Day 2
        assertEquals(listOf("Day 2", "Sep 6, 2026"), FrameCompositor.formatStamps(stacked, day2Morning, day1Evening, 4, zone, locale))
    }
}
