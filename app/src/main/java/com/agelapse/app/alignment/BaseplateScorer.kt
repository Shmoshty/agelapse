package com.agelapse.app.alignment

import com.agelapse.app.model.FaceMetrics
import com.agelapse.app.model.PhotoEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.exp

/**
 * Pure rigid bony-structure batch selector against the project's Baseplate.
 *
 * Ranks candidate selfies strictly on rigid cranial/midface landmark structure:
 *  - 62% Eye-corner-anchored rigid bony landmark drift (eye corners, bony eye sockets,
 *    glabella, nasal bridge, nose tip, nostrils, upper cheekbones)
 *  - 32% Pure 3D rigid bony yaw, pitch, and nose-depth perspective
 *  -  6% Inner-face contrast-normalized sharpness & alignment fit tiebreaker
 *
 * Minimal safety floor only: penalizes fully closed eyes (dead blink) and severe blur.
 * Gives 0% weight to facial expression (eyelid openness, gaze, eyebrows, mouth, smile),
 * lower-face shape (chin/jaw), 2D head roll, lighting, background, body, and descriptors.
 */
object BaseplateScorer {

    private const val CLOSE_MATCH_ABSOLUTE_WINDOW = 0.06f
    private const val CLOSE_MATCH_RELATIVE_FLOOR = 0.90f
    private const val CLOSE_MATCH_MIN_QUALITY = 0.45f
    private const val CLOSE_MATCH_SAFETY_CAP = 20

    data class ScoredCandidate(
        val entry: PhotoEntry,
        val originalIndex: Int, // 0-based order within the batch
        val score: Float        // 0.0 .. 1.0
    )

    fun scoreCandidate(
        candidate: PhotoEntry,
        baseplate: PhotoEntry?,
        visualMatchScore: Float? = null
    ): Float {
        val align = candidate.activeAlignment ?: return 0.01f
        val face = candidate.activeFace
        val candMetrics = face?.metrics

        val sharpness = (candMetrics?.faceSharpness ?: face?.sharpnessScore ?: 0.75f).coerceIn(0f, 1f)
        val leftOpen = (face?.leftEyeOpenProb ?: 0.9f).coerceIn(0f, 1f)
        val rightOpen = (face?.rightEyeOpenProb ?: 0.9f).coerceIn(0f, 1f)
        val minEyeOpen = minOf(leftOpen, rightOpen)

        // Minimal safety floor: severe blur only
        val blurGate = if (sharpness < 0.22f) {
            0.60f + 0.40f * (sharpness / 0.22f).coerceIn(0f, 1f)
        } else {
            1f
        }

        if (baseplate == null || baseplate.activeAlignment == null) {
            return scoreWithoutBaseplate(
                alignYawDeg = align.yawDeg,
                alignPitchDeg = align.pitchDeg,
                alignQuality = align.qualityScore.coerceIn(0f, 1f),
                minEyeOpen = minEyeOpen,
                sharpness = sharpness,
                blurGate = blurGate,
                metrics = candMetrics
            )
        }

        val baseAlign = baseplate.activeAlignment!!
        val baseFace = baseplate.activeFace
        val baseMetrics = baseFace?.metrics
        val bothMesh = candMetrics?.has3DMesh == true &&
            baseMetrics?.has3DMesh == true &&
            candMetrics.bonyLandmarks.size >= FaceMetricsExtractor.BONY_FLOAT_COUNT &&
            baseMetrics.bonyLandmarks.size >= FaceMetricsExtractor.BONY_FLOAT_COUNT

        // Minimal safety floor: dead-shut blink ONLY (no eyelid-openness or squint matching)
        val baseAvgOpen = baseFace?.let { (it.leftEyeOpenProb + it.rightEyeOpenProb) * 0.5f } ?: 0.88f
        val probDeadBlink = if (baseAvgOpen > 0.35f && minEyeOpen < 0.12f) {
            (minEyeOpen / 0.12f).coerceIn(0f, 1f)
        } else {
            1f
        }
        val earDeadBlink = if (bothMesh && baseAvgOpen > 0.35f) {
            val candMinEar = minOf(candMetrics!!.leftEyeAspectRatio, candMetrics.rightEyeAspectRatio)
            if (candMinEar < 0.07f) (candMinEar / 0.07f).coerceIn(0f, 1f) else 1f
        } else {
            1f
        }
        val blinkRatio = minOf(probDeadBlink, earDeadBlink)
        val deadBlinkGate = if (blinkRatio < 1f) 0.45f + 0.55f * blinkRatio else 1f

        val yawDeltaEuler = abs(align.yawDeg - baseAlign.yawDeg)
        val pitchDeltaEuler = abs(align.pitchDeg - baseAlign.pitchDeg)
        val focusTiebreaker = 0.65f * sharpness + 0.35f * align.qualityScore.coerceIn(0f, 1f)

        val structureScore = if (bothMesh) {
            val cm = candMetrics!!
            val bm = baseMetrics!!

            // 1. Eye-corner-anchored rigid bony landmark drift (eye corners, eye sockets, nose, cheekbones)
            val driftRms = FaceMetricsExtractor.weightedBonyDrift(cm.bonyLandmarks, bm.bonyLandmarks)
            val bonyLandmarkScore = gaussian(driftRms, sigma = 0.048f)

            // 2. Pure 3D rigid bony pose & perspective (yaw, pitch, nose-depth)
            val yawAngleMatch =
                0.85f * gaussian(abs(cm.meshYawDeg - bm.meshYawDeg), sigma = 6.5f) +
                    0.15f * gaussian(yawDeltaEuler, sigma = 8.5f)
            val pitchAngleMatch =
                0.85f * gaussian(abs(cm.meshPitchDeg - bm.meshPitchDeg), sigma = 6.5f) +
                    0.15f * gaussian(pitchDeltaEuler, sigma = 8.5f)
            val depthMatch = gaussian(abs(cm.noseDepthRatio - bm.noseDepthRatio), sigma = 0.08f)
            val pose3DScore = 0.45f * yawAngleMatch + 0.35f * pitchAngleMatch + 0.20f * depthMatch

            0.62f * bonyLandmarkScore + 0.32f * pose3DScore + 0.06f * focusTiebreaker
        } else {
            // Legacy / Stage-1 fallback: pure 3D yaw + pitch + focus tiebreaker (0% roll, expression, lighting)
            val poseScore = 0.55f * gaussian(yawDeltaEuler, sigma = 8.0f) +
                0.45f * gaussian(pitchDeltaEuler, sigma = 8.0f)
            0.90f * poseScore + 0.10f * focusTiebreaker
        }

        val finalBase = if (visualMatchScore != null && visualMatchScore.isFinite()) {
            val v = visualMatchScore.coerceIn(0f, 1f)
            0.78f * v + 0.18f * structureScore + 0.04f * focusTiebreaker
        } else {
            structureScore
        }

        return (finalBase * deadBlinkGate * blurGate).coerceIn(0.02f, 1f)
    }

