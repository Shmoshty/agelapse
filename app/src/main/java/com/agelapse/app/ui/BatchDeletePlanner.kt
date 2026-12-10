package com.agelapse.app.ui

import com.agelapse.app.model.BatchCandidateGroup

internal data class DeferredBatchDelete(
    val projectId: String,
    val previewPhotoIds: Set<String>,
    val fixedRejectedSourceUris: List<String>,
    val deferredGroupPhotoIds: Set<String>,
    val fromImport: Boolean
)

internal object BatchDeletePlanner {

    /**
     * Separates rejected source URIs into those already fixed (from day groups without a
     * close-match switcher in PhotoPreview) vs those controlled by [previewGroups].
     *
     * Any URI belonging to a close-match group in [previewGroups] is excluded from the fixed list
     * so swapping #1 -> #2 in PhotoPreview never deletes the user's chosen pick and always
     * deletes the replaced candidate.
     */
    fun extractFixedRejectedUris(
        allRejectedSourceUris: List<String>,
        previewGroups: Map<String, BatchCandidateGroup>
    ): List<String> {
        if (allRejectedSourceUris.isEmpty()) return emptyList()
        if (previewGroups.isEmpty()) return allRejectedSourceUris.distinct()
        val deferredUriSet = previewGroups.values
            .flatMap { it.allSessionSourceUris }
            .toSet()
        return allRejectedSourceUris
            .filterNot { it in deferredUriSet }
            .distinct()
    }

    /**
     * Computes the final list of rejected source URIs once PhotoPreview closes, combining:
     * - [deferred.fixedRejectedSourceUris] (fixed duds from days without close matches)
     * - for each finished close-match group in [finishedGroups], every URI in
     *   `allSessionSourceUris` except the user's final selected pick.
     */
    fun resolveFinalRejectedUris(
        deferred: DeferredBatchDelete,
        finishedGroups: Map<String, BatchCandidateGroup>
    ): List<String> {
        val result = LinkedHashSet<String>()
        result.addAll(deferred.fixedRejectedSourceUris)
        for (photoId in deferred.deferredGroupPhotoIds) {
            val group = finishedGroups[photoId] ?: continue
            val chosenUri = group.candidates.getOrNull(group.selectedRankIndex)?.sourceUri
            for (uri in group.allSessionSourceUris) {
                if (uri != chosenUri) {
                    result.add(uri)
                }
            }
        }
        return result.toList()
    }

    /**
     * Formats the post-delete summary toast so the user sees how many device files were actually
     * removed and whether any rejected shots were cloud-only or could not be resolved locally.
     */
    fun formatDeleteResultMessage(
        deletedFromDevice: Int,
        skippedUnresolvable: Int,
        fromImport: Boolean
    ): String? {
        val noun = if (fromImport) {
            if (deletedFromDevice == 1) "imported dud" else "imported duds"
        } else {
            if (deletedFromDevice == 1) "batch dud" else "batch duds"
        }
        return when {
            deletedFromDevice > 0 && skippedUnresolvable > 0 ->
                "Deleted $deletedFromDevice $noun from device · $skippedUnresolvable cloud-only in Google Photos"
            deletedFromDevice > 0 ->
                "Deleted $deletedFromDevice $noun from device"
            skippedUnresolvable > 0 -> {
                val skippedNoun = if (skippedUnresolvable == 1) "rejected shot is" else "rejected shots are"
                "$skippedUnresolvable $skippedNoun cloud-only — delete in Google Photos"
            }
            else -> null
        }
    }
}
