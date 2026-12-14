package com.agelapse.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.agelapse.app.alignment.BaseplateRegistrationRefiner
import com.agelapse.app.alignment.BaseplateScorer
import com.agelapse.app.alignment.BaseplateVisualMatcher
import com.agelapse.app.alignment.BatchAdvisor
import com.agelapse.app.alignment.FaceMetricsExtractor
import com.agelapse.app.alignment.HybridFaceAnalyzer
import com.agelapse.app.alignment.ProcrustesAligner
import com.agelapse.app.model.AppSettings
import com.agelapse.app.model.AspectRatioPreset
import com.agelapse.app.model.BatchCandidateGroup
import com.agelapse.app.model.BatchImportSummary
import com.agelapse.app.model.BatchRankedCandidate
import com.agelapse.app.model.BlendPreset
import com.agelapse.app.model.CameraAspectRatio
import com.agelapse.app.model.CameraBatchResult
import com.agelapse.app.model.CameraFlashMode
import com.agelapse.app.model.DateStampStyle
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.ExportedVideo
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.FaceMetrics
import com.agelapse.app.model.LightingPreset
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Project
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.model.ShootBatchCameraMode
import com.agelapse.app.model.SortOrder
import com.agelapse.app.model.ThemeMode
import com.agelapse.app.model.TrackerCardLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