    private fun scoreWithoutBaseplate(
        alignYawDeg: Float,
        alignPitchDeg: Float,
        alignQuality: Float,
        minEyeOpen: Float,
        sharpness: Float,
        blurGate: Float,
        metrics: FaceMetrics?
    ): Float {
        val hasMesh = metrics?.has3DMesh == true &&
            metrics.bonyLandmarks.size >= FaceMetricsExtractor.BONY_FLOAT_COUNT

        val probDeadBlink = if (minEyeOpen < 0.12f) (minEyeOpen / 0.12f).coerceIn(0f, 1f) else 1f
        val earDeadBlink = if (hasMesh) {
            val minEar = minOf(metrics!!.leftEyeAspectRatio, metrics.rightEyeAspectRatio)
            if (minEar < 0.07f) (minEar / 0.07f).coerceIn(0f, 1f) else 1f
        } else {
            1f
        }
        val blinkRatio = minOf(probDeadBlink, earDeadBlink)
        val deadBlinkGate = if (blinkRatio < 1f) 0.45f + 0.55f * blinkRatio else 1f

        val focusTiebreaker = 0.65f * sharpness + 0.35f * alignQuality

        val structureScore = if (hasMesh) {
            val m = metrics!!
            val symError = FaceMetricsExtractor.frontalBonyAsymmetry(m.bonyLandmarks)
            val symmetryScore = gaussian(symError, sigma = 0.052f)
            val pose3DScore =
                0.45f * gaussian(abs(m.meshYawDeg), sigma = 8.0f) +
                    0.35f * gaussian(abs(m.meshPitchDeg), sigma = 8.5f) +
                    0.10f * gaussian(abs(alignYawDeg), sigma = 10.0f) +
                    0.10f * gaussian(abs(alignPitchDeg), sigma = 10.0f)
            0.55f * symmetryScore + 0.37f * pose3DScore + 0.08f * focusTiebreaker
        } else {
            val poseScore = 0.55f * gaussian(abs(alignYawDeg), sigma = 10.0f) +
                0.45f * gaussian(abs(alignPitchDeg), sigma = 10.0f)
            0.90f * poseScore + 0.10f * focusTiebreaker
        }

        return (structureScore * deadBlinkGate * blurGate).coerceIn(0.02f, 1f)
    }

    /**
     * Ranks all candidates in descending order of combined visual + structural match score.
     */
    fun rankCandidates(
        candidates: List<PhotoEntry>,
        baseplate: PhotoEntry?,
        visualMatchScores: List<Float?>? = null
    ): List<ScoredCandidate> {
        if (candidates.isEmpty()) return emptyList()
        return candidates.mapIndexed { idx, entry ->
            val vScore = visualMatchScores?.getOrNull(idx)
            ScoredCandidate(
                entry = entry,
                originalIndex = idx,
                score = scoreCandidate(entry, baseplate, vScore)
            )
        }.sortedByDescending { it.score }
    }

    /**
     * Returns only the close matches in descending ranked order (never a fixed top-N count).
     * Always includes #1; includes subsequent candidates only if they are genuinely close to #1
     * in match score and pass a basic quality floor.
     */
    fun selectCloseMatches(
        candidates: List<PhotoEntry>,
        baseplate: PhotoEntry?,
        visualMatchScores: List<Float?>? = null
    ): List<ScoredCandidate> {
        val ranked = rankCandidates(candidates, baseplate, visualMatchScores)
        if (ranked.size <= 1) return ranked

        val best = ranked.first()
        val threshold = maxOf(
            best.score - CLOSE_MATCH_ABSOLUTE_WINDOW,
            best.score * CLOSE_MATCH_RELATIVE_FLOOR
        )
        val qualityFloor = if (best.score >= 0.50f) CLOSE_MATCH_MIN_QUALITY else 0.02f

        val close = ArrayList<ScoredCandidate>()
        close.add(best)
        for (i in 1 until ranked.size) {
            if (close.size >= CLOSE_MATCH_SAFETY_CAP) break
            val cand = ranked[i]
            if (cand.entry.activeAlignment == null) continue
            if (cand.score >= threshold && cand.score >= qualityFloor) {
                close.add(cand)
            } else {
                break // sorted descending, so all remaining candidates are strictly lower
            }
        }
        return close
    }

    fun pickBest(
        candidates: List<PhotoEntry>,
        baseplate: PhotoEntry?,
        visualMatchScores: List<Float?>? = null
    ): ScoredCandidate? =
        rankCandidates(candidates, baseplate, visualMatchScores).firstOrNull()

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
