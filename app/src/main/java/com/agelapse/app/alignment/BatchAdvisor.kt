package com.agelapse.app.alignment

import kotlin.math.ceil

/**
 * Recommends how many selfies to take in a batch based on the user's recent track record.
 *
 * Records the 1-based shot index of the winning selfie from each completed multi-shot batch
 * (up to the last 20 batches) and recommends the smallest batch size that captures the winning
 * selfie 4 out of 5 times (80th percentile).
 */
object BatchAdvisor {
    private const val HISTORY_LIMIT = 20
    const val STARTING_RECOMMENDATION = 4
    private const val MIN_RECOMMENDATION = 2
    private const val MAX_RECOMMENDATION = 20

    fun recommendBatchSize(winHistory: List<Int>): Int {
        val valid = winHistory.filter { it > 0 }
        if (valid.size < 3) return STARTING_RECOMMENDATION
        val sorted = valid.sorted()
        val idx = (ceil(sorted.size * 0.80).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx].coerceIn(MIN_RECOMMENDATION, MAX_RECOMMENDATION)
    }

    fun recordWin(winHistory: List<Int>, winningShotNumber: Int): List<Int> {
        if (winningShotNumber <= 0) return winHistory
        val updated = winHistory + winningShotNumber
        return if (updated.size > HISTORY_LIMIT) updated.takeLast(HISTORY_LIMIT) else updated
    }

    fun summaryLabel(winHistory: List<Int>): String {
        val rec = recommendBatchSize(winHistory)
        val count = winHistory.count { it > 0 }
        return if (count < 3) {
            "Recommended: $rec shots (learning your track record)"
        } else {
            "Recommended: $rec shots (based on $count batches)"
        }
    }
}