class AgelapseRepository(
    private val context: Context,
    val faceAnalyzer: HybridFaceAnalyzer = HybridFaceAnalyzer()
) {
    private val storeMutex = Mutex()
    private val projectsRoot = File(context.filesDir, "projects").apply { mkdirs() }
    val exportsDir = File(context.filesDir, "exports").apply { mkdirs() }
    val backupsDir = File(context.filesDir, "backups").apply { mkdirs() }
    private val trashDir = File(context.filesDir, "trash").apply { mkdirs() }
    private val stateFile = File(context.filesDir, "agelapse_state_v2.json")

    data class DeletedPhotosSnapshot(
        val projectId: String,
        val photos: List<PhotoEntry>,
        val previousBaseplatePhotoId: String?,
        val trashTokenDir: File
    )

    data class DeletedProjectSnapshot(
        val project: Project,
        val previousIndex: Int,
        val previousActiveProjectId: String?,
        val autoCreatedFallbackId: String?,
        val trashTokenDir: File
    )

    data class DeletedVideoSnapshot(
        val video: ExportedVideo,
        val previousIndex: Int,
        val trashTokenDir: File
    )

    data class BaseplateSnapshot(
        val projectId: String,
        val previousBaseplatePhotoId: String?,
        val previousStandaloneBaseplate: PhotoEntry?,
        val previousPhotos: List<PhotoEntry>,
        val replacedStandaloneTrashFile: File?
    )

    private val _projects = MutableStateFlow<List<Project>>(emptyList())
    val projects: StateFlow<List<Project>> = _projects.asStateFlow()

    private val _exports = MutableStateFlow<List<ExportedVideo>>(emptyList())
    val exports: StateFlow<List<ExportedVideo>> = _exports.asStateFlow()

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _activeProjectId = MutableStateFlow<String?>(null)
    val activeProjectId: StateFlow<String?> = _activeProjectId.asStateFlow()

    suspend fun initialize() = withContext(Dispatchers.IO) {
        purgeStaleTrash()
        storeMutex.withLock {
            val migrated = loadStateLocked()
            if (_projects.value.isEmpty()) {
                val defaultProject = Project(name = "My Agelapse")
                _projects.value = listOf(defaultProject)
                _activeProjectId.value = defaultProject.id
                saveStateLocked()
            } else {
                if (_activeProjectId.value == null || _projects.value.none { it.id == _activeProjectId.value }) {
                    _activeProjectId.value = _projects.value.first().id
                }
                if (migrated) {
                    saveStateLocked()
                }
            }
        }
    }

    private fun purgeStaleTrash() {
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        trashDir.listFiles()?.forEach { entry ->
            if (entry.lastModified() < cutoff) {
                runCatching { entry.deleteRecursively() }
            }
        }
        val altsCutoff = System.currentTimeMillis() - 2L * 60L * 60L * 1000L
        File(context.cacheDir, "batch_alts").listFiles()?.forEach { entry ->
            if (entry.lastModified() < altsCutoff) {
                runCatching { entry.deleteRecursively() }
            }
        }
        File(context.cacheDir, "private_batch").listFiles()?.forEach { entry ->
            if (entry.lastModified() < altsCutoff) {
                runCatching { entry.deleteRecursively() }
            }
        }
    }

    private fun moveFileSafe(src: File, dst: File): Boolean {
        if (!src.exists()) return false
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.deleteRecursively()
        if (src.renameTo(dst)) return true
        return runCatching {
            if (src.isDirectory) {
                src.copyRecursively(dst, overwrite = true)
                src.deleteRecursively()
            } else {
                src.copyTo(dst, overwrite = true)
                src.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun photoFile(projectId: String, fileName: String): File =
        File(File(projectsRoot, "$projectId/photos"), fileName)

    fun exportVideoFile(fileName: String): File = File(exportsDir, fileName)

    fun exportThumbFile(fileName: String): File = File(exportsDir, fileName)

    suspend fun selectProject(projectId: String) {
        storeMutex.withLock {
            if (_projects.value.any { it.id == projectId }) {
                _activeProjectId.value = projectId
                saveStateLocked()
            }
        }
    }

    suspend fun createProject(name: String): Project = withContext(Dispatchers.IO) {
        val clean = name.trim().ifEmpty { "New Project" }
        val project = Project(name = clean)
        storeMutex.withLock {
            _projects.value = _projects.value + project
            _activeProjectId.value = project.id
            saveStateLocked()
        }
        project
    }

    suspend fun renameProject(projectId: String, newName: String) = withContext(Dispatchers.IO) {
        val clean = newName.trim()
        if (clean.isEmpty()) return@withContext
        updateProjectLocked(projectId) { it.copy(name = clean) }
    }

    suspend fun deleteProject(projectId: String): DeletedProjectSnapshot? = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val idx = _projects.value.indexOfFirst { it.id == projectId }
            if (idx < 0) return@withContext null
            val target = _projects.value[idx]
            val prevActive = _activeProjectId.value
            val tokenDir = File(trashDir, "proj_${UUID.randomUUID().toString().take(10)}").apply { mkdirs() }
            val srcDir = File(projectsRoot, projectId)
            if (srcDir.exists()) {
                moveFileSafe(srcDir, File(tokenDir, projectId))
            }
            ImageUtils.evictCachePrefix(projectId)

            val remaining = _projects.value.filterNot { it.id == projectId }
            var fallbackId: String? = null
            if (remaining.isEmpty()) {
                val fresh = Project(name = "My Agelapse")
                fallbackId = fresh.id
                _projects.value = listOf(fresh)
                _activeProjectId.value = fresh.id
            } else {
                _projects.value = remaining
                if (_activeProjectId.value == projectId) {
                    _activeProjectId.value = remaining.first().id
                }
            }
            saveStateLocked()
            DeletedProjectSnapshot(
                project = target,
                previousIndex = idx,
                previousActiveProjectId = prevActive,
                autoCreatedFallbackId = fallbackId,
                trashTokenDir = tokenDir
            )
        }
    }

    suspend fun restoreDeletedProject(snapshot: DeletedProjectSnapshot): Boolean = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            if (_projects.value.any { it.id == snapshot.project.id }) return@withContext false
            val trashedDir = File(snapshot.trashTokenDir, snapshot.project.id)
            if (trashedDir.exists()) {
                moveFileSafe(trashedDir, File(projectsRoot, snapshot.project.id))
            }
            runCatching { snapshot.trashTokenDir.deleteRecursively() }

            val base = _projects.value.toMutableList()
            // Remove the auto-created empty fallback project if it's still empty
            snapshot.autoCreatedFallbackId?.let { fbId ->
                val fb = base.find { it.id == fbId }
                if (fb != null && fb.photos.isEmpty() && fb.standaloneBaseplate == null) {
                    base.removeAll { it.id == fbId }
                    runCatching { File(projectsRoot, fbId).deleteRecursively() }
                }
            }
            val insertIdx = snapshot.previousIndex.coerceIn(0, base.size)
            base.add(insertIdx, snapshot.project)
            _projects.value = base
            _activeProjectId.value = snapshot.project.id
            saveStateLocked()
            true
        }
    }

    suspend fun updateSortOrder(projectId: String, sortOrder: SortOrder) = withContext(Dispatchers.IO) {
        updateProjectLocked(projectId) { it.copy(sortOrder = sortOrder) }
    }

    suspend fun updateRenderConfig(projectId: String, config: RenderConfig) = withContext(Dispatchers.IO) {
        updateProjectLocked(projectId) { it.copy(renderConfig = config) }
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            _settings.value = transform(_settings.value)
            saveStateLocked()
        }
    }

    suspend fun setBaseplatePhoto(projectId: String, photoId: String): BaseplateSnapshot? = withContext(Dispatchers.IO) {
        val before = _projects.value.find { it.id == projectId } ?: return@withContext null
        var trashedStandalone: File? = null
        before.standaloneBaseplate?.let { sb ->
            val f = photoFile(projectId, sb.fileName)
            if (f.exists()) {
                val dest = File(File(trashDir, "bp_${UUID.randomUUID().toString().take(10)}"), sb.fileName)
                if (moveFileSafe(f, dest)) trashedStandalone = dest
            }
        }
        val snapshot = BaseplateSnapshot(
            projectId = projectId,
            previousBaseplatePhotoId = before.baseplatePhotoId,
            previousStandaloneBaseplate = before.standaloneBaseplate,
            previousPhotos = before.photos,
            replacedStandaloneTrashFile = trashedStandalone
        )
        updateProjectLocked(projectId) { p ->
            p.copy(baseplatePhotoId = photoId, standaloneBaseplate = null)
        }
        refineAllAgainstActiveBaseplate(projectId)
        snapshot
    }

    suspend fun importStandaloneBaseplate(projectId: String, uri: Uri): Pair<PhotoEntry?, BaseplateSnapshot?> = withContext(Dispatchers.IO) {
        val before = _projects.value.find { it.id == projectId } ?: return@withContext (null to null)
        val entryId = "baseplate_${UUID.randomUUID().toString().take(8)}"
        val fileName = "$entryId.jpg"
        val dest = photoFile(projectId, fileName)
        val imported = ImageUtils.importUriToJpeg(
            contentResolver = context.contentResolver,
            uri = uri,
            destFile = dest,
            analysisMaxLongEdge = 1400
        ) ?: return@withContext (null to null)
        val refs = before.activeBaseplate?.activeFace?.descriptor
            ?.takeIf { it.isNotEmpty() }?.let { listOf(it) } ?: emptyList()

        val entry = analyzeAndBuildEntry(
            entryId = entryId,
            fileName = fileName,
            file = dest,
            width = imported.width,
            height = imported.height,
            capturedAt = imported.capturedAtMillis,
            referenceDescriptors = refs,
            preloadedBitmap = imported.analysisBitmap
        )
        if (entry.activeAlignment == null) {
            dest.delete()
            return@withContext (null to null)
        }

        var trashedStandalone: File? = null
        before.standaloneBaseplate?.let { old ->
            val oldFile = photoFile(projectId, old.fileName)
            if (oldFile.exists()) {
                val trashFile = File(File(trashDir, "bp_${UUID.randomUUID().toString().take(10)}"), old.fileName)
                if (moveFileSafe(oldFile, trashFile)) trashedStandalone = trashFile
            }
        }
        val snapshot = BaseplateSnapshot(
            projectId = projectId,
            previousBaseplatePhotoId = before.baseplatePhotoId,
            previousStandaloneBaseplate = before.standaloneBaseplate,
            previousPhotos = before.photos,
            replacedStandaloneTrashFile = trashedStandalone
        )

        updateProjectLocked(projectId) { p ->
            p.copy(standaloneBaseplate = entry, baseplatePhotoId = null)
        }
        refineAllAgainstActiveBaseplate(projectId)
        entry to snapshot
    }

    suspend fun clearStandaloneBaseplate(projectId: String): BaseplateSnapshot? = withContext(Dispatchers.IO) {
        val before = _projects.value.find { it.id == projectId } ?: return@withContext null
        var trashedStandalone: File? = null
        before.standaloneBaseplate?.let { old ->
            val oldFile = photoFile(projectId, old.fileName)
            if (oldFile.exists()) {
                val trashFile = File(File(trashDir, "bp_${UUID.randomUUID().toString().take(10)}"), old.fileName)
                if (moveFileSafe(oldFile, trashFile)) trashedStandalone = trashFile
            }
        }
        val snapshot = BaseplateSnapshot(
            projectId = projectId,
            previousBaseplatePhotoId = before.baseplatePhotoId,
            previousStandaloneBaseplate = before.standaloneBaseplate,
            previousPhotos = before.photos,
            replacedStandaloneTrashFile = trashedStandalone
        )
        updateProjectLocked(projectId) { p ->
            val fallbackId = p.chronologicalPhotos.firstOrNull { !it.excluded && it.activeAlignment != null }?.id
            p.copy(standaloneBaseplate = null, baseplatePhotoId = fallbackId)
        }
        refineAllAgainstActiveBaseplate(projectId)
        snapshot
    }

    suspend fun restoreBaseplate(snapshot: BaseplateSnapshot): Boolean = withContext(Dispatchers.IO) {
        val current = _projects.value.find { it.id == snapshot.projectId } ?: return@withContext false
        // Clean up any standalone file that replaced the old one
        current.standaloneBaseplate?.let { curSb ->
            if (curSb.fileName != snapshot.previousStandaloneBaseplate?.fileName) {
                runCatching { photoFile(snapshot.projectId, curSb.fileName).delete() }
            }
        }
        // Restore trashed standalone file if there was one
        val prevSb = snapshot.previousStandaloneBaseplate
        val trashFile = snapshot.replacedStandaloneTrashFile
        if (prevSb != null && trashFile != null && trashFile.exists()) {
            moveFileSafe(trashFile, photoFile(snapshot.projectId, prevSb.fileName))
            runCatching { trashFile.parentFile?.deleteRecursively() }
        }
        val prevById = snapshot.previousPhotos.associateBy { it.id }
        updateProjectLocked(snapshot.projectId) { p ->
            val restoredPhotos = p.photos.map { cur -> prevById[cur.id] ?: cur }
            p.copy(
                photos = restoredPhotos,
                baseplatePhotoId = snapshot.previousBaseplatePhotoId,
                standaloneBaseplate = prevSb
            )
        }
        ImageUtils.evictCachePrefix(snapshot.projectId)
        true
    }

    /**
     * Smart batch import:
     * - Groups imported photos by local calendar date when smartDailyImportBatching is enabled.
     * - For each day group: if 1 photo, keeps it; if multiple photos, ranks against the project's
     *   Baseplate, keeps ONLY the best matching photo for that day, and deletes the rest.
     * - Never overwrites earlier photos already saved on the same day (each import/batch appends).
     */
    suspend fun importPhotos(
        projectId: String,
        uris: List<Uri>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): BatchImportSummary = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext BatchImportSummary(0, 0, 0, 0, 0)

        val stageDir = File(context.cacheDir, "import_stage_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
        val currentSettings = _settings.value
        val smartBatching = currentSettings.smartDailyImportBatching
        val dayStartHour = currentSettings.dayStartHour
        val total = uris.size

        data class StagedCandidate(
            val tempFile: File,
            val entry: PhotoEntry,
            val hasReliableDate: Boolean,
            val sourceUri: Uri
        )

        try {
            val projectSnapshot = _projects.value.find { it.id == projectId }
            var currentBaseplate: PhotoEntry? = projectSnapshot?.activeBaseplate
            val existingRefs = mutableListOf<FloatArray>().apply {
                currentBaseplate?.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
                projectSnapshot?.photos?.forEach { p ->
                    p.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }

            // Stage & analyze all incoming photos, tracking decode failures explicitly
            val staged = ArrayList<StagedCandidate>(uris.size)
            var failedCount = 0
            for ((index, uri) in uris.withIndex()) {
                onProgress(index, total)
                val entryId = UUID.randomUUID().toString()
                val tempFile = File(stageDir, "$entryId.jpg")
                val imported = runCatching {
                    ImageUtils.importUriToJpeg(
                        contentResolver = context.contentResolver,
                        uri = uri,
                        destFile = tempFile,
                        analysisMaxLongEdge = 1400
                    )
                }.getOrNull()
                if (imported != null) {
                    val entry = analyzeAndBuildEntry(
                        entryId = entryId,
                        fileName = "$entryId.jpg",
                        file = tempFile,
                        width = imported.width,
                        height = imported.height,
                        capturedAt = imported.capturedAtMillis,
                        referenceDescriptors = existingRefs,
                        preloadedBitmap = imported.analysisBitmap
                    )
                    entry.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { existingRefs.add(it) }
                    staged.add(StagedCandidate(tempFile, entry, imported.hasReliableDate, uri))
                } else {
                    failedCount++
                    tempFile.delete()
                }
            }

            if (staged.isEmpty()) {
                onProgress(total, total)
                return@withContext BatchImportSummary(
                    addedCount = 0,
                    totalInputCount = total,
                    dayGroupCount = 0,
                    mergedCount = 0,
                    failedCount = failedCount
                )
            }

            val winners = mutableListOf<StagedCandidate>()
            val winnerCloseMatchesByPhotoId = mutableMapOf<String, Pair<List<StagedCandidate>, List<BaseplateScorer.ScoredCandidate>>>()
            val preRefinedById = mutableMapOf<String, PhotoEntry>()
            val rejectedUris = mutableListOf<String>()
            var mergedCount = 0
            var undatedKeptCount = 0
            val dayGroupsCount: Int

            var scoringBaseplateBmp: Bitmap? = currentBaseplate?.takeIf { it.activeAlignment != null }?.let { bp ->
                ImageUtils.decodeSampledBitmap(photoFile(projectId, bp.fileName), 1200)
            }
            var preparedScoringVisual: BaseplateVisualMatcher.PreparedVisualBaseplate? =
                if (currentBaseplate != null && scoringBaseplateBmp != null) {
                    prepareVisualBaseplateFor(currentBaseplate!!, scoringBaseplateBmp!!)
                } else null
            try {
                if (smartBatching && staged.size > 1) {
                    val dated = staged.filter { it.hasReliableDate }
                    val undated = staged.filterNot { it.hasReliableDate }

                    val dayGroups = BaseplateScorer.groupByCalendarDay(
                        items = dated,
                        dayStartHour = dayStartHour
                    ) { it.entry.capturedAtMillis }
                    dayGroupsCount = dayGroups.size

                    if (dayGroups.any { it.second.size > 1 }) {
                        currentBaseplate = ensureBaseplateFaceMetrics(projectId, currentBaseplate)
                    }

                    for ((_, group) in dayGroups) {
                        if (group.size == 1) {
                            val only = group.first()
                            winners.add(only)
                            if (currentBaseplate == null && only.entry.activeAlignment != null) {
                                currentBaseplate = only.entry
                                scoringBaseplateBmp?.recycle()
                                scoringBaseplateBmp = ImageUtils.decodeSampledBitmap(only.tempFile, 1200)
                                preparedScoringVisual = scoringBaseplateBmp?.let {
                                    prepareVisualBaseplateFor(only.entry, it)
                                }
                            }
                        } else {
                            val preparedBp = preparedScoringVisual
                            val visualScores: List<Float?>? = if (preparedBp != null) {
                                val scoredPairs = matchAndRefineBatchInParallel(
                                    items = group,
                                    entryOf = { it.entry },
                                    fileOf = { it.tempFile },
                                    preparedVisual = preparedBp
                                )
                                group.forEachIndexed { idx, cand ->
                                    preRefinedById[cand.entry.id] = scoredPairs[idx].first
                                }
                                scoredPairs.map { it.second }
                            } else null

                            val closeMatches = BaseplateScorer.selectCloseMatches(
                                candidates = group.map { preRefinedById[it.entry.id] ?: it.entry },
                                baseplate = currentBaseplate,
                                visualMatchScores = visualScores
                            )
                            val scored = closeMatches.firstOrNull()
                            val winIdx = scored?.originalIndex ?: 0
                            val winner = group[winIdx]
                            winners.add(winner)
                            if (closeMatches.size > 1) {
                                winnerCloseMatchesByPhotoId[winner.entry.id] = group to closeMatches
                            }
                            group.forEachIndexed { i, cand ->
                                if (i != winIdx) rejectedUris.add(cand.sourceUri.toString())
                            }
                            mergedCount += (group.size - 1)
                            if (currentBaseplate == null && winner.entry.activeAlignment != null) {
                                currentBaseplate = winner.entry
                                scoringBaseplateBmp?.recycle()
                                scoringBaseplateBmp = ImageUtils.decodeSampledBitmap(winner.tempFile, 1200)
                                preparedScoringVisual = scoringBaseplateBmp?.let {
                                    prepareVisualBaseplateFor(winner.entry, it)
                                }
                            }
                            val shotNum = winIdx + 1
                            updateSettings { s ->
                                s.copy(batchWinHistory = BatchAdvisor.recordWin(s.batchWinHistory, shotNum))
                            }
                        }
                    }

                    // Undated photos are never collapsed into "today" — keep each one separately
                    for (u in undated) {
                        winners.add(u)
                        undatedKeptCount++
                        if (currentBaseplate == null && u.entry.activeAlignment != null) {
                            currentBaseplate = u.entry
                            scoringBaseplateBmp?.recycle()
                            scoringBaseplateBmp = ImageUtils.decodeSampledBitmap(u.tempFile, 1200)
                            preparedScoringVisual = scoringBaseplateBmp?.let {
                                prepareVisualBaseplateFor(u.entry, it)
                            }
                        }
                    }
                } else {
                    dayGroupsCount = staged.size
                    winners.addAll(staged)
                }
            } finally {
                scoringBaseplateBmp?.recycle()
            }

            // Persist ONLY winners into permanent project storage, refining each sub-pixel to Baseplate
            val existingBaseplate = projectSnapshot?.activeBaseplate
            var baseplateEntry: PhotoEntry? = existingBaseplate
            var baseplateBmp: Bitmap? = existingBaseplate?.let { bp ->
                ImageUtils.decodeSampledBitmap(photoFile(projectId, bp.fileName), 1200)
            }
            var preparedWinnerRefiner: BaseplateRegistrationRefiner.PreparedBaseplate? =
                if (existingBaseplate != null && existingBaseplate.id == currentBaseplate?.id && preparedScoringVisual != null) {
                    preparedScoringVisual!!.preparedRefiner
                } else if (baseplateEntry != null && baseplateBmp != null) {
                    prepareRefinerBaseplateFor(baseplateEntry!!, baseplateBmp!!)
                } else null

            val savedEntries = mutableListOf<PhotoEntry>()
            val candidateGroups = mutableListOf<BatchCandidateGroup>()
            try {
                for (win in winners) {
                    val dest = photoFile(projectId, win.entry.fileName)
                    dest.parentFile?.mkdirs()
                    win.tempFile.copyTo(dest, overwrite = true)

                    val refinedEntry = preRefinedById[win.entry.id] ?: if (baseplateEntry != null && preparedWinnerRefiner != null &&
                        win.entry.id != baseplateEntry!!.id
                    ) {
                        refineEntryWithPreparedBaseplate(win.entry, dest, preparedWinnerRefiner!!)
                    } else {
                        win.entry
                    }
                    if (baseplateEntry == null && refinedEntry.activeAlignment != null) {
                        baseplateEntry = refinedEntry
                        baseplateBmp = ImageUtils.decodeSampledBitmap(dest, 1200)
                        preparedWinnerRefiner = baseplateBmp?.let { prepareRefinerBaseplateFor(refinedEntry, it) }
                    }
                    savedEntries.add(refinedEntry)

                    val closeInfo = winnerCloseMatchesByPhotoId[win.entry.id]
                    if (closeInfo != null) {
                        val (dayGroup, closeMatches) = closeInfo
                        stageCloseMatchGroup(
                            projectId = projectId,
                            savedWinner = refinedEntry,
                            winnerFile = dest,
                            closeMatches = closeMatches,
                            itemFile = { idx -> dayGroup[idx].tempFile },
                            itemEntry = { idx -> preRefinedById[dayGroup[idx].entry.id] ?: dayGroup[idx].entry },
                            itemSourceUri = { idx -> dayGroup[idx].sourceUri.toString() },
                            allSessionSourceUris = dayGroup.map { it.sourceUri.toString() },
                            baseplate = baseplateEntry,
                            baseplateBmp = baseplateBmp,
                            alreadyRefined = preRefinedById.isNotEmpty()
                        )?.let { candidateGroups.add(it) }
                    }
                }
            } finally {
                baseplateBmp?.recycle()
            }

            updateProjectLocked(projectId) { p ->
                val newPhotos = p.photos + savedEntries
                val baseId = if (p.standaloneBaseplate == null && p.baseplatePhotoId == null) {
                    savedEntries.firstOrNull { it.activeAlignment != null }?.id
                } else {
                    p.baseplatePhotoId
                }
                p.copy(photos = newPhotos, baseplatePhotoId = baseId)
            }

            onProgress(total, total)
            BatchImportSummary(
                addedCount = savedEntries.size,
                totalInputCount = total,
                dayGroupCount = dayGroupsCount,
                mergedCount = mergedCount,
                failedCount = failedCount,
                undatedKeptCount = undatedKeptCount,
                addedPhotoIds = savedEntries.map { it.id },
                rejectedSourceUris = rejectedUris,
                candidateGroups = candidateGroups
            )
        } finally {
            stageDir.deleteRecursively()
        }
    }

    suspend fun markMediaStoreIdsSeen(projectId: String, mediaIds: Collection<Long>) = withContext(Dispatchers.IO) {
        if (mediaIds.isEmpty()) return@withContext
        updateProjectLocked(projectId) { p ->
            val merged = (p.seenMediaStoreIds + mediaIds).sorted().takeLast(600).toSet()
            p.copy(seenMediaStoreIds = merged)
        }
    }

    /**
     * Evaluates photos just shot in the phone's native camera app against the active Baseplate,
     * saves ONLY the best-matching shot into the project, marks all session MediaStore IDs seen,
     * and returns the rejected camera-roll URIs so the UI can offer 1-tap Move to Trash.
     */
    suspend fun commitExternalCameraSession(
        projectId: String,
        sessionPhotos: List<CameraRollPhoto>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): CameraBatchResult = withContext(Dispatchers.IO) {
        if (sessionPhotos.isEmpty()) {
            return@withContext CameraBatchResult(null, 0, 0, 0, 0)
        }
        val stageDir = File(context.cacheDir, "ext_cam_${UUID.randomUUID()}").apply { mkdirs() }
        val projectSnapshot = _projects.value.find { it.id == projectId }
        val baseplate = projectSnapshot?.activeBaseplate
        val refs = mutableListOf<FloatArray>().apply {
            baseplate?.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }

        data class AnalyzedExternalShot(
            val tempFile: File,
            val entry: PhotoEntry,
            val source: CameraRollPhoto
        )

        val analyzed = ArrayList<AnalyzedExternalShot>(sessionPhotos.size)
        try {
            sessionPhotos.forEachIndexed { idx, camPhoto ->
                onProgress(idx, sessionPhotos.size)
                val entryId = UUID.randomUUID().toString()
                val tempFile = File(stageDir, "$entryId.jpg")
                val imported = runCatching {
                    ImageUtils.importUriToJpeg(
                        contentResolver = context.contentResolver,
                        uri = camPhoto.uri,
                        destFile = tempFile,
                        analysisMaxLongEdge = 1400
                    )
                }.getOrNull()
                if (imported != null) {
                    val effectiveTime = if (imported.hasReliableDate) imported.capturedAtMillis else camPhoto.takenMillis
                    val entry = analyzeAndBuildEntry(
                        entryId = entryId,
                        fileName = "$entryId.jpg",
                        file = tempFile,
                        width = imported.width,
                        height = imported.height,
                        capturedAt = effectiveTime,
                        referenceDescriptors = refs,
                        preloadedBitmap = imported.analysisBitmap
                    )
                    analyzed.add(AnalyzedExternalShot(tempFile, entry, camPhoto))
                } else {
                    tempFile.delete()
                }
            }
            onProgress(sessionPhotos.size, sessionPhotos.size)

            markMediaStoreIdsSeen(projectId, sessionPhotos.map { it.mediaId })

            if (analyzed.isEmpty()) {
                return@withContext CameraBatchResult(null, 0, sessionPhotos.size, 0, sessionPhotos.size)
            }

            val scoringBaseplate = ensureBaseplateFaceMetrics(projectId, baseplate)
            val bpBmp = if (scoringBaseplate != null && scoringBaseplate.activeAlignment != null) {
                ImageUtils.decodeSampledBitmap(photoFile(projectId, scoringBaseplate.fileName), 1200)
            } else null

            val finalWinner: PhotoEntry
            val winnerShot: AnalyzedExternalShot
            val winningShotNumber: Int
            val scored: BaseplateScorer.ScoredCandidate
            val candidateGroup: BatchCandidateGroup?
            try {
                val refinedEntries: List<PhotoEntry>
                val visualScores: List<Float?>?
                val preparedVisual = if (scoringBaseplate != null && bpBmp != null) {
                    prepareVisualBaseplateFor(scoringBaseplate, bpBmp)
                } else null
                if (preparedVisual != null) {
                    val pairs = matchAndRefineBatchInParallel(
                        items = analyzed,
                        entryOf = { it.entry },
                        fileOf = { it.tempFile },
                        preparedVisual = preparedVisual
                    )
                    refinedEntries = pairs.map { it.first }
                    visualScores = pairs.map { it.second }
                } else {
                    refinedEntries = analyzed.map { it.entry }
                    visualScores = null
                }

                val closeMatches = BaseplateScorer.selectCloseMatches(refinedEntries, scoringBaseplate, visualScores)
                scored = closeMatches.first()
                winnerShot = analyzed[scored.originalIndex]
                winningShotNumber = scored.originalIndex + 1
                finalWinner = refinedEntries[scored.originalIndex]

                val dest = photoFile(projectId, finalWinner.fileName)
                dest.parentFile?.mkdirs()
                winnerShot.tempFile.copyTo(dest, overwrite = true)

                candidateGroup = stageCloseMatchGroup(
                    projectId = projectId,
                    savedWinner = finalWinner,
                    winnerFile = dest,
                    closeMatches = closeMatches,
                    itemFile = { idx -> analyzed[idx].tempFile },
                    itemEntry = { idx -> refinedEntries[idx] },
                    itemSourceUri = { idx -> analyzed[idx].source.uri.toString() },
                    allSessionSourceUris = sessionPhotos.map { it.uri.toString() },
                    baseplate = scoringBaseplate,
                    baseplateBmp = bpBmp,
                    alreadyRefined = bpBmp != null
                )
            } finally {
                bpBmp?.recycle()
            }

            updateProjectLocked(projectId) { p ->
                val newPhotos = p.photos + finalWinner
                val baseId = if (p.standaloneBaseplate == null && p.baseplatePhotoId == null &&
                    finalWinner.activeAlignment != null
                ) {
                    finalWinner.id
                } else {
                    p.baseplatePhotoId
                }
                p.copy(photos = newPhotos, baseplatePhotoId = baseId)
            }

            if (analyzed.size >= 2) {
                updateSettings { s ->
                    s.copy(batchWinHistory = BatchAdvisor.recordWin(s.batchWinHistory, winningShotNumber))
                }
            }

            val rejectedUris = sessionPhotos
                .filter { it.mediaId != winnerShot.source.mediaId }
                .map { it.uri.toString() }

            CameraBatchResult(
                winner = finalWinner,
                winningShotNumber = winningShotNumber,
                totalShots = analyzed.size,
                matchScorePercent = (scored.score * 100f).roundToInt().coerceIn(1, 100),
                discardedCount = rejectedUris.size,
                rejectedSourceUris = rejectedUris,
                candidateGroup = candidateGroup
            )
        } finally {
            stageDir.deleteRecursively()
        }
    }

    /**
     * Scans recent unseen camera-roll photos and returns those containing a prominent face
     * matching this project's subject (skipping photos already imported or dismissed).
     */
    suspend fun scanCameraRollSelfies(projectId: String): List<CameraRollPhoto> = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext emptyList()
        if (!CameraRollScanner.hasMediaReadPermission(context)) return@withContext emptyList()

        val recent = CameraRollScanner.queryRecentCameraPhotos(context, lookbackDays = 7, limit = 36)
        if (recent.isEmpty()) return@withContext emptyList()

        val existingTimestamps = project.photos.map { it.capturedAtMillis }
        val candidates = recent.filter { photo ->
            if (photo.mediaId in project.seenMediaStoreIds) return@filter false
            // Skip photos already imported manually (within +-3 seconds of an existing timeline photo)
            existingTimestamps.none { ts -> kotlin.math.abs(ts - photo.takenMillis) <= 3_000L }
        }
        if (candidates.isEmpty()) return@withContext emptyList()

        val refDescriptors = buildList {
            project.activeBaseplate?.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
            project.chronologicalPhotos.takeLast(8).forEach { p ->
                p.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
            }
        }

        val matches = ArrayList<CameraRollPhoto>()
        for (cand in candidates) {
            val small = ImageUtils.decodeUprightSampledFromUri(context.contentResolver, cand.uri, 480)
                ?: continue
            val matched = try {
                faceAnalyzer.isLikelySubjectSelfie(small, refDescriptors)
            } finally {
                small.recycle()
            }
            if (matched) {
                matches.add(cand)
            }
        }
        matches.sortedBy { it.takenMillis }
    }

    /**
     * Evaluates a camera capture batch of 1..N temp files against the project's active Baseplate,
     * saves ONLY the single best-matching selfie as a new timeline entry (never overriding earlier
     * batches taken the same day), deletes all rejected shots, and updates recommended batch size.
     */
    suspend fun commitCameraBatch(
        projectId: String,
        tempFiles: List<File>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): CameraBatchResult = withContext(Dispatchers.IO) {
        if (tempFiles.isEmpty()) {
            return@withContext CameraBatchResult(null, 0, 0, 0, 0)
        }
        val projectSnapshot = _projects.value.find { it.id == projectId }
        val baseplate = projectSnapshot?.activeBaseplate
        val refs = mutableListOf<FloatArray>().apply {
            baseplate?.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { add(it) }
        }

        data class AnalyzedShot(
            val tempFile: File,
            val entry: PhotoEntry
        )

        val analyzed = ArrayList<AnalyzedShot>(tempFiles.size)
        try {
            tempFiles.forEachIndexed { idx, file ->
                onProgress(idx, tempFiles.size)
                if (file.exists()) {
                    val normalized = ImageUtils.normalizeFileInPlaceWithBitmap(file, analysisMaxLongEdge = 1400)
                    if (normalized != null) {
                        val entryId = UUID.randomUUID().toString()
                        val entry = analyzeAndBuildEntry(
                            entryId = entryId,
                            fileName = "$entryId.jpg",
                            file = file,
                            width = normalized.width,
                            height = normalized.height,
                            capturedAt = normalized.capturedAtMillis,
                            referenceDescriptors = refs,
                            preloadedBitmap = normalized.analysisBitmap
                        )
                        analyzed.add(AnalyzedShot(file, entry))
                    }
                }
            }
            onProgress(tempFiles.size, tempFiles.size)

            if (analyzed.isEmpty()) {
                return@withContext CameraBatchResult(null, 0, tempFiles.size, 0, tempFiles.size)
            }

            val scoringBaseplate = ensureBaseplateFaceMetrics(projectId, baseplate)
            val bpBmp = if (scoringBaseplate != null && scoringBaseplate.activeAlignment != null) {
                ImageUtils.decodeSampledBitmap(photoFile(projectId, scoringBaseplate.fileName), 1200)
            } else null

            val finalWinner: PhotoEntry
            val winningShotNumber: Int
            val scored: BaseplateScorer.ScoredCandidate
            val candidateGroup: BatchCandidateGroup?
            try {
                val refinedEntries: List<PhotoEntry>
                val visualScores: List<Float?>?
                val preparedVisual = if (scoringBaseplate != null && bpBmp != null) {
                    prepareVisualBaseplateFor(scoringBaseplate, bpBmp)
                } else null
                if (preparedVisual != null) {
                    val pairs = matchAndRefineBatchInParallel(
                        items = analyzed,
                        entryOf = { it.entry },
                        fileOf = { it.tempFile },
                        preparedVisual = preparedVisual
                    )
                    refinedEntries = pairs.map { it.first }
                    visualScores = pairs.map { it.second }
                } else {
                    refinedEntries = analyzed.map { it.entry }
                    visualScores = null
                }

                val closeMatches = BaseplateScorer.selectCloseMatches(refinedEntries, scoringBaseplate, visualScores)
                scored = closeMatches.first()
                val winnerShot = analyzed[scored.originalIndex]
                winningShotNumber = scored.originalIndex + 1
                finalWinner = refinedEntries[scored.originalIndex]

                val dest = photoFile(projectId, finalWinner.fileName)
                dest.parentFile?.mkdirs()
                winnerShot.tempFile.copyTo(dest, overwrite = true)

                candidateGroup = stageCloseMatchGroup(
                    projectId = projectId,
                    savedWinner = finalWinner,
                    winnerFile = dest,
                    closeMatches = closeMatches,
                    itemFile = { idx -> analyzed[idx].tempFile },
                    itemEntry = { idx -> refinedEntries[idx] },
                    itemSourceUri = { null },
                    allSessionSourceUris = emptyList(),
                    baseplate = scoringBaseplate,
                    baseplateBmp = bpBmp,
                    alreadyRefined = bpBmp != null
                )
            } finally {
                bpBmp?.recycle()
            }

            updateProjectLocked(projectId) { p ->
                val newPhotos = p.photos + finalWinner
                val baseId = if (p.standaloneBaseplate == null && p.baseplatePhotoId == null &&
                    finalWinner.activeAlignment != null
                ) {
                    finalWinner.id
                } else {
                    p.baseplatePhotoId
                }
                p.copy(photos = newPhotos, baseplatePhotoId = baseId)
            }

            // Record winning shot position into user's batch track record when batch has >= 2 shots
            if (analyzed.size >= 2) {
                updateSettings { s ->
                    s.copy(batchWinHistory = BatchAdvisor.recordWin(s.batchWinHistory, winningShotNumber))
                }
            }

            CameraBatchResult(
                winner = finalWinner,
                winningShotNumber = winningShotNumber,
                totalShots = analyzed.size,
                matchScorePercent = (scored.score * 100f).roundToInt().coerceIn(1, 100),
                discardedCount = (analyzed.size - 1).coerceAtLeast(0),
                candidateGroup = candidateGroup
            )
        } finally {
            // Delete EVERY temporary batch photo cleanly (winner was copied to project storage)
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }

    private suspend fun analyzeAndBuildEntry(
        entryId: String,
        fileName: String,
        file: File,
        width: Int,
        height: Int,
        capturedAt: Long,
        referenceDescriptors: List<FloatArray>,
        preloadedBitmap: Bitmap? = null
    ): PhotoEntry {
        val bmp = preloadedBitmap ?: ImageUtils.decodeSampledBitmap(file, 1400)
        val faces = if (bmp != null) {
            try {
                val scaleBackX = width.toFloat() / bmp.width.toFloat()
                val scaleBackY = height.toFloat() / bmp.height.toFloat()
                val rawFaces = faceAnalyzer.analyze(bmp)
                rawFaces.map { f -> scaleDetectedFace(f, scaleBackX, scaleBackY) }
            } finally {
                bmp.recycle()
            }
        } else {
            emptyList()
        }

        val picked = ProcrustesAligner.pickBestFaceIndex(
            candidates = faces,
            referenceDescriptors = referenceDescriptors,
            imageWidth = width,
            imageHeight = height
        )

        return PhotoEntry(
            id = entryId,
            fileName = fileName,
            width = width,
            height = height,
            capturedAtMillis = capturedAt,
            faces = faces,
            selectedFaceIndex = picked
        )
    }

    /**
     * Stages close-match alternatives (rank 1..K) into a short-lived cache directory so the user
     * can cycle through them in ranked order inside PhotoPreviewScreen and swap freely.
     */
    private fun stageCloseMatchGroup(
        projectId: String,
        savedWinner: PhotoEntry,
        winnerFile: File,
        closeMatches: List<BaseplateScorer.ScoredCandidate>,
        itemFile: (Int) -> File,
        itemEntry: (Int) -> PhotoEntry,
        itemSourceUri: (Int) -> String?,
        allSessionSourceUris: List<String>,
        baseplate: PhotoEntry?,
        baseplateBmp: Bitmap?,
        alreadyRefined: Boolean = false
    ): BatchCandidateGroup? {
        if (closeMatches.size <= 1) return null
        val altsDir = File(context.cacheDir, "batch_alts/${UUID.randomUUID()}").apply { mkdirs() }
        val rankedList = ArrayList<BatchRankedCandidate>(closeMatches.size)

        closeMatches.forEachIndexed { rankIdx, scored ->
            val rank = rankIdx + 1
            val origIdx = scored.originalIndex
            val stagedFile = File(altsDir, "rank_${rank}_${itemEntry(origIdx).fileName}")
            val sourceFile = if (rankIdx == 0) winnerFile else itemFile(origIdx)
            if (!sourceFile.exists()) return@forEachIndexed
            runCatching { sourceFile.copyTo(stagedFile, overwrite = true) }.getOrElse { return@forEachIndexed }

            val entryForRank = if (rankIdx == 0) {
                savedWinner
            } else {
                val rawEntry = itemEntry(origIdx)
                if (!alreadyRefined && baseplate != null && baseplateBmp != null && rawEntry.id != baseplate.id) {
                    refineEntryWithLoadedBaseplate(rawEntry, stagedFile, baseplate, baseplateBmp)
                } else {
                    rawEntry
                }
            }

            rankedList.add(
                BatchRankedCandidate(
                    rank = rank,
                    originalShotNumber = origIdx + 1,
                    scorePercent = (scored.score * 100f).roundToInt().coerceIn(1, 100),
                    entry = entryForRank,
                    filePath = stagedFile.absolutePath,
                    sourceUri = itemSourceUri(origIdx)
                )
            )
        }

        if (rankedList.size <= 1) {
            runCatching { altsDir.deleteRecursively() }
            return null
        }

        return BatchCandidateGroup(
            projectId = projectId,
            savedPhotoId = savedWinner.id,
            candidates = rankedList,
            selectedRankIndex = 0,
            stagingDirPath = altsDir.absolutePath,
            allSessionSourceUris = allSessionSourceUris
        )
    }

    /**
     * Replaces an already-saved batch winner in [projectId] with another close-match candidate
     * from the same batch while keeping the same PhotoEntry ID in the timeline and preview list.
     */
    suspend fun swapBatchCandidate(
        projectId: String,
        savedPhotoId: String,
        chosen: BatchRankedCandidate
    ): PhotoEntry? = withContext(Dispatchers.IO) {
        val srcFile = File(chosen.filePath)
        if (!srcFile.exists()) return@withContext null

        val project = _projects.value.find { it.id == projectId } ?: return@withContext null
        val existing = project.photos.find { it.id == savedPhotoId } ?: return@withContext null

        val destFile = photoFile(projectId, existing.fileName)
        destFile.parentFile?.mkdirs()
        srcFile.copyTo(destFile, overwrite = true)

        val updatedEntry = chosen.entry.copy(
            id = existing.id,
            fileName = existing.fileName,
            addedAtMillis = existing.addedAtMillis
        )

        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    if (photo.id == savedPhotoId) updatedEntry else photo
                }
            )
        }
        ImageUtils.evictCachePrefix("$projectId:$savedPhotoId")
        updatedEntry
    }

    fun cleanupBatchStagingDir(stagingDirPath: String?) {
        if (stagingDirPath.isNullOrBlank()) return
        runCatching { File(stagingDirPath).deleteRecursively() }
    }

    /**
     * Lazily extracts and caches rigid bony [FaceMetrics] for an existing project's baseplate
     * saved before this upgrade, preserving its exact selected face and existing alignment.
     */
    private suspend fun ensureBaseplateFaceMetrics(
        projectId: String,
        baseplate: PhotoEntry?
    ): PhotoEntry? {
        if (baseplate == null) return null
        val activeIdx = baseplate.selectedFaceIndex
        val activeFace = baseplate.faces.getOrNull(activeIdx) ?: return baseplate
        val existingMetrics = activeFace.metrics
        if (existingMetrics != null &&
            (!existingMetrics.has3DMesh || existingMetrics.bonyLandmarks.size >= FaceMetricsExtractor.BONY_FLOAT_COUNT)
        ) {
            return baseplate
        }

        val file = photoFile(projectId, baseplate.fileName)
        if (!file.exists()) return baseplate
        val bmp = ImageUtils.decodeSampledBitmap(file, 1400) ?: return baseplate
        val reanalyzed = try {
            val sx = baseplate.width.toFloat() / bmp.width.coerceAtLeast(1)
            val sy = baseplate.height.toFloat() / bmp.height.coerceAtLeast(1)
            faceAnalyzer.analyze(bmp).map { f -> scaleDetectedFace(f, sx, sy) }
        } finally {
            bmp.recycle()
        }
        if (reanalyzed.isEmpty()) return baseplate

        val matched = if (reanalyzed.size == 1) {
            reanalyzed.first()
        } else {
            reanalyzed
                .map { f -> f to HybridFaceAnalyzer.boxIoU(activeFace.box, f.box) }
                .maxByOrNull { it.second }
                ?.takeIf { it.second >= 0.25f }
                ?.first
        }
        val newMetrics = matched?.metrics ?: return baseplate

        val updatedFaces = baseplate.faces.mapIndexed { idx, f ->
            if (idx == activeIdx) f.copy(metrics = newMetrics) else f
        }
        val updatedBaseplate = baseplate.copy(faces = updatedFaces)

        updateProjectLocked(projectId) { p ->
            when {
                p.standaloneBaseplate?.id == baseplate.id -> {
                    val sb = p.standaloneBaseplate
                    val sbFaces = sb.faces.mapIndexed { idx, f ->
                        if (idx == sb.selectedFaceIndex) f.copy(metrics = newMetrics) else f
                    }
                    p.copy(standaloneBaseplate = sb.copy(faces = sbFaces))
                }
                p.photos.any { it.id == baseplate.id } -> {
                    p.copy(
                        photos = p.photos.map { photo ->
                            if (photo.id == baseplate.id) {
                                val pFaces = photo.faces.mapIndexed { idx, f ->
                                    if (idx == photo.selectedFaceIndex) f.copy(metrics = newMetrics) else f
                                }
                                photo.copy(faces = pFaces)
                            } else photo
                        }
                    )
                }
                else -> p
            }
        }
        return updatedBaseplate
    }

    private fun scaleDetectedFace(face: DetectedFace, sx: Float, sy: Float): DetectedFace {
        if (sx == 1f && sy == 1f) return face
        return face.copy(
            box = FaceBox(
                left = face.box.left * sx,
                top = face.box.top * sy,
                right = face.box.right * sx,
                bottom = face.box.bottom * sy
            ),
            alignment = scaleAlignment(face.alignment, sx, sy),
            rawAlignment = face.rawAlignment?.let { scaleAlignment(it, sx, sy) }
        )
    }

    private fun resetSelectedFaceToUnrefined(photo: PhotoEntry): PhotoEntry {
        val idx = photo.selectedFaceIndex
        if (idx !in photo.faces.indices) return photo
        val f = photo.faces[idx]
        val raw = f.unrefinedAlignment
        if (f.alignment == raw && f.rawAlignment == raw) return photo
        val updatedFaces = photo.faces.mapIndexed { i, face ->
            if (i == idx) face.copy(alignment = raw, rawAlignment = raw) else face
        }
        return photo.copy(faces = updatedFaces)
    }

    suspend fun selectFaceForPhoto(projectId: String, photoId: String, faceIndex: Int) = withContext(Dispatchers.IO) {
        var changed = false
        updateProjectLocked(projectId) { project ->
            project.copy(
                photos = project.photos.map { photo ->
                    if (photo.id == photoId && faceIndex in photo.faces.indices) {
                        changed = true
                        resetSelectedFaceToUnrefined(
                            photo.copy(
                                selectedFaceIndex = faceIndex,
                                manualAlignment = null,
                                manualLighting = null
                            )
                        )
                    } else photo
                }
            )
        }
        if (!changed) return@withContext
        ImageUtils.evictCachePrefix("$projectId:$photoId")

        val updatedProject = _projects.value.find { it.id == projectId } ?: return@withContext
        val isActiveBaseplate = updatedProject.standaloneBaseplate == null &&
            updatedProject.activeBaseplate?.id == photoId
        if (isActiveBaseplate) {
            refineAllAgainstActiveBaseplate(projectId)
        } else {
            refinePhotosAgainstActiveBaseplate(projectId, setOf(photoId))
        }
    }

    suspend fun matchFaceAcrossProject(projectId: String, referencePhotoId: String): Map<String, Int> = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext emptyMap()
        val refPhoto = project.photos.find { it.id == referencePhotoId } ?: return@withContext emptyMap()
        val refDescriptor = refPhoto.activeFace?.descriptor?.takeIf { it.isNotEmpty() } ?: return@withContext emptyMap()

        val previousIndices = mutableMapOf<String, Int>()
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    if (photo.id == referencePhotoId || photo.manualAlignment != null || photo.faces.size <= 1) {
                        photo
                    } else {
                        val best = ProcrustesAligner.pickBestFaceIndex(
                            candidates = photo.faces,
                            referenceDescriptors = listOf(refDescriptor),
                            imageWidth = photo.width,
                            imageHeight = photo.height
                        )
                        if (best != photo.selectedFaceIndex && best >= 0) {
                            previousIndices[photo.id] = photo.selectedFaceIndex
                            ImageUtils.evictCachePrefix("$projectId:${photo.id}")
                            resetSelectedFaceToUnrefined(photo.copy(selectedFaceIndex = best))
                        } else photo
                    }
                }
            )
        }
        if (previousIndices.isNotEmpty()) {
            val updatedProject = _projects.value.find { it.id == projectId }
            val baseplateChanged = updatedProject != null &&
                updatedProject.standaloneBaseplate == null &&
                updatedProject.activeBaseplate?.id in previousIndices.keys
            if (baseplateChanged) {
                refineAllAgainstActiveBaseplate(projectId)
            } else {
                refinePhotosAgainstActiveBaseplate(projectId, previousIndices.keys)
            }
        }
        previousIndices
    }

    suspend fun restoreSelectedFaces(projectId: String, previousIndices: Map<String, Int>) = withContext(Dispatchers.IO) {
        if (previousIndices.isEmpty()) return@withContext
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    val prev = previousIndices[photo.id]
                    if (prev != null && prev in photo.faces.indices) {
                        ImageUtils.evictCachePrefix("$projectId:${photo.id}")
                        resetSelectedFaceToUnrefined(photo.copy(selectedFaceIndex = prev))
                    } else photo
                }
            )
        }
        val updatedProject = _projects.value.find { it.id == projectId }
        val baseplateChanged = updatedProject != null &&
            updatedProject.standaloneBaseplate == null &&
            updatedProject.activeBaseplate?.id in previousIndices.keys
        if (baseplateChanged) {
            refineAllAgainstActiveBaseplate(projectId)
        } else {
            refinePhotosAgainstActiveBaseplate(projectId, previousIndices.keys)
        }
    }

    private fun sampleLightingForPhoto(
        projectId: String,
        photo: PhotoEntry,
        alignment: FaceAlignment
    ): LightingStats? {
        val file = photoFile(projectId, photo.fileName)
        if (!file.exists()) return null
        val bmp = ImageUtils.decodeSampledBitmap(file, 640) ?: return null
        return try {
            val sx = bmp.width.toFloat() / photo.width.coerceAtLeast(1)
            val sy = bmp.height.toFloat() / photo.height.coerceAtLeast(1)
            val scaledAlign = alignment.copy(
                leftEyeX = alignment.leftEyeX * sx,
                leftEyeY = alignment.leftEyeY * sy,
                rightEyeX = alignment.rightEyeX * sx,
                rightEyeY = alignment.rightEyeY * sy,
                eyeCenterX = alignment.eyeCenterX * sx,
                eyeCenterY = alignment.eyeCenterY * sy,
                effectiveEyeDist = alignment.effectiveEyeDist * ((sx + sy) * 0.5f)
            )
            faceAnalyzer.sampleFaceLighting(bmp, scaledAlign).takeIf { it.sampledV2 }
        } finally {
            bmp.recycle()
        }
    }

    suspend fun updatePhotoLightingStats(
        projectId: String,
        updates: Map<String, LightingStats>
    ) = withContext(Dispatchers.IO) {
        if (updates.isEmpty()) return@withContext
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    val stats = updates[photo.id] ?: return@map photo
                    if (photo.manualAlignment != null) {
                        photo.copy(manualLighting = stats)
                    } else if (photo.selectedFaceIndex in photo.faces.indices) {
                        val updatedFaces = photo.faces.mapIndexed { idx, face ->
                            if (idx == photo.selectedFaceIndex) face.copy(lighting = stats) else face
                        }
                        photo.copy(faces = updatedFaces)
                    } else {
                        photo
                    }
                }
            )
        }
    }

    suspend fun setManualAlignment(
        projectId: String,
        photoId: String,
        alignment: FaceAlignment?
    ): Pair<Boolean, FaceAlignment?> = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext (false to null)
        val existing = project.photos.find { it.id == photoId } ?: return@withContext (false to null)
        val previous = existing.manualAlignment
        val sampledManualLighting = if (alignment != null) {
            sampleLightingForPhoto(projectId, existing, alignment)
        } else {
            null
        }
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    if (photo.id == photoId) {
                        val updated = photo.copy(
                            manualAlignment = alignment,
                            manualLighting = sampledManualLighting
                        )
                        if (alignment == null) resetSelectedFaceToUnrefined(updated) else updated
                    } else photo
                }
            )
        }
        ImageUtils.evictCachePrefix("$projectId:$photoId")
        if (alignment == null) {
            val updatedProject = _projects.value.find { it.id == projectId }
            val isActiveBaseplate = updatedProject != null &&
                updatedProject.standaloneBaseplate == null &&
                updatedProject.activeBaseplate?.id == photoId
            if (isActiveBaseplate) {
                refineAllAgainstActiveBaseplate(projectId)
            } else {
                refinePhotosAgainstActiveBaseplate(projectId, setOf(photoId))
            }
        }
        true to previous
    }

    suspend fun setPhotoExcluded(projectId: String, photoIds: Set<String>, excluded: Boolean): Map<String, Boolean> = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext emptyMap()
        val previous = project.photos
            .filter { it.id in photoIds && it.excluded != excluded }
            .associate { it.id to it.excluded }
        if (previous.isEmpty()) return@withContext emptyMap()
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    if (photo.id in photoIds) photo.copy(excluded = excluded) else photo
                }
            )
        }
        previous
    }

    suspend fun restorePhotoExcluded(projectId: String, previousStates: Map<String, Boolean>) = withContext(Dispatchers.IO) {
        if (previousStates.isEmpty()) return@withContext
        updateProjectLocked(projectId) { p ->
            p.copy(
                photos = p.photos.map { photo ->
                    val prev = previousStates[photo.id]
                    if (prev != null) photo.copy(excluded = prev) else photo
                }
            )
        }
    }

    suspend fun updatePhotoDate(projectId: String, photoId: String, newMillis: Long): Long? = withContext(Dispatchers.IO) {
        val previous = _projects.value.find { it.id == projectId }
            ?.photos?.find { it.id == photoId }?.capturedAtMillis
            ?: return@withContext null
        updateProjectLocked(projectId) { project ->
            project.copy(
                photos = project.photos.map { photo ->
                    if (photo.id == photoId) photo.copy(capturedAtMillis = newMillis) else photo
                }
            )
        }
        previous
    }

    suspend fun rotatePhoto90(projectId: String, photoId: String) = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext
        val photo = project.photos.find { it.id == photoId } ?: return@withContext
        val file = photoFile(projectId, photo.fileName)
        val dims = ImageUtils.rotateFileInPlace(file, 90) ?: return@withContext
        val refs = project.photos
            .filter { it.id != photoId }
            .mapNotNull { it.activeFace?.descriptor?.takeIf { d -> d.isNotEmpty() } }

        val updatedEntry = analyzeAndBuildEntry(
            entryId = photo.id,
            fileName = photo.fileName,
            file = file,
            width = dims.first,
            height = dims.second,
            capturedAt = photo.capturedAtMillis,
            referenceDescriptors = refs
        ).copy(
            addedAtMillis = photo.addedAtMillis,
            excluded = photo.excluded
        )

        updateProjectLocked(projectId) { p ->
            p.copy(photos = p.photos.map { if (it.id == photoId) updatedEntry else it })
        }
        ImageUtils.evictCachePrefix("$projectId:$photoId")
        val updatedProject = _projects.value.find { it.id == projectId } ?: return@withContext
        val isActiveBaseplate = updatedProject.standaloneBaseplate == null &&
            updatedProject.activeBaseplate?.id == photoId
        if (isActiveBaseplate) {
            refineAllAgainstActiveBaseplate(projectId)
        } else {
            refinePhotosAgainstActiveBaseplate(projectId, setOf(photoId))
        }
    }

    suspend fun reanalyzeProject(
        projectId: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ) = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext
        val photos = project.orderedPhotos
        val refs = mutableListOf<FloatArray>()
        project.activeBaseplate?.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { refs.add(it) }
        val updated = ArrayList<PhotoEntry>(photos.size)

        photos.forEachIndexed { idx, photo ->
            onProgress(idx, photos.size)
            val file = photoFile(projectId, photo.fileName)
            if (!file.exists()) {
                updated.add(photo)
            } else {
                val analyzed = analyzeAndBuildEntry(
                    entryId = photo.id,
                    fileName = photo.fileName,
                    file = file,
                    width = photo.width,
                    height = photo.height,
                    capturedAt = photo.capturedAtMillis,
                    referenceDescriptors = refs
                )
                val preservedFaceIndex = resolvePreservedFaceIndex(
                    previousSelectedBox = photo.activeFace?.box,
                    newFaces = analyzed.faces,
                    fallbackIndex = analyzed.selectedFaceIndex
                )
                val manualLighting = photo.manualAlignment?.let { align ->
                    sampleLightingForPhoto(projectId, photo, align) ?: photo.manualLighting
                }
                val rebuilt = analyzed.copy(
                    selectedFaceIndex = preservedFaceIndex,
                    addedAtMillis = photo.addedAtMillis,
                    excluded = photo.excluded,
                    manualAlignment = photo.manualAlignment,
                    manualLighting = manualLighting
                )
                rebuilt.activeFace?.descriptor?.takeIf { it.isNotEmpty() }?.let { refs.add(it) }
                updated.add(rebuilt)
            }
        }
        onProgress(photos.size, photos.size)
        updateProjectLocked(projectId) { it.copy(photos = updated) }
        refineAllAgainstActiveBaseplate(projectId)
        ImageUtils.evictCachePrefix(projectId)
    }

    /**
     * Sub-pixel refines every non-manual photo in [projectId] directly against its active Baseplate.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun refineAllAgainstActiveBaseplate(projectId: String) = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext
        val baseplate = project.activeBaseplate ?: return@withContext
        if (baseplate.activeAlignment == null) return@withContext
        val cleanBaseplate = if (baseplate.manualAlignment == null) {
            resetSelectedFaceToUnrefined(baseplate)
        } else {
            baseplate
        }
        val bpFile = photoFile(projectId, cleanBaseplate.fileName)
        val bpBmp = ImageUtils.decodeSampledBitmap(bpFile, 1200) ?: return@withContext
        val prepared = try {
            prepareRefinerBaseplateFor(cleanBaseplate, bpBmp)
        } finally {
            bpBmp.recycle()
        } ?: return@withContext

        val refinedById = HashMap<String, PhotoEntry>(project.photos.size)
        val toRefine = ArrayList<Pair<PhotoEntry, File>>(project.photos.size)
        for (photo in project.photos) {
            if (photo.id == cleanBaseplate.id) {
                if (photo != cleanBaseplate) refinedById[photo.id] = cleanBaseplate
            } else if (photo.manualAlignment == null && photo.activeAlignment != null) {
                val file = photoFile(projectId, photo.fileName)
                if (file.exists()) {
                    toRefine.add(photo to file)
                }
            }
        }

        if (toRefine.isNotEmpty()) {
            val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val dispatcher = Dispatchers.Default.limitedParallelism(workerCount)
            val results = coroutineScope {
                toRefine.map { (photo, file) ->
                    async(dispatcher) {
                        photo.id to refineEntryWithPreparedBaseplate(photo, file, prepared)
                    }
                }.awaitAll()
            }
            for ((id, refined) in results) {
                refinedById[id] = refined
            }
        }

        if (refinedById.isNotEmpty()) {
            updateProjectLocked(projectId) { p ->
                p.copy(
                    photos = p.photos.map { current ->
                        val refined = refinedById[current.id]
                        if (refined != null &&
                            current.selectedFaceIndex == refined.selectedFaceIndex &&
                            current.manualAlignment == refined.manualAlignment
                        ) {
                            refined
                        } else current
                    }
                )
            }
        }
        ImageUtils.evictCachePrefix(projectId)
    }

    /**
     * Sub-pixel refines a specific subset of photos (e.g. after switching selected face)
     * against the project's active Baseplate.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun refinePhotosAgainstActiveBaseplate(
        projectId: String,
        targetPhotoIds: Set<String>
    ) = withContext(Dispatchers.IO) {
        if (targetPhotoIds.isEmpty()) return@withContext
        val project = _projects.value.find { it.id == projectId } ?: return@withContext
        val baseplate = project.activeBaseplate ?: return@withContext
        if (baseplate.activeAlignment == null) return@withContext
        val cleanBaseplate = if (baseplate.manualAlignment == null) {
            resetSelectedFaceToUnrefined(baseplate)
        } else {
            baseplate
        }
        val targets = project.photos.filter { photo ->
            photo.id in targetPhotoIds &&
                photo.id != cleanBaseplate.id &&
                photo.manualAlignment == null &&
                photo.activeAlignment != null
        }
        if (targets.isEmpty()) return@withContext

        val bpFile = photoFile(projectId, cleanBaseplate.fileName)
        val bpBmp = ImageUtils.decodeSampledBitmap(bpFile, 1200) ?: return@withContext
        val prepared = try {
            prepareRefinerBaseplateFor(cleanBaseplate, bpBmp)
        } finally {
            bpBmp.recycle()
        } ?: return@withContext

        val existingTargets = targets.mapNotNull { photo ->
            val file = photoFile(projectId, photo.fileName)
            if (file.exists()) photo to file else null
        }
        val refinedById = HashMap<String, PhotoEntry>(existingTargets.size)
        if (existingTargets.size == 1) {
            val (photo, file) = existingTargets.first()
            refinedById[photo.id] = refineEntryWithPreparedBaseplate(photo, file, prepared)
        } else if (existingTargets.size > 1) {
            val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
            val dispatcher = Dispatchers.Default.limitedParallelism(workerCount)
            val results = coroutineScope {
                existingTargets.map { (photo, file) ->
                    async(dispatcher) {
                        photo.id to refineEntryWithPreparedBaseplate(photo, file, prepared)
                    }
                }.awaitAll()
            }
            for ((id, refined) in results) {
                refinedById[id] = refined
            }
        }

        if (refinedById.isNotEmpty()) {
            updateProjectLocked(projectId) { p ->
                p.copy(
                    photos = p.photos.map { current ->
                        val refined = refinedById[current.id]
                        if (refined != null &&
                            current.selectedFaceIndex == refined.selectedFaceIndex &&
                            current.manualAlignment == null
                        ) {
                            refined
                        } else current
                    }
                )
            }
            refinedById.keys.forEach { id -> ImageUtils.evictCachePrefix("$projectId:$id") }
        }
    }

    private fun prepareVisualBaseplateFor(
        baseplate: PhotoEntry,
        baseplateBmp: Bitmap
    ): BaseplateVisualMatcher.PreparedVisualBaseplate? {
        val baseAlignFull = baseplate.manualAlignment
            ?: baseplate.activeFace?.unrefinedAlignment
            ?: baseplate.activeAlignment
            ?: return null
        val baseSx = baseplateBmp.width.toFloat() / baseplate.width.coerceAtLeast(1)
        val baseSy = baseplateBmp.height.toFloat() / baseplate.height.coerceAtLeast(1)
        val baseAlignBmp = scaleAlignment(baseAlignFull, baseSx, baseSy)
        val baseOtherBoxesBmp = extractOtherFaceBoxes(baseplate).map { b ->
            FaceBox(b.left * baseSx, b.top * baseSy, b.right * baseSx, b.bottom * baseSy)
        }
        return BaseplateVisualMatcher.prepareVisualBaseplate(
            baseplateBitmap = baseplateBmp,
            baseplateAlignment = baseAlignBmp,
            baseOtherBoxes = baseOtherBoxesBmp
        )
    }

    private fun prepareRefinerBaseplateFor(
        baseplate: PhotoEntry,
        baseplateBmp: Bitmap
    ): BaseplateRegistrationRefiner.PreparedBaseplate? {
        val baseAlignFull = baseplate.manualAlignment
            ?: baseplate.activeFace?.unrefinedAlignment
            ?: baseplate.activeAlignment
            ?: return null
        val baseSx = baseplateBmp.width.toFloat() / baseplate.width.coerceAtLeast(1)
        val baseSy = baseplateBmp.height.toFloat() / baseplate.height.coerceAtLeast(1)
        val baseAlignBmp = scaleAlignment(baseAlignFull, baseSx, baseSy)
        val baseOtherBoxesBmp = extractOtherFaceBoxes(baseplate).map { b ->
            FaceBox(b.left * baseSx, b.top * baseSy, b.right * baseSx, b.bottom * baseSy)
        }
        return BaseplateRegistrationRefiner.prepareBaseplate(
            baseplateBitmap = baseplateBmp,
            baseplateAlignment = baseAlignBmp,
            baseOtherBoxes = baseOtherBoxesBmp
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun <T> matchAndRefineBatchInParallel(
        items: List<T>,
        entryOf: (T) -> PhotoEntry,
        fileOf: (T) -> File,
        preparedVisual: BaseplateVisualMatcher.PreparedVisualBaseplate
    ): List<Pair<PhotoEntry, Float?>> {
        if (items.size <= 1) {
            return items.map { item ->
                matchAndRefineEntryWithPreparedBaseplate(entryOf(item), fileOf(item), preparedVisual)
            }
        }
        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val dispatcher = Dispatchers.Default.limitedParallelism(workerCount)
        return coroutineScope {
            items.map { item ->
                async(dispatcher) {
                    matchAndRefineEntryWithPreparedBaseplate(entryOf(item), fileOf(item), preparedVisual)
                }
            }.awaitAll()
        }
    }

    private fun matchAndRefineEntryWithPreparedBaseplate(
        entry: PhotoEntry,
        entryFile: File,
        preparedVisual: BaseplateVisualMatcher.PreparedVisualBaseplate
    ): Pair<PhotoEntry, Float?> {
        val candFace = entry.activeFace ?: return entry to null
        if (entry.manualAlignment != null) return entry to null

        val rawCandAlign = candFace.unrefinedAlignment
        val candBmp = ImageUtils.decodeSampledBitmap(entryFile, 1200) ?: return entry to null
        return try {
            val candSx = candBmp.width.toFloat() / entry.width.coerceAtLeast(1)
            val candSy = candBmp.height.toFloat() / entry.height.coerceAtLeast(1)
            val candAlignBmp = scaleAlignment(rawCandAlign, candSx, candSy)
            val candOtherBoxesBmp = extractOtherFaceBoxes(entry).map { b ->
                FaceBox(b.left * candSx, b.top * candSy, b.right * candSx, b.bottom * candSy)
            }

            val match = BaseplateVisualMatcher.matchToPreparedBaseplate(
                preparedBaseplate = preparedVisual,
                candidateBitmap = candBmp,
                candidateAlignment = candAlignBmp,
                candOtherBoxes = candOtherBoxesBmp
            )
            val refinedFull = scaleAlignment(match.refinedAlignment, 1f / candSx, 1f / candSy)
            val updatedFaces = entry.faces.mapIndexed { idx, f ->
                if (idx == entry.selectedFaceIndex) {
                    f.copy(alignment = refinedFull, rawAlignment = rawCandAlign)
                } else f
            }
            entry.copy(faces = updatedFaces) to match.visualScore
        } finally {
            candBmp.recycle()
        }
    }

    private fun refineEntryWithPreparedBaseplate(
        entry: PhotoEntry,
        entryFile: File,
        preparedBaseplate: BaseplateRegistrationRefiner.PreparedBaseplate
    ): PhotoEntry {
        val candFace = entry.activeFace ?: return entry
        if (entry.manualAlignment != null) return entry

        val rawCandAlign = candFace.unrefinedAlignment
        val candBmp = ImageUtils.decodeSampledBitmap(entryFile, 1200) ?: return entry
        return try {
            val candSx = candBmp.width.toFloat() / entry.width.coerceAtLeast(1)
            val candSy = candBmp.height.toFloat() / entry.height.coerceAtLeast(1)
            val candAlignBmp = scaleAlignment(rawCandAlign, candSx, candSy)
            val candOtherBoxesBmp = extractOtherFaceBoxes(entry).map { b ->
                FaceBox(b.left * candSx, b.top * candSy, b.right * candSx, b.bottom * candSy)
            }

            val refinedBmp = BaseplateRegistrationRefiner.refineToPreparedBaseplate(
                preparedBaseplate = preparedBaseplate,
                candidateBitmap = candBmp,
                candidateAlignment = candAlignBmp,
                candOtherBoxes = candOtherBoxesBmp
            )
            val refinedFull = scaleAlignment(refinedBmp, 1f / candSx, 1f / candSy)
            val updatedFaces = entry.faces.mapIndexed { idx, f ->
                if (idx == entry.selectedFaceIndex) {
                    f.copy(alignment = refinedFull, rawAlignment = rawCandAlign)
                } else f
            }
            entry.copy(faces = updatedFaces)
        } finally {
            candBmp.recycle()
        }
    }

    /**
     * Sub-pixel aligns [entry] against [baseplateBmp] AND computes direct face-interior visual
     * similarity (aligned edge orientation + multi-zone flicker wobble + local-contrast NCC)
     * in a single pass.
     */
    private fun matchAndRefineEntryWithLoadedBaseplate(
        entry: PhotoEntry,
        entryFile: File,
        baseplate: PhotoEntry,
        baseplateBmp: Bitmap
    ): Pair<PhotoEntry, Float?> {
        val prepared = prepareVisualBaseplateFor(baseplate, baseplateBmp) ?: return entry to null
        return matchAndRefineEntryWithPreparedBaseplate(entry, entryFile, prepared)
    }

    private fun refineEntryWithLoadedBaseplate(
        entry: PhotoEntry,
        entryFile: File,
        baseplate: PhotoEntry,
        baseplateBmp: Bitmap
    ): PhotoEntry {
        val prepared = prepareRefinerBaseplateFor(baseplate, baseplateBmp) ?: return entry
        return refineEntryWithPreparedBaseplate(entry, entryFile, prepared)
    }

    private fun scaleAlignment(a: FaceAlignment, sx: Float, sy: Float): FaceAlignment {
        if (sx == 1f && sy == 1f) return a
        val sAvg = (sx + sy) * 0.5f
        return a.copy(
            leftEyeX = a.leftEyeX * sx,
            leftEyeY = a.leftEyeY * sy,
            rightEyeX = a.rightEyeX * sx,
            rightEyeY = a.rightEyeY * sy,
            eyeCenterX = a.eyeCenterX * sx,
            eyeCenterY = a.eyeCenterY * sy,
            effectiveEyeDist = a.effectiveEyeDist * sAvg
        )
    }

    suspend fun deletePhotos(projectId: String, photoIds: Set<String>): DeletedPhotosSnapshot? = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext null
        val removed = project.photos.filter { it.id in photoIds }
        if (removed.isEmpty()) return@withContext null

        val prevBaseId = project.baseplatePhotoId
        val tokenDir = File(trashDir, "photos_${UUID.randomUUID().toString().take(10)}").apply { mkdirs() }
        for (photo in removed) {
            val src = photoFile(projectId, photo.fileName)
            if (src.exists()) {
                moveFileSafe(src, File(tokenDir, photo.fileName))
            }
            ImageUtils.evictCachePrefix("$projectId:${photo.id}")
        }
        updateProjectLocked(projectId) { p ->
            val remaining = p.photos.filterNot { it.id in photoIds }
            val nextBaseId = if (p.baseplatePhotoId in photoIds) {
                p.copy(photos = remaining).chronologicalPhotos
                    .firstOrNull { !it.excluded && it.activeAlignment != null }?.id
            } else {
                p.baseplatePhotoId
            }
            p.copy(photos = remaining, baseplatePhotoId = nextBaseId)
        }
        DeletedPhotosSnapshot(
            projectId = projectId,
            photos = removed,
            previousBaseplatePhotoId = prevBaseId,
            trashTokenDir = tokenDir
        )
    }

    suspend fun restoreDeletedPhotos(snapshot: DeletedPhotosSnapshot): Int = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == snapshot.projectId } ?: return@withContext 0
        val existingIds = project.photos.map { it.id }.toSet()
        val toRestore = mutableListOf<PhotoEntry>()
        for (photo in snapshot.photos) {
            if (photo.id in existingIds) continue
            val trashedFile = File(snapshot.trashTokenDir, photo.fileName)
            val destFile = photoFile(snapshot.projectId, photo.fileName)
            if (trashedFile.exists()) {
                moveFileSafe(trashedFile, destFile)
            }
            if (destFile.exists()) {
                toRestore.add(photo)
            }
        }
        runCatching { snapshot.trashTokenDir.deleteRecursively() }
        if (toRestore.isEmpty()) return@withContext 0

        val restoredIds = toRestore.map { it.id }.toSet()
        updateProjectLocked(snapshot.projectId) { p ->
            val nextBaseId = if (snapshot.previousBaseplatePhotoId in restoredIds) {
                snapshot.previousBaseplatePhotoId
            } else {
                p.baseplatePhotoId
            }
            p.copy(photos = p.photos + toRestore, baseplatePhotoId = nextBaseId)
        }
        ImageUtils.evictCachePrefix(snapshot.projectId)
        toRestore.size
    }

    suspend fun addExportedVideo(video: ExportedVideo) = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            _exports.value = listOf(video) + _exports.value
            saveStateLocked()
        }
    }

    suspend fun deleteExportedVideo(videoId: String): DeletedVideoSnapshot? = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            val idx = _exports.value.indexOfFirst { it.id == videoId }
            if (idx < 0) return@withContext null
            val target = _exports.value[idx]
            val tokenDir = File(trashDir, "vid_${UUID.randomUUID().toString().take(10)}").apply { mkdirs() }
            val vidFile = exportVideoFile(target.fileName)
            val thumbFile = exportThumbFile(target.thumbFileName)
            if (vidFile.exists()) moveFileSafe(vidFile, File(tokenDir, target.fileName))
            if (thumbFile.exists()) moveFileSafe(thumbFile, File(tokenDir, target.thumbFileName))
            _exports.value = _exports.value.filterNot { it.id == videoId }
            saveStateLocked()
            DeletedVideoSnapshot(
                video = target,
                previousIndex = idx,
                trashTokenDir = tokenDir
            )
        }
    }

    suspend fun restoreDeletedVideo(snapshot: DeletedVideoSnapshot): Boolean = withContext(Dispatchers.IO) {
        storeMutex.withLock {
            if (_exports.value.any { it.id == snapshot.video.id }) return@withContext false
            val trashedVid = File(snapshot.trashTokenDir, snapshot.video.fileName)
            val trashedThumb = File(snapshot.trashTokenDir, snapshot.video.thumbFileName)
            val destVid = exportVideoFile(snapshot.video.fileName)
            val destThumb = exportThumbFile(snapshot.video.thumbFileName)
            if (trashedVid.exists()) moveFileSafe(trashedVid, destVid)
            if (trashedThumb.exists()) moveFileSafe(trashedThumb, destThumb)
            runCatching { snapshot.trashTokenDir.deleteRecursively() }
            if (!destVid.exists()) return@withContext false

            val list = _exports.value.toMutableList()
            val insertIdx = snapshot.previousIndex.coerceIn(0, list.size)
            list.add(insertIdx, snapshot.video)
            _exports.value = list
            saveStateLocked()
            true
        }
    }

    suspend fun exportProjectBackupZip(projectId: String): File? = withContext(Dispatchers.IO) {
        val project = _projects.value.find { it.id == projectId } ?: return@withContext null
        val safeName = project.name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(32).ifEmpty { "project" }
        val outFile = File(backupsDir, "Agelapse_${safeName}_${System.currentTimeMillis()}.zip")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zos ->
            val metaBytes = serializeProject(project).toString(2).toByteArray(Charsets.UTF_8)
            zos.putNextEntry(ZipEntry("project.json"))
            zos.write(metaBytes)
            zos.closeEntry()

            val allPhotos = buildList {
                addAll(project.photos)
                project.standaloneBaseplate?.let { add(it) }
            }
            for (photo in allPhotos) {
                val f = photoFile(project.id, photo.fileName)
                if (f.exists()) {
                    zos.putNextEntry(ZipEntry("photos/${photo.fileName}"))
                    BufferedInputStream(FileInputStream(f)).use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        outFile
    }

    suspend fun importProjectBackupZip(uri: Uri): Project? = withContext(Dispatchers.IO) {
        val newProjectId = UUID.randomUUID().toString()
        val destPhotosDir = File(projectsRoot, "$newProjectId/photos").apply { mkdirs() }
        var projectJsonStr: String? = null

        val ok = runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (!entry.isDirectory && !name.contains("..")) {
                            if (name == "project.json") {
                                projectJsonStr = zis.readBytes().toString(Charsets.UTF_8)
                            } else if (name.startsWith("photos/")) {
                                val fileName = File(name).name
                                val outFile = File(destPhotosDir, fileName)
                                FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
        }.isSuccess

        if (!ok || projectJsonStr == null) {
            File(projectsRoot, newProjectId).deleteRecursively()
            return@withContext null
        }

        val parsed = runCatching { deserializeProject(JSONObject(projectJsonStr!!)) }.getOrNull()
            ?: run {
                File(projectsRoot, newProjectId).deleteRecursively()
                return@withContext null
            }

        val imported = parsed.copy(
            id = newProjectId,
            photos = parsed.photos.filter { File(destPhotosDir, it.fileName).exists() },
            standaloneBaseplate = parsed.standaloneBaseplate?.takeIf { File(destPhotosDir, it.fileName).exists() }
        )

        storeMutex.withLock {
            _projects.value = _projects.value + imported
            _activeProjectId.value = imported.id
            saveStateLocked()
        }
        imported
    }

    private suspend fun updateProjectLocked(projectId: String, transform: (Project) -> Project) {
        storeMutex.withLock {
            _projects.value = _projects.value.map { if (it.id == projectId) transform(it) else it }
            saveStateLocked()
        }
    }

    // ──────────────────────── JSON Persistence ────────────────────────

    private fun loadStateLocked(): Boolean {
        if (!stateFile.exists()) return false
        var migrated = false
        runCatching {
            val root = JSONObject(stateFile.readText(Charsets.UTF_8))
            val savedVersion = root.optInt("version", 1)
            _activeProjectId.value = root.optString("activeProjectId").takeIf { it.isNotBlank() }

            val pArr = root.optJSONArray("projects") ?: JSONArray()
            val loadedProjects = ArrayList<Project>(pArr.length())
            for (i in 0 until pArr.length()) {
                val rawProj = deserializeProject(pArr.getJSONObject(i))
                // One-time migration from v3 (default Oldest first) -> v4 (default Newest first)
                val proj = if (savedVersion < 4 && rawProj.sortOrder == SortOrder.CHRONOLOGICAL) {
                    migrated = true
                    rawProj.copy(sortOrder = SortOrder.REVERSE_CHRONOLOGICAL)
                } else {
                    rawProj
                }
                val validPhotos = proj.photos.filter { photoFile(proj.id, it.fileName).exists() }
                val validStandalone = proj.standaloneBaseplate?.takeIf { photoFile(proj.id, it.fileName).exists() }
                loadedProjects.add(proj.copy(photos = validPhotos, standaloneBaseplate = validStandalone))
            }
            if (savedVersion < 4) migrated = true
            _projects.value = loadedProjects

            val eArr = root.optJSONArray("exports") ?: JSONArray()
            val loadedExports = ArrayList<ExportedVideo>(eArr.length())
            for (i in 0 until eArr.length()) {
                val exp = deserializeExport(eArr.getJSONObject(i))
                if (exportVideoFile(exp.fileName).exists()) {
                    loadedExports.add(exp)
                }
            }
            _exports.value = loadedExports

            root.optJSONObject("settings")?.let { s ->
                val histArr = s.optJSONArray("batchWinHistory") ?: JSONArray()
                val hist = List(histArr.length()) { idx -> histArr.optInt(idx, 0) }.filter { it > 0 }
                _settings.value = AppSettings(
                    themeMode = enumOrDefault(s.optString("themeMode"), ThemeMode.DARK),
                    reminderEnabled = s.optBoolean("reminderEnabled", false),
                    reminderHour = s.optInt("reminderHour", 20),
                    reminderMinute = s.optInt("reminderMinute", 0),
                    defaultGhostOpacity = s.optDouble("defaultGhostOpacity", 0.35).toFloat(),
                    showCameraGhost = s.optBoolean("showCameraGhost", true),
                    showCameraGuide = s.optBoolean("showCameraGuide", true),
                    showAlignedThumbnails = s.optBoolean("showAlignedThumbnails", true),
                    smartDailyImportBatching = s.optBoolean("smartDailyImportBatching", true),
                    dayStartHour = s.optInt("dayStartHour", 4).coerceIn(0, 11),
                    previewAddedPhotos = s.optBoolean("previewAddedPhotos", true),
                    batchWinHistory = hist,
                    cameraAspectRatio = enumOrDefault(s.optString("cameraAspectRatio"), CameraAspectRatio.RATIO_3_4),
                    cameraUseFront = s.optBoolean("cameraUseFront", true),
                    cameraMirrorFrontPhoto = s.optBoolean("cameraMirrorFrontPhoto", false),
                    cameraFlashMode = enumOrDefault(s.optString("cameraFlashMode"), CameraFlashMode.OFF),
                    cameraPreferHdr = s.optBoolean("cameraPreferHdr", true),
                    cameraGhostScale = s.optDouble("cameraGhostScale", 1.0).toFloat().coerceIn(0.7f, 1.4f),
                    useNativeCameraByDefault = s.optBoolean("useNativeCameraByDefault", true),
                    shootBatchCameraMode = if (s.has("shootBatchCameraMode")) {
                        enumOrDefault(s.optString("shootBatchCameraMode"), ShootBatchCameraMode.NATIVE_GALLERY)
                    } else if (s.optBoolean("useNativeCameraByDefault", true)) {
                        ShootBatchCameraMode.NATIVE_GALLERY
                    } else {
                        ShootBatchCameraMode.BUILT_IN
                    },
                    autoDetectCameraRoll = s.optBoolean("autoDetectCameraRoll", true),
                    offerTrashRejectedShots = s.optBoolean("offerTrashRejectedShots", true),
                    autoCheckUpdates = s.optBoolean("autoCheckUpdates", true),
                    lastUpdateCheckMillis = s.optLong("lastUpdateCheckMillis", 0L),
                    dismissedUpdateTag = s.optString("dismissedUpdateTag", "").ifBlank { null }
                )
            }
        }
        return migrated
    }

    private fun saveStateLocked() {
        val root = JSONObject().apply {
            put("version", 4)
            put("activeProjectId", _activeProjectId.value ?: "")
            put("projects", JSONArray().apply {
                _projects.value.forEach { put(serializeProject(it)) }
            })
            put("exports", JSONArray().apply {
                _exports.value.forEach { put(serializeExport(it)) }
            })
            val s = _settings.value
            put("settings", JSONObject().apply {
                put("themeMode", s.themeMode.name)
                put("reminderEnabled", s.reminderEnabled)
                put("reminderHour", s.reminderHour)
                put("reminderMinute", s.reminderMinute)
                put("defaultGhostOpacity", s.defaultGhostOpacity.toDouble())
                put("showCameraGhost", s.showCameraGhost)
                put("showCameraGuide", s.showCameraGuide)
                put("showAlignedThumbnails", s.showAlignedThumbnails)
                put("smartDailyImportBatching", s.smartDailyImportBatching)
                put("dayStartHour", s.dayStartHour)
                put("previewAddedPhotos", s.previewAddedPhotos)
                put("batchWinHistory", JSONArray().apply { s.batchWinHistory.forEach { put(it) } })
                put("cameraAspectRatio", s.cameraAspectRatio.name)
                put("cameraUseFront", s.cameraUseFront)
                put("cameraMirrorFrontPhoto", s.cameraMirrorFrontPhoto)
                put("cameraFlashMode", s.cameraFlashMode.name)
                put("cameraPreferHdr", s.cameraPreferHdr)
                put("cameraGhostScale", s.cameraGhostScale.toDouble())
                put("useNativeCameraByDefault", s.useNativeCameraByDefault)
                put("shootBatchCameraMode", s.shootBatchCameraMode.name)
                put("autoDetectCameraRoll", s.autoDetectCameraRoll)
                put("offerTrashRejectedShots", s.offerTrashRejectedShots)
                put("autoCheckUpdates", s.autoCheckUpdates)
                put("lastUpdateCheckMillis", s.lastUpdateCheckMillis)
                put("dismissedUpdateTag", s.dismissedUpdateTag ?: "")
            })
        }
        val tmp = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(stateFile)) {
            tmp.copyTo(stateFile, overwrite = true)
            tmp.delete()
        }
    }

    private fun serializeProject(p: Project): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("createdAtMillis", p.createdAtMillis)
        put("baseplatePhotoId", p.baseplatePhotoId ?: "")
        p.standaloneBaseplate?.let { put("standaloneBaseplate", serializePhoto(it)) }
        put("sortOrder", p.sortOrder.name)
        put("renderConfig", JSONObject().apply {
            val r = p.renderConfig
            put("fps", r.fps)
            put("faceSize", r.faceSize.toDouble())
            put("eyeVerticalAnchor", r.eyeVerticalAnchor.toDouble())
            put("offsetX", r.offsetX.toDouble())
            put("offsetY", r.offsetY.toDouble())
            put("aspectRatio", r.aspectRatio.name)
            put("edgeFillStyle", r.edgeFillStyle.name)
            put("matchLighting", r.matchLighting)
            put("lightingStrength", r.lightingStrength.toDouble())
            put("blendStrength", r.blendStrength.toDouble())
            put("showDayCounterStamp", r.showDayCounterStamp)
            put("showWeekCounterStamp", r.showWeekCounterStamp)
            put("showMonthCounterStamp", r.showMonthCounterStamp)
            put("showElapsedStamp", r.showElapsedStamp)
            put("showDateStamp", r.showDateStamp)
            put("showTimeStamp", r.showTimeStamp)
            put("showPhotoCounterStamp", r.showPhotoCounterStamp)
            put("showProgressStamp", r.showProgressStamp)
            put("trackerCardLayout", r.trackerCardLayout.name)
            put("boomerang", r.boomerang)
            put("highQuality", r.highQuality)
        })
        put("photos", JSONArray().apply {
            p.photos.forEach { put(serializePhoto(it)) }
        })
        put("seenMediaStoreIds", JSONArray().apply {
            p.seenMediaStoreIds.forEach { put(it) }
        })
    }

    private fun deserializeProject(obj: JSONObject): Project {
        val rc = obj.optJSONObject("renderConfig")
        val renderConfig = if (rc != null) {
            RenderConfig(
                fps = rc.optInt("fps", 8).coerceIn(1, 60),
                faceSize = rc.optDouble("faceSize", 0.26).toFloat().coerceIn(0.08f, 0.50f),
                eyeVerticalAnchor = rc.optDouble("eyeVerticalAnchor", 0.43).toFloat().coerceIn(0.28f, 0.60f),
                offsetX = rc.optDouble("offsetX", 0.0).toFloat().coerceIn(-0.25f, 0.25f),
                offsetY = rc.optDouble("offsetY", 0.0).toFloat().coerceIn(-0.25f, 0.25f),
                aspectRatio = enumOrDefault(rc.optString("aspectRatio"), AspectRatioPreset.SQUARE),
                edgeFillStyle = enumOrDefault(rc.optString("edgeFillStyle"), EdgeFillStyle.LARGE_BLUR),
                lightingStrength = if (rc.has("lightingStrength")) {
                    rc.optDouble("lightingStrength", LightingPreset.BALANCED.strength.toDouble())
                        .toFloat()
                        .coerceIn(0f, 1f)
                } else {
                    if (rc.optBoolean("matchLighting", true)) LightingPreset.BALANCED.strength else 0f
                },
                blendStrength = if (rc.has("blendStrength")) {
                    rc.optDouble("blendStrength", 0.30).toFloat().coerceIn(0f, 1.5f)
                } else {
                    enumOrDefault(rc.optString("blendPreset"), BlendPreset.SUBTLE).strength
                },
                showDayCounterStamp = if (rc.has("showDayCounterStamp")) {
                    rc.optBoolean("showDayCounterStamp", false)
                } else {
                    enumOrDefault(rc.optString("dateStampStyle"), DateStampStyle.OFF) == DateStampStyle.DAY_COUNTER
                },
                showWeekCounterStamp = rc.optBoolean("showWeekCounterStamp", false),
                showMonthCounterStamp = rc.optBoolean("showMonthCounterStamp", false),
                showElapsedStamp = rc.optBoolean("showElapsedStamp", false),
                showDateStamp = if (rc.has("showDateStamp")) {
                    rc.optBoolean("showDateStamp", false)
                } else {
                    enumOrDefault(rc.optString("dateStampStyle"), DateStampStyle.OFF) == DateStampStyle.DATE
                },
                showTimeStamp = rc.optBoolean("showTimeStamp", false),
                showPhotoCounterStamp = rc.optBoolean("showPhotoCounterStamp", false),
                showProgressStamp = rc.optBoolean("showProgressStamp", false),
                trackerCardLayout = enumOrDefault(
                    rc.optString("trackerCardLayout"),
                    TrackerCardLayout.STACKED
                ),
                boomerang = rc.optBoolean("boomerang", false),
                highQuality = rc.optBoolean("highQuality", true)
            )
        } else RenderConfig()

        val photosArr = obj.optJSONArray("photos") ?: JSONArray()
        val photos = ArrayList<PhotoEntry>(photosArr.length())
        for (i in 0 until photosArr.length()) {
            photos.add(deserializePhoto(photosArr.getJSONObject(i)))
        }

        val seenArr = obj.optJSONArray("seenMediaStoreIds")
        val seenIds = if (seenArr != null) {
            buildSet {
                for (i in 0 until seenArr.length()) {
                    val v = seenArr.optLong(i, -1L)
                    if (v >= 0L) add(v)
                }
            }
        } else emptySet()

        return Project(
            id = obj.getString("id"),
            name = obj.getString("name"),
            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
            photos = photos,
            baseplatePhotoId = obj.optString("baseplatePhotoId").takeIf { it.isNotBlank() },
            standaloneBaseplate = obj.optJSONObject("standaloneBaseplate")?.let { deserializePhoto(it) },
            sortOrder = enumOrDefault(obj.optString("sortOrder"), SortOrder.REVERSE_CHRONOLOGICAL),
            renderConfig = renderConfig,
            seenMediaStoreIds = seenIds
        )
    }

    private fun serializePhoto(p: PhotoEntry): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("fileName", p.fileName)
        put("width", p.width)
        put("height", p.height)
        put("capturedAtMillis", p.capturedAtMillis)
        put("addedAtMillis", p.addedAtMillis)
        put("selectedFaceIndex", p.selectedFaceIndex)
        put("excluded", p.excluded)
        put("extraRotationDeg", p.extraRotationDeg)
        p.manualAlignment?.let { put("manualAlignment", serializeAlignment(it)) }
        p.manualLighting?.let { put("manualLighting", serializeLighting(it)) }
        put("faces", JSONArray().apply {
            p.faces.forEach { put(serializeFace(it)) }
        })
    }

    private fun deserializePhoto(obj: JSONObject): PhotoEntry {
        val facesArr = obj.optJSONArray("faces") ?: JSONArray()
        val faces = ArrayList<DetectedFace>(facesArr.length())
        for (i in 0 until facesArr.length()) {
            faces.add(deserializeFace(facesArr.getJSONObject(i)))
        }
        return PhotoEntry(
            id = obj.getString("id"),
            fileName = obj.getString("fileName"),
            width = obj.optInt("width", 1080),
            height = obj.optInt("height", 1080),
            capturedAtMillis = obj.optLong("capturedAtMillis", System.currentTimeMillis()),
            addedAtMillis = obj.optLong("addedAtMillis", System.currentTimeMillis()),
            faces = faces,
            selectedFaceIndex = obj.optInt("selectedFaceIndex", -1),
            manualAlignment = obj.optJSONObject("manualAlignment")?.let { deserializeAlignment(it) },
            manualLighting = obj.optJSONObject("manualLighting")?.let { deserializeLighting(it) },
            excluded = obj.optBoolean("excluded", false),
            extraRotationDeg = obj.optInt("extraRotationDeg", 0)
        )
    }

    private fun serializeLighting(l: LightingStats): JSONObject = JSONObject().apply {
        put("luma", l.meanLuma.toDouble())
        put("r", l.meanR.toDouble())
        put("g", l.meanG.toDouble())
        put("b", l.meanB.toDouble())
        if (l.lumaSpread > 0f) put("spread", l.lumaSpread.toDouble())
        if (l.sampledV2) put("v2", true)
    }

    private fun deserializeLighting(l: JSONObject): LightingStats = LightingStats(
        meanLuma = l.optDouble("luma", 0.5).toFloat(),
        meanR = l.optDouble("r", 0.5).toFloat(),
        meanG = l.optDouble("g", 0.5).toFloat(),
        meanB = l.optDouble("b", 0.5).toFloat(),
        lumaSpread = l.optDouble("spread", 0.0).toFloat().coerceAtLeast(0f),
        sampledV2 = l.optBoolean("v2", false)
    )

    private fun serializeFace(f: DetectedFace): JSONObject = JSONObject().apply {
        put("index", f.index)
        put("box", JSONObject().apply {
            put("l", f.box.left.toDouble())
            put("t", f.box.top.toDouble())
            put("r", f.box.right.toDouble())
            put("b", f.box.bottom.toDouble())
        })
        put("alignment", serializeAlignment(f.alignment))
        f.rawAlignment?.let { put("rawAlignment", serializeAlignment(it)) }
        put("lighting", serializeLighting(f.lighting))
        put("descriptor", JSONArray().apply { f.descriptor.forEach { put(it.toDouble()) } })
        put("leftOpen", f.leftEyeOpenProb.toDouble())
        put("rightOpen", f.rightEyeOpenProb.toDouble())
        put("smiling", f.smilingProb.toDouble())
        put("sharpness", f.sharpnessScore.toDouble())
        f.metrics?.let { put("metrics", serializeFaceMetrics(it)) }
    }

    private fun deserializeFace(obj: JSONObject): DetectedFace {
        val b = obj.getJSONObject("box")
        val l = obj.optJSONObject("lighting")
        val dArr = obj.optJSONArray("descriptor")
        val desc = FloatArray(dArr?.length() ?: 0) { i -> dArr!!.optDouble(i, 0.0).toFloat() }
        return DetectedFace(
            index = obj.optInt("index", 0),
            box = FaceBox(
                left = b.getDouble("l").toFloat(),
                top = b.getDouble("t").toFloat(),
                right = b.getDouble("r").toFloat(),
                bottom = b.getDouble("b").toFloat()
            ),
            alignment = deserializeAlignment(obj.getJSONObject("alignment")),
            lighting = l?.let { deserializeLighting(it) } ?: LightingStats(),
            descriptor = desc,
            leftEyeOpenProb = obj.optDouble("leftOpen", 1.0).toFloat(),
            rightEyeOpenProb = obj.optDouble("rightOpen", 1.0).toFloat(),
            smilingProb = obj.optDouble("smiling", 0.2).toFloat(),
            sharpnessScore = obj.optDouble("sharpness", 0.8).toFloat(),
            rawAlignment = obj.optJSONObject("rawAlignment")?.let { deserializeAlignment(it) },
            metrics = obj.optJSONObject("metrics")?.let { deserializeFaceMetrics(it) }
        )
    }

    private fun serializeFaceMetrics(m: FaceMetrics): JSONObject = JSONObject().apply {
        fun safeDouble(v: Float, fallback: Double = 0.0): Double =
            if (v.isFinite()) v.toDouble() else fallback

        put("mesh", m.has3DMesh)
        put("bonyPts", JSONArray().apply {
            m.bonyLandmarks.forEach { put(safeDouble(it)) }
        })
        put("myaw", safeDouble(m.meshYawDeg))
        put("mpitch", safeDouble(m.meshPitchDeg))
        put("nd", safeDouble(m.noseDepthRatio, 0.35))
        put("lEar", safeDouble(m.leftEyeAspectRatio, 0.28))
        put("rEar", safeDouble(m.rightEyeAspectRatio, 0.28))
        put("fSharp", safeDouble(m.faceSharpness, 0.75))
    }

    private fun deserializeFaceMetrics(obj: JSONObject): FaceMetrics? {
        val ptsArr = obj.optJSONArray("bonyPts") ?: return null
        val pts = FloatArray(ptsArr.length()) { i -> ptsArr.optDouble(i, 0.0).toFloat() }
        val hasMesh = obj.optBoolean("mesh", false) && pts.size >= FaceMetricsExtractor.BONY_FLOAT_COUNT
        return FaceMetrics(
            has3DMesh = hasMesh,
            bonyLandmarks = pts,
            meshYawDeg = obj.optDouble("myaw", 0.0).toFloat(),
            meshPitchDeg = obj.optDouble("mpitch", 0.0).toFloat(),
            noseDepthRatio = obj.optDouble("nd", 0.35).toFloat(),
            leftEyeAspectRatio = obj.optDouble("lEar", 0.28).toFloat(),
            rightEyeAspectRatio = obj.optDouble("rEar", 0.28).toFloat(),
            faceSharpness = obj.optDouble("fSharp", 0.75).toFloat()
        )
    }

    private fun serializeAlignment(a: FaceAlignment): JSONObject = JSONObject().apply {
        put("lx", a.leftEyeX.toDouble())
        put("ly", a.leftEyeY.toDouble())
        put("rx", a.rightEyeX.toDouble())
        put("ry", a.rightEyeY.toDouble())
        put("cx", a.eyeCenterX.toDouble())
        put("cy", a.eyeCenterY.toDouble())
        put("dist", a.effectiveEyeDist.toDouble())
        put("roll", a.rollDeg.toDouble())
        put("yaw", a.yawDeg.toDouble())
        put("pitch", a.pitchDeg.toDouble())
        put("mesh", a.used3DMesh)
        put("manual", a.isManual)
        put("refined", a.refinedToBaseplate)
        put("q", a.qualityScore.toDouble())
    }

    private fun deserializeAlignment(obj: JSONObject): FaceAlignment = FaceAlignment(
        leftEyeX = obj.getDouble("lx").toFloat(),
        leftEyeY = obj.getDouble("ly").toFloat(),
        rightEyeX = obj.getDouble("rx").toFloat(),
        rightEyeY = obj.getDouble("ry").toFloat(),
        eyeCenterX = obj.getDouble("cx").toFloat(),
        eyeCenterY = obj.getDouble("cy").toFloat(),
        effectiveEyeDist = obj.getDouble("dist").toFloat(),
        rollDeg = obj.getDouble("roll").toFloat(),
        yawDeg = obj.optDouble("yaw", 0.0).toFloat(),
        pitchDeg = obj.optDouble("pitch", 0.0).toFloat(),
        used3DMesh = obj.optBoolean("mesh", false),
        isManual = obj.optBoolean("manual", false),
        refinedToBaseplate = obj.optBoolean("refined", false),
        qualityScore = obj.optDouble("q", 1.0).toFloat()
    )

    private fun serializeExport(e: ExportedVideo): JSONObject = JSONObject().apply {
        put("id", e.id)
        put("projectId", e.projectId)
        put("projectName", e.projectName)
        put("fileName", e.fileName)
        put("thumbFileName", e.thumbFileName)
        put("createdAtMillis", e.createdAtMillis)
        put("durationMs", e.durationMs)
        put("frameCount", e.frameCount)
        put("fps", e.fps)
        put("width", e.width)
        put("height", e.height)
        put("fileSizeBytes", e.fileSizeBytes)
    }

    private fun deserializeExport(obj: JSONObject): ExportedVideo = ExportedVideo(
        id = obj.getString("id"),
        projectId = obj.getString("projectId"),
        projectName = obj.getString("projectName"),
        fileName = obj.getString("fileName"),
        thumbFileName = obj.getString("thumbFileName"),
        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
        durationMs = obj.optLong("durationMs", 0L),
        frameCount = obj.optInt("frameCount", 0),
        fps = obj.optInt("fps", 8),
        width = obj.optInt("width", 1080),
        height = obj.optInt("height", 1080),
        fileSizeBytes = obj.optLong("fileSizeBytes", 0L)
    )

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback

    companion object {
        /**
         * Returns bounding boxes of all OTHER detected faces in [entry] (excluding the selected
         * face and any overlapping duplicate of it), for masking during registration refinement.
         */
        internal fun extractOtherFaceBoxes(entry: PhotoEntry): List<FaceBox> {
            val active = entry.activeFace ?: return emptyList()
            if (entry.faces.size <= 1) return emptyList()
            return HybridFaceAnalyzer.filterOtherFaceBoxes(
                targetBox = active.box,
                allBoxes = entry.faces.map { it.box }
            )
        }

        /**
         * Preserves a user's previously selected face across re-analysis by matching the rebuilt
         * face box with highest IoU (> 0.35) to [previousSelectedBox], falling back to [fallbackIndex].
         */
        internal fun resolvePreservedFaceIndex(
            previousSelectedBox: FaceBox?,
            newFaces: List<DetectedFace>,
            fallbackIndex: Int
        ): Int {
            if (previousSelectedBox == null || newFaces.size <= 1) return fallbackIndex
            var bestIdx = -1
            var bestIoU = 0.35f
            newFaces.forEachIndexed { idx, face ->
                val iou = HybridFaceAnalyzer.boxIoU(previousSelectedBox, face.box)
                if (iou > bestIoU) {
                    bestIoU = iou
                    bestIdx = idx
                }
            }
            return if (bestIdx >= 0) bestIdx else fallbackIndex
        }
    }
}
