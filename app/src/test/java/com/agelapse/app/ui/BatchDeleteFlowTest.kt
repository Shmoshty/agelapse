package com.agelapse.app.ui

import com.agelapse.app.data.MediaDeleteResolver
import com.agelapse.app.model.AppSettings
import com.agelapse.app.model.BatchCandidateGroup
import com.agelapse.app.model.BatchRankedCandidate
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.ShootBatchCameraMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class BatchDeleteFlowTest {

    private fun dummyEntry(id: String) = PhotoEntry(
        id = id,
        fileName = "$id.jpg",
        width = 1000,
        height = 1000,
        capturedAtMillis = 1_700_000_000_000L
    )

    private fun candidate(rank: Int, shot: Int, id: String, uri: String) = BatchRankedCandidate(
        rank = rank,
        originalShotNumber = shot,
        scorePercent = 95 - rank,
        entry = dummyEntry(id),
        filePath = "/tmp/$id.jpg",
        sourceUri = uri
    )

    @Test
    fun directLocalMediaStoreUriDetectionAcceptsOnlyExternalImageRows() {
        assertTrue(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://media/external/images/media/12345"))
        assertTrue(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://media/external_primary/images/media/98765"))

        assertFalse(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://media/picker/0/com.android.providers.media.photopicker/media/12345"))
        assertFalse(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://media/external/video/media/12345"))
        assertFalse(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://com.android.providers.media.documents/document/image%3A12345"))
        assertFalse(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://com.google.android.apps.photos.contentprovider/0/1/mediakey/12345"))
        assertFalse(MediaDeleteResolver.isDirectLocalMediaStoreImageUri("content://media/external/images/media/notanumber"))
    }

    @Test
    fun localPhotoPickerParserExtractsLocalIdsAndRejectsCloudProviderIds() {
        assertEquals(
            1000012345L,
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://media/picker/0/com.android.providers.media.photopicker/media/1000012345"
            )
        )
        assertEquals(
            1000099999L,
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://media/picker_get_content/0/com.android.providers.media.photopicker/media/1000099999"
            )
        )
        assertEquals(
            42L,
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://media/picker/0/com.android.providers.media.local/media/42"
            )
        )

        // Cloud Photo Picker URIs MUST NOT be mapped blindly to a local MediaStore ID
        assertNull(
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://media/picker/0/com.google.android.apps.photos.cloudpicker/media/1000012345"
            )
        )
        assertNull(
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://com.google.android.apps.photos.contentprovider/0/1/content%3A%2F%2Fmedia%2Fexternal%2Fimages%2Fmedia%2F55/ORIGINAL/NONE/image%2Fjpeg/123"
            )
        )
        assertNull(
            MediaDeleteResolver.parseLocalPhotoPickerMediaId(
                "content://media/picker/0/com.android.providers.media.photopicker/media/0"
            )
        )
    }

    @Test
    fun chunkForDeletePromptSplitsLargeImportsSafely() {
        assertEquals(emptyList<List<Int>>(), MediaDeleteResolver.chunkForDeletePrompt(emptyList<Int>()))
        val uris = (1..250).map { "content://media/external/images/media/$it" }
        val chunks = MediaDeleteResolver.chunkForDeletePrompt(uris, chunkSize = 100)
        assertEquals(3, chunks.size)
        assertEquals(100, chunks[0].size)
        assertEquals(100, chunks[1].size)
        assertEquals(50, chunks[2].size)
        assertEquals(uris, chunks.flatten())
    }

    @Test
    fun multiDayImportPlannerPreservesFixedDayDudsAndRespectsPreviewSwap() {
        // Day 1: 4 photos, 2 close matches (#1 and #2). User swaps to #2 in PhotoPreview.
        val day1Uris = listOf("uri://d1_s1", "uri://d1_s2", "uri://d1_s3", "uri://d1_s4")
        val day1Group = BatchCandidateGroup(
            projectId = "proj1",
            savedPhotoId = "photo_day1",
            candidates = listOf(
                candidate(rank = 1, shot = 1, id = "photo_day1", uri = "uri://d1_s1"),
                candidate(rank = 2, shot = 2, id = "alt_day1_2", uri = "uri://d1_s2")
            ),
            selectedRankIndex = 0,
            allSessionSourceUris = day1Uris
        )

        // Day 2: 3 photos, 1 clear winner (d2_s1), 2 fixed duds (d2_s2, d2_s3) - no close-match group
        // Day 3: baseplate day, 1 winner (d3_s1), 1 fixed dud (d3_s2) - not in previewGroups
        val allSummaryRejected = listOf(
            "uri://d1_s2", "uri://d1_s3", "uri://d1_s4",
            "uri://d2_s2", "uri://d2_s3",
            "uri://d3_s2"
        )

        val previewGroups = mapOf("photo_day1" to day1Group)
        val fixed = BatchDeletePlanner.extractFixedRejectedUris(allSummaryRejected, previewGroups)
        assertEquals(listOf("uri://d2_s2", "uri://d2_s3", "uri://d3_s2"), fixed)

        val deferred = DeferredBatchDelete(
            projectId = "proj1",
            previewPhotoIds = setOf("photo_day1", "photo_day2"),
            fixedRejectedSourceUris = fixed,
            deferredGroupPhotoIds = setOf("photo_day1"),
            fromImport = true
        )

        // User swaps Day 1 pick from #1 (d1_s1) -> #2 (d1_s2)
        val swappedGroups = mapOf("photo_day1" to day1Group.copy(selectedRankIndex = 1))
        val finalRejected = BatchDeletePlanner.resolveFinalRejectedUris(deferred, swappedGroups)

        // d1_s2 MUST NOT be deleted; d1_s1 MUST be deleted; all fixed day duds MUST be deleted
        assertEquals(
            listOf("uri://d2_s2", "uri://d2_s3", "uri://d3_s2", "uri://d1_s1", "uri://d1_s3", "uri://d1_s4"),
            finalRejected
        )
        assertFalse("uri://d1_s2" in finalRejected)
    }

    @Test
    fun deleteResultMessagesDistinguishDeviceDeletesAndCloudOnlyPhotos() {
        assertEquals(
            "Deleted 3 batch duds from device",
            BatchDeletePlanner.formatDeleteResultMessage(deletedFromDevice = 3, skippedUnresolvable = 0, fromImport = false)
        )
        assertEquals(
            "Deleted 1 imported dud from device",
            BatchDeletePlanner.formatDeleteResultMessage(deletedFromDevice = 1, skippedUnresolvable = 0, fromImport = true)
        )
        assertEquals(
            "Deleted 2 imported duds from device · 1 cloud-only in Google Photos",
            BatchDeletePlanner.formatDeleteResultMessage(deletedFromDevice = 2, skippedUnresolvable = 1, fromImport = true)
        )
        assertEquals(
            "3 rejected shots are cloud-only — delete in Google Photos",
            BatchDeletePlanner.formatDeleteResultMessage(deletedFromDevice = 0, skippedUnresolvable = 3, fromImport = true)
        )
        assertNull(
            BatchDeletePlanner.formatDeleteResultMessage(deletedFromDevice = 0, skippedUnresolvable = 0, fromImport = false)
        )
    }

    @Test
    fun privateCameraBatchControllerLoopsUntilTargetAndCommitsOnEarlyCancel() {
        val tempRoot = Files.createTempDirectory("agelapse_priv_batch_test").toFile()
        try {
            val controller = PrivateCameraBatchController(tempRoot)

            // 1. Full 3-shot batch
            val s1 = controller.start("proj1", targetCount = 3)
            assertEquals(1, s1.shotNumber)
            assertEquals(3, s1.targetCount)
            s1.outputFile.writeBytes(byteArrayOf(1, 2, 3))

            val s2 = controller.onShotResult(saved = true) as PrivateBatchStepResult.CaptureNext
            assertEquals(2, s2.shotNumber)
            s2.outputFile.writeBytes(byteArrayOf(4, 5, 6))

            val s3 = controller.onShotResult(saved = true) as PrivateBatchStepResult.CaptureNext
            assertEquals(3, s3.shotNumber)
            s3.outputFile.writeBytes(byteArrayOf(7, 8, 9))

            val fullCommit = controller.onShotResult(saved = true) as PrivateBatchStepResult.ReadyToCommit
            assertEquals("proj1", fullCommit.projectId)
            assertEquals(3, fullCommit.files.size)
            fullCommit.batchDir.deleteRecursively()

            // 2. Early stop after 2 shots (cancel on shot 3) commits the 2 captured shots
            val e1 = controller.start("proj1", targetCount = 4)
            e1.outputFile.writeBytes(byteArrayOf(10, 11))
            val e2 = controller.onShotResult(saved = true) as PrivateBatchStepResult.CaptureNext
            e2.outputFile.writeBytes(byteArrayOf(12, 13))
            val e3 = controller.onShotResult(saved = true) as PrivateBatchStepResult.CaptureNext
            e3.outputFile.writeBytes(byteArrayOf()) // 0-byte placeholder

            val partialCommit = controller.onShotResult(saved = false) as PrivateBatchStepResult.ReadyToCommit
            assertEquals(2, partialCommit.files.size)
            assertFalse(e3.outputFile.exists())
            partialCommit.batchDir.deleteRecursively()

            // 3. Cancel on shot 1 cleans up batchDir and returns Cancelled
            val c1 = controller.start("proj1", targetCount = 4)
            val batchDir = c1.outputFile.parentFile!!
            assertTrue(batchDir.exists())
            val cancelled = controller.onShotResult(saved = false)
            assertEquals(PrivateBatchStepResult.Cancelled, cancelled)
            assertFalse(batchDir.exists())

            assertEquals(ShootBatchCameraMode.NATIVE_GALLERY, AppSettings().shootBatchCameraMode)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
