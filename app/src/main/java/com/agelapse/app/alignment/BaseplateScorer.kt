package com.agelapse.app.alignment

import com.agelapse.app.model.PhotoEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp

/**
 * Ranks candidate selfies in a capture batch or same-day import batch against the project's
 * Baseplate (pose, eye openness, expression, sharpness, alignment quality, and subject match).
 */
object BaseplateScorer {

    data class ScoredCandidate(
        val entry: PhotoEntry,
        val originalIndex: Int, // 0-based order within the batch
        val score: Float        // 0.0 .. 1.0
    )

    /**
     * Scores a single candidate photo against an optional [baseplate].
     * Returns a normalized score in 0..1 where 1.0 is a razor-sharp, dead-on baseplate match.
     */
    fun scoreCandidate(candidate: PhotoEntry, baseplate: PhotoEntry?): Float {
        val align = candidate.activeAlignment ?: return 0.01f
        val face = candidate.activeFace

        val sharpness = (face?.sharpnessScore ?: 0.75f).coerceIn(0f, 1f)
        val leftOpen = (face?.leftEyeOpenProb ?: 0.9f).coerceIn(0f, 1f)
        val rightOpen = (face?.rightEyeOpenProb ?: 0.9f).coerceIn(0f, 1f)
        val minEyeOpen = minOf(leftOpen, rightOpen)
        val avgEyeOpen = (leftOpen + rightOpen) * 0.5f

        if (baseplate == null || baseplate.activeAlignment == null) {
            // No baseplate yet: pick the sharpest, most frontal, open-eyed, highest-quality face
            val frontalYaw = gaussian(abs(align.yawDeg), sigma = 14f)
            val frontalPitch = gaussian(abs(align.pitchDeg), sigma = 14f)
            val levelRoll = gaussian(abs(align.rollDeg), sigma = 18f)
            val eyeScore = if (minEyeOpen < 0.25f) minEyeOpen * 0.6f else 0.35f + 0.65f * avgEyeOpen
            return (
                0.30f * frontalYaw +
                    0.20f * frontalPitch +
                    0.10f * levelRoll +
                    0.20f * eyeScore +
                    0.12f * sharpness +
                    0.08f * align.qualityScore
                ).coerceIn(0.02f, 1f)
        }

        val baseAlign = baseplate.activeAlignment!!
        val baseFace = baseplate.activeFace

        // 1. 3D Head Pose match to baseplate (yaw + pitch + roll)
        val yawDelta = abs(align.yawDeg - baseAlign.yawDeg)
        val pitchDelta = abs(align.pitchDeg - baseAlign.pitchDeg)
        val rollDelta = abs(align.rollDeg - baseAlign.rollDeg)
        val poseScore = 0.50f * gaussian(yawDelta, sigma = 10f) +
            0.35f * gaussian(pitchDelta, sigma = 10f) +
            0.15f * gaussian(rollDelta, sigma = 18f)

        // 2. Adaptive eye-openness / blink gate relative to baseplate
        val baseEyeOpen = baseFace?.let { (it.leftEyeOpenProb + it.rightEyeOpenProb) * 0.5f } ?: 0.88f
        val blinkThreshold = (baseEyeOpen * 0.45f).coerceAtLeast(0.18f)
        val eyeScore = if (minEyeOpen < blinkThreshold) {
            // Strong blink penalty when baseplate eyes are open
            (minEyeOpen / blinkThreshold).coerceIn(0f, 1f) * 0.28f
        } else {
            val openDelta = abs(avgEyeOpen - baseEyeOpen)
            gaussian(openDelta, sigma = 0.35f)
        }

        // 3. Expression consistency (smiling match to baseplate)
        val baseSmile = baseFace?.smilingProb ?: 0.2f
        val candSmile = face?.smilingProb ?: 0.2f
        val exprScore = gaussian(abs(candSmile - baseSmile), sigma = 0.40f)

        // 4. Subject identity similarity to baseplate
        val identityScore = if (face != null && baseFace != null &&
            face.descriptor.isNotEmpty() && baseFace.descriptor.isNotEmpty()
        ) {
            ((ProcrustesAligner.cosineSimilarity(face.descriptor, baseFace.descriptor) + 1f) * 0.5f)
                .coerceIn(0f, 1f)
        } else {
            0.75f
        }

        // 5. Image sharpness + alignment fit quality
        val qualityScore = 0.60f * sharpness + 0.40f * align.qualityScore

        return (
            0.40f * poseScore +
                0.22f * eyeScore +
                0.13f * exprScore +
                0.15f * qualityScore +
                0.10f * identityScore
            ).coerceIn(0.02f, 1f)
    }

    /**
     * Picks the single highest-scoring candidate from a batch.
     */
    fun pickBest(candidates: List<PhotoEntry>, baseplate: PhotoEntry?): ScoredCandidate? {
        if (candidates.isEmpty()) return null
        return candidates.mapIndexed { idx, entry ->
            ScoredCandidate(
                entry = entry,
                originalIndex = idx,
                score = scoreCandidate(entry, baseplate)
            )
        }.maxByOrNull { it.score }
    }

    /**
     * Resolves the project calendar day for [timestampMillis] under the adjustable [dayStartHour]
     * cutoff (default 4:00 AM so late-night photos stay on the previous day).
     */
    fun projectLocalDate(
        timestampMillis: Long,
        dayStartHour: Int = 4,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): LocalDate {
        val shiftHours = dayStartHour.coerceIn(0, 11).toLong()
        return Instant.ofEpochMilli(timestampMillis)
            .atZone(zoneId)
            .minusHours(shiftHours)
            .toLocalDate()
    }

    /**
     * Groups timestamped items by project day (shifted by [dayStartHour], default 4:00 AM)
     * in chronological day order. A late-night photo at 12:12 AM counts as the previous day
     * rather than colliding with an evening photo taken later that same calendar date.
     */
    fun <T> groupByCalendarDay(
        items: List<T>,
        zoneId: ZoneId = ZoneId.systemDefault(),
        dayStartHour: Int = 4,
        timestampSelector: (T) -> Long
    ): List<Pair<LocalDate, List<T>>> {
        if (items.isEmpty()) return emptyList()
        val grouped = linkedMapOf<LocalDate, MutableList<T>>()
        val sorted = items.sortedBy(timestampSelector)
        for (item in sorted) {
            val date = projectLocalDate(timestampSelector(item), dayStartHour, zoneId)
            grouped.getOrPut(date) { mutableListOf() }.add(item)
        }
        return grouped.entries.map { it.key to it.value.toList() }
    }

    private fun gaussian(delta: Float, sigma: Float): Float {
        val ratio = delta / sigma.coerceAtLeast(1e-4f)
        return exp((-0.5f * ratio * ratio).toDouble()).toFloat()
    }
}
