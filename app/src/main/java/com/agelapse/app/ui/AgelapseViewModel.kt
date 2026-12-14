package com.agelapse.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.agelapse.app.AgelapseApp
import com.agelapse.app.BuildConfig
import com.agelapse.app.data.AgelapseRepository
import com.agelapse.app.data.CameraRollScanner
import com.agelapse.app.data.MediaDeleteResolver
import com.agelapse.app.model.AppSettings
import com.agelapse.app.model.BatchCandidateGroup
import com.agelapse.app.model.CameraAspectRatio
import com.agelapse.app.model.CameraFlashMode
import com.agelapse.app.model.ExportedVideo
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.Project
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.model.ShootBatchCameraMode
import com.agelapse.app.model.SortOrder
import com.agelapse.app.model.ThemeMode
import com.agelapse.app.reminders.ReminderScheduler
import com.agelapse.app.render.VideoExporter
import com.agelapse.app.update.AppReleaseInfo
import com.agelapse.app.update.AppUpdateState
import com.agelapse.app.update.AppUpdater
import com.agelapse.app.update.ReleaseCheckResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

sealed interface AppRoute {
    data object Home : AppRoute
    data class PhotoInspector(val projectId: String, val photoId: String) : AppRoute
    data class PhotoPreview(val projectId: String, val photoIds: List<String>) : AppRoute
    data class CompareFrames(
        val projectId: String,
        val initialLeftPhotoId: String? = null,
        val initialRightPhotoId: String? = null
    ) : AppRoute
    data class TimelapseStudio(val projectId: String) : AppRoute
    data class GuidedCamera(val projectId: String) : AppRoute
    data class VideoPlayer(val videoId: String) : AppRoute
    data object CreatedVideos : AppRoute
    data object Settings : AppRoute
}

data class ProgressBanner(
    val label: String,
    val progress: Float // 0..1
)

data class ToastMessage(
    val id: Long,
    val text: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val durationMs: Long = if (actionLabel != null) 4500L else 2500L
)

data class UndoEntry(
    val id: Long,
    val label: String,
    val performUndo: suspend () -> String?
)

data class PendingDeleteDuds(
    val id: Long,
    val projectId: String,
    val uris: List<Uri>,
    val remainingUris: List<Uri> = emptyList(),
    val totalDeletedSoFar: Int = 0,
    val skippedUnresolvableCount: Int = 0,
    val autoPrompted: Boolean = false,
    val fromImport: Boolean = false
) {
    val totalPendingCount: Int get() = uris.size + remainingUris.size
}

sealed interface UpdateActionEvent {
    data class LaunchInstaller(val apkFile: File) : UpdateActionEvent
    data object RequestInstallPermission : UpdateActionEvent
}

private data class ExternalCameraSession(
    val projectId: String,
    val startedAtMillis: Long,
    val baselineMediaIds: Set<Long>
)

class AgelapseViewModel(application: Application) : AndroidViewModel(application) {

    val repository: AgelapseRepository = (application as AgelapseApp).repository

    val projects: StateFlow<List<Project>> = repository.projects
    val exports: StateFlow<List<ExportedVideo>> = repository.exports
    val settings: StateFlow<AppSettings> = repository.settings

    val activeProject: StateFlow<Project?> = combine(
        repository.projects,
        repository.activeProjectId
    ) { list, activeId ->
        list.find { it.id == activeId } ?: list.firstOrNull()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _routeStack = MutableStateFlow<List<AppRoute>>(listOf(AppRoute.Home))
    val currentRoute: StateFlow<AppRoute> = combine(_routeStack) { arr ->
        arr.first().lastOrNull() ?: AppRoute.Home
    }.stateIn(viewModelScope, SharingStarted.Eagerly, AppRoute.Home)

    private val _importBanner = MutableStateFlow<ProgressBanner?>(null)
    val importBanner: StateFlow<ProgressBanner?> = _importBanner.asStateFlow()

    private val _exportProgress = MutableStateFlow<Float?>(null)
    val exportProgress: StateFlow<Float?> = _exportProgress.asStateFlow()

    private val _updateState = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val updateState: StateFlow<AppUpdateState> = _updateState.asStateFlow()

    private val _updateEvents = MutableSharedFlow<UpdateActionEvent>(extraBufferCapacity = 2)
    val updateEvents: SharedFlow<UpdateActionEvent> = _updateEvents.asSharedFlow()

    private var updateJob: Job? = null
    private var isInitialized = false
    private val verifiedUpdateApkPaths = mutableSetOf<String>()

    data class StudioBookmark(
        val projectId: String,
        val photoId: String,
        val wasPlaying: Boolean = false
    )

    private var pendingStudioBookmark: StudioBookmark? = null

    fun saveStudioBookmark(projectId: String, photoId: String, wasPlaying: Boolean = false) {
        pendingStudioBookmark = StudioBookmark(projectId, photoId, wasPlaying)
    }

    fun consumeStudioBookmark(projectId: String): StudioBookmark? {
        val current = pendingStudioBookmark ?: return null
        if (current.projectId != projectId) return null
        pendingStudioBookmark = null
        return current
    }

    private val _hardwareShutterEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val hardwareShutterEvents: SharedFlow<Unit> = _hardwareShutterEvents.asSharedFlow()

    fun triggerHardwareShutter() {
        _hardwareShutterEvents.tryEmit(Unit)
    }

    private var pendingCameraSession: ExternalCameraSession? = null

    private val privateCameraBatch = PrivateCameraBatchController(getApplication<Application>().cacheDir)

    fun startPrivateCameraBatch(projectId: String, targetCount: Int): PrivateBatchStepResult.CaptureNext {
        return privateCameraBatch.start(projectId, targetCount)
    }

    fun onPrivateCameraShotResult(saved: Boolean): PrivateBatchStepResult {
        val step = privateCameraBatch.onShotResult(saved)
        if (step is PrivateBatchStepResult.ReadyToCommit) {
            commitCameraBatch(step.projectId, step.files) {
                runCatching { step.batchDir.deleteRecursively() }
            }
        }
        return step
    }

    fun cancelPrivateCameraBatch() {
        privateCameraBatch.cancelAndCleanup()
    }

    private val _pendingDeleteDuds = MutableStateFlow<PendingDeleteDuds?>(null)
    val pendingDeleteDuds: StateFlow<PendingDeleteDuds?> = _pendingDeleteDuds.asStateFlow()

    private val _batchCandidateGroups = MutableStateFlow<Map<String, BatchCandidateGroup>>(emptyMap())
    val batchCandidateGroups: StateFlow<Map<String, BatchCandidateGroup>> = _batchCandidateGroups.asStateFlow()

    private var deferredBatchDelete: DeferredBatchDelete? = null

    fun beginExternalCameraSession(projectId: String) {
        val ctx = getApplication<Application>()
        val baseline = CameraRollScanner.snapshotRecentCameraIds(ctx, limit = 60)
        pendingCameraSession = ExternalCameraSession(
            projectId = projectId,
            startedAtMillis = System.currentTimeMillis(),
            baselineMediaIds = baseline
        )
    }

    fun onAppResumed() {
        resumePendingUpdateInstallIfPermitted()
        if (isInitialized && (_updateState.value is AppUpdateState.Idle || _updateState.value is AppUpdateState.UpToDate)) {
            checkForUpdates(manual = false)
        }
        val session = pendingCameraSession ?: return
        pendingCameraSession = null
        // Ignore stale sessions if the user left the phone untouched for > 15 minutes
        if (System.currentTimeMillis() - session.startedAtMillis > 15L * 60L * 1000L) return
        catchExternalCameraSession(session)
    }

    private fun catchExternalCameraSession(session: ExternalCameraSession) {
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            if (!CameraRollScanner.hasMediaReadPermission(ctx)) {
                showToast("Allow photo access to import Shoot Batch photos automatically", durationMs = 3500L)
                return@launch
            }

            // Wait for Pixel Camera HDR+ to finish writing all shots in the batch
            delay(650L)
            var scan = CameraRollScanner.querySessionPhotos(ctx, session.startedAtMillis, session.baselineMediaIds)
            var lastReadyCount = scan.readyPhotos.size
            var stableChecks = 0
            var retries = 0
            while (retries < 5) {
                if (!scan.hasPendingPhotos && scan.readyPhotos.isNotEmpty() && stableChecks >= 1) {
                    break
                }
                if (!scan.hasPendingPhotos && scan.readyPhotos.isEmpty() && retries >= 2) {
                    break
                }
                delay(650L)
                retries++
                scan = CameraRollScanner.querySessionPhotos(ctx, session.startedAtMillis, session.baselineMediaIds)
                if (!scan.hasPendingPhotos && scan.readyPhotos.size == lastReadyCount) {
                    stableChecks++
                } else {
                    lastReadyCount = scan.readyPhotos.size
                    stableChecks = 0
                }
            }
            if (scan.readyPhotos.isEmpty()) return@launch

            val photos = scan.readyPhotos
            _importBanner.value = ProgressBanner(
                label = if (photos.size == 1) "Aligning photo from batch…"
                else "Ranking ${photos.size} batch shots against baseplate…",
                progress = 0.1f
            )
            val result = repository.commitExternalCameraSession(session.projectId, photos) { done, total ->
                _importBanner.value = ProgressBanner(
                    label = if (total == 1) "Aligning photo to baseplate…"
                    else "Scoring shot $done / $total against baseplate…",
                    progress = if (total > 0) done.toFloat() / total else 1f
                )
            }
            _importBanner.value = null

            val closeCount = result.candidateGroup?.candidates?.size ?: 0
            if (result.winner != null) {
                val msg = if (result.totalShots > 1) {
                    buildString {
                        append("Saved shot ${result.winningShotNumber} of ${result.totalShots} (${result.matchScorePercent}% match)")
                        if (closeCount > 1) append(" · $closeCount close")
                    }
                } else if (result.winner.activeAlignment != null) {
                    "Photo added from camera (${result.matchScorePercent}% match)"
                } else {
                    "Photo saved — tap to align manually"
                }
                showToast(msg, durationMs = 3500L)
            }

            val winnerId = result.winner?.id
            val updatedProject = repository.projects.value.find { it.id == session.projectId }
            val bpId = updatedProject?.activeBaseplate?.id
            val willOpenPreview = winnerId != null && settings.value.previewAddedPhotos && bpId != null && bpId != winnerId

            val group = result.candidateGroup
            if (willOpenPreview && winnerId != null) {
                if (group != null && group.candidates.size > 1) {
                    val groupsMap = mapOf(winnerId to group)
                    replaceBatchCandidateGroups(groupsMap)
                    deferredBatchDelete = if (result.rejectedSourceUris.isNotEmpty() && settings.value.offerTrashRejectedShots) {
                        DeferredBatchDelete(
                            projectId = session.projectId,
                            previewPhotoIds = setOf(winnerId),
                            fixedRejectedSourceUris = BatchDeletePlanner.extractFixedRejectedUris(
                                result.rejectedSourceUris,
                                groupsMap
                            ),
                            deferredGroupPhotoIds = setOf(winnerId),
                            fromImport = false
                        )
                    } else null
                } else {
                    deferredBatchDelete = null
                    repository.cleanupBatchStagingDir(group?.stagingDirPath)
                }
                navigateTo(AppRoute.PhotoPreview(session.projectId, listOf(winnerId)))
            } else {
                deferredBatchDelete = null
                repository.cleanupBatchStagingDir(group?.stagingDirPath)
            }

            if (deferredBatchDelete == null &&
                result.rejectedSourceUris.isNotEmpty() &&
                settings.value.offerTrashRejectedShots
            ) {
                queueDeleteDuds(
                    projectId = session.projectId,
                    rejectedSourceUris = result.rejectedSourceUris,
                    fromImport = false
                )
            }
        }
    }

    private fun replaceBatchCandidateGroups(next: Map<String, BatchCandidateGroup>) {
        val prev = _batchCandidateGroups.value
        for (old in prev.values) {
            if (next.values.none { it.stagingDirPath == old.stagingDirPath }) {
                repository.cleanupBatchStagingDir(old.stagingDirPath)
            }
        }
        _batchCandidateGroups.value = next
    }

    fun selectBatchCandidate(savedPhotoId: String, rankIndex: Int) {
        val group = _batchCandidateGroups.value[savedPhotoId] ?: return
        val chosen = group.candidates.getOrNull(rankIndex) ?: return
        if (rankIndex == group.selectedRankIndex) return
        viewModelScope.launch {
            val swapped = repository.swapBatchCandidate(group.projectId, savedPhotoId, chosen)
            if (swapped != null) {
                _batchCandidateGroups.value = _batchCandidateGroups.value + (
                    savedPhotoId to group.copy(selectedRankIndex = rankIndex)
                    )
                showToast(
                    "Using #${chosen.rank} (${chosen.scorePercent}% match · Shot ${chosen.originalShotNumber})",
                    durationMs = 2400L
                )
            }
        }
    }

    fun finalizeBatchPreview(photoIds: List<String>) {
        if (photoIds.isEmpty()) return
        val photoIdSet = photoIds.toSet()
        val current = _batchCandidateGroups.value
        val toFinish = photoIds.mapNotNull { id -> current[id]?.let { id to it } }.toMap()
        if (toFinish.isNotEmpty()) {
            _batchCandidateGroups.value = current - photoIdSet
        }

        val deferred = deferredBatchDelete
        if (deferred != null && deferred.previewPhotoIds.any { it in photoIdSet }) {
            deferredBatchDelete = null
            if (settings.value.offerTrashRejectedShots) {
                val finalRejected = BatchDeletePlanner.resolveFinalRejectedUris(deferred, toFinish)
                if (finalRejected.isNotEmpty()) {
                    queueDeleteDuds(
                        projectId = deferred.projectId,
                        rejectedSourceUris = finalRejected,
                        fromImport = deferred.fromImport
                    )
                }
            }
        }

        for (group in toFinish.values) {
            repository.cleanupBatchStagingDir(group.stagingDirPath)
        }
    }

    private fun queueDeleteDuds(
        projectId: String,
        rejectedSourceUris: List<String>,
        fromImport: Boolean
    ) {
        if (rejectedSourceUris.isEmpty() || !settings.value.offerTrashRejectedShots) return
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val resolved = withContext(Dispatchers.IO) {
                MediaDeleteResolver.resolveLocalMediaStoreUris(ctx, rejectedSourceUris)
            }
            if (resolved.localMediaUris.isEmpty()) {
                val msg = BatchDeletePlanner.formatDeleteResultMessage(
                    deletedFromDevice = 0,
                    skippedUnresolvable = resolved.skippedCount,
                    fromImport = fromImport
                )
                if (!msg.isNullOrBlank()) {
                    showToast(msg, durationMs = 4500L)
                }
                return@launch
            }
            val chunks = MediaDeleteResolver.chunkForDeletePrompt(resolved.localMediaUris)
            val firstChunk = chunks.first()
            val remaining = chunks.drop(1).flatten()
            _pendingDeleteDuds.value = PendingDeleteDuds(
                id = idCounter.getAndIncrement(),
                projectId = projectId,
                uris = firstChunk,
                remainingUris = remaining,
                totalDeletedSoFar = 0,
                skippedUnresolvableCount = resolved.skippedCount,
                autoPrompted = false,
                fromImport = fromImport
            )
        }
    }

    fun markDeleteDudsPrompted(requestId: Long) {
        val current = _pendingDeleteDuds.value ?: return
        if (current.id == requestId && !current.autoPrompted) {
            _pendingDeleteDuds.value = current.copy(autoPrompted = true)
        }
    }

    fun onDeleteDudsActivityResult(requestId: Long, approved: Boolean, fromAutoPrompt: Boolean) {
        val current = _pendingDeleteDuds.value ?: return
        if (current.id != requestId) return

        if (!approved) {
            if (fromAutoPrompt) {
                markDeleteDudsPrompted(requestId)
            } else {
                finishDeleteDuds(deletedCount = 0)
            }
            return
        }

        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val stillPresent = withContext(Dispatchers.IO) {
                MediaDeleteResolver.countExistingMediaUris(ctx, current.uris)
            }
            val deletedInChunk = (current.uris.size - stillPresent).coerceAtLeast(0)
            val totalDeleted = current.totalDeletedSoFar + deletedInChunk

            if (current.remainingUris.isNotEmpty()) {
                val nextChunk = current.remainingUris.take(MediaDeleteResolver.MAX_URIS_PER_DELETE_REQUEST)
                val nextRemaining = current.remainingUris.drop(nextChunk.size)
                _pendingDeleteDuds.value = PendingDeleteDuds(
                    id = idCounter.getAndIncrement(),
                    projectId = current.projectId,
                    uris = nextChunk,
                    remainingUris = nextRemaining,
                    totalDeletedSoFar = totalDeleted,
                    skippedUnresolvableCount = current.skippedUnresolvableCount,
                    autoPrompted = false,
                    fromImport = current.fromImport
                )
            } else {
                _pendingDeleteDuds.value = null
                val msg = BatchDeletePlanner.formatDeleteResultMessage(
                    deletedFromDevice = totalDeleted,
                    skippedUnresolvable = current.skippedUnresolvableCount,
                    fromImport = current.fromImport
                ) ?: if (stillPresent > 0) {
                    "Could not delete rejected shots from device storage"
                } else null
                if (!msg.isNullOrBlank()) {
                    showToast(
                        msg,
                        durationMs = if (current.skippedUnresolvableCount > 0 || stillPresent > 0) 4500L else 3000L
                    )
                }
            }
        }
    }

    fun finishDeleteDuds(deletedCount: Int = 0, errorMessage: String? = null) {
        val prev = _pendingDeleteDuds.value
        _pendingDeleteDuds.value = null
        when {
            !errorMessage.isNullOrBlank() -> showToast(errorMessage, durationMs = 4000L)
            deletedCount > 0 -> {
                val msg = BatchDeletePlanner.formatDeleteResultMessage(
                    deletedFromDevice = deletedCount,
                    skippedUnresolvable = prev?.skippedUnresolvableCount ?: 0,
                    fromImport = prev?.fromImport ?: false
                )
                if (!msg.isNullOrBlank()) {
                    showToast(msg, durationMs = 3000L)
                }
            }
        }
    }

    private val idCounter = AtomicLong(1L)

    private val _activeToast = MutableStateFlow<ToastMessage?>(null)
    val activeToast: StateFlow<ToastMessage?> = _activeToast.asStateFlow()

    private val _undoStack = MutableStateFlow<List<UndoEntry>>(emptyList())
    val canUndo: StateFlow<Boolean> = _undoStack
        .map { it.isNotEmpty() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val latestUndoLabel: StateFlow<String?> = _undoStack
        .map { it.lastOrNull()?.label }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    fun dismissToast() {
        _activeToast.value = null
    }

    private fun showToast(
        text: String,
        actionLabel: String? = null,
        onAction: (() -> Unit)? = null,
        durationMs: Long = if (actionLabel != null) 4500L else 2500L
    ) {
        _activeToast.value = ToastMessage(
            id = idCounter.getAndIncrement(),
            text = text,
            actionLabel = actionLabel,
            onAction = onAction,
            durationMs = durationMs
        )
    }

    private fun pushUndoAndShowToast(
        toastText: String,
        undoLabel: String,
        performUndo: suspend () -> String?
    ) {
        val entryId = idCounter.getAndIncrement()
        val entry = UndoEntry(id = entryId, label = undoLabel, performUndo = performUndo)
        _undoStack.value = (_undoStack.value + entry).takeLast(MAX_UNDO_STACK)
        showToast(
            text = toastText,
            actionLabel = "Undo",
            onAction = { undoById(entryId) },
            durationMs = 4500L
        )
    }

    fun undoLastAction() {
        val top = _undoStack.value.lastOrNull() ?: return
        undoById(top.id)
    }

    private fun undoById(entryId: Long) {
        val stack = _undoStack.value
        val entry = stack.find { it.id == entryId } ?: return
        _undoStack.value = stack.filterNot { it.id == entryId }
        dismissToast()
        viewModelScope.launch {
            val resultMsg = entry.performUndo()
            if (!resultMsg.isNullOrBlank()) {
                showToast(resultMsg, durationMs = 2200L)
            }
        }
    }

    companion object {
        const val MAX_UNDO_STACK = 15
    }

    init {
        viewModelScope.launch {
            repository.initialize()
            isInitialized = true
            withContext(Dispatchers.IO) {
                AppUpdater.cleanupStaleApks(getApplication(), BuildConfig.VERSION_NAME)
            }
            checkForUpdates(manual = false)
        }
    }

    fun navigateTo(route: AppRoute) {
        _routeStack.value = _routeStack.value + route
    }

    fun navigateReplace(route: AppRoute) {
        val stack = _routeStack.value
        _routeStack.value = if (stack.size > 1) stack.dropLast(1) + route else listOf(AppRoute.Home, route)
    }

    fun navigateBack(): Boolean {
        val stack = _routeStack.value
        return if (stack.size > 1) {
            _routeStack.value = stack.dropLast(1)
            true
        } else {
            false
        }
    }

    fun navigateHome() {
        _routeStack.value = listOf(AppRoute.Home)
    }

    fun selectProject(projectId: String) {
        viewModelScope.launch {
            repository.selectProject(projectId)
            navigateHome()
        }
    }

    fun createProject(name: String) {
        viewModelScope.launch {
            val created = repository.createProject(name)
            navigateHome()
            showToast("Created \"${created.name}\"")
        }
    }

    fun renameProject(projectId: String, newName: String) {
        viewModelScope.launch {
            val oldName = repository.projects.value.find { it.id == projectId }?.name
            repository.renameProject(projectId, newName)
            if (oldName != null && oldName != newName.trim()) {
                pushUndoAndShowToast(
                    toastText = "Renamed project",
                    undoLabel = "Undo rename"
                ) {
                    repository.renameProject(projectId, oldName)
                    "Restored name \"$oldName\""
                }
            } else {
                showToast("Renamed project")
            }
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            val snapshot = repository.deleteProject(projectId)
            navigateHome()
            if (snapshot != null) {
                pushUndoAndShowToast(
                    toastText = "Deleted \"${snapshot.project.name}\"",
                    undoLabel = "Undo delete \"${snapshot.project.name}\""
                ) {
                    if (repository.restoreDeletedProject(snapshot)) {
                        navigateHome()
                        "Restored \"${snapshot.project.name}\""
                    } else null
                }
            }
        }
    }

    fun updateSortOrder(projectId: String, sortOrder: SortOrder) {
        viewModelScope.launch {
            repository.updateSortOrder(projectId, sortOrder)
        }
    }

    fun updateRenderConfig(projectId: String, config: RenderConfig) {
        viewModelScope.launch {
            repository.updateRenderConfig(projectId, config)
        }
    }

    fun importUris(projectId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Analyzing 0 / ${uris.size} photos…", 0f)
            val summary = repository.importPhotos(projectId, uris) { done, total ->
                _importBanner.value = ProgressBanner(
                    label = "Analyzing $done / $total photos…",
                    progress = if (total > 0) done.toFloat() / total else 1f
                )
            }
            _importBanner.value = null
            val msg = buildString {
                if (summary.addedCount == 0) {
                    append("No photos imported")
                    if (summary.failedCount > 0) append(" · ${summary.failedCount} failed to decode")
                } else {
                    append("Added ${summary.addedCount}")
                    if (summary.mergedCount > 0 || summary.failedCount > 0) {
                        append(" of ${summary.totalInputCount}")
                    } else {
                        append(if (summary.addedCount == 1) " photo" else " photos")
                    }
                    if (summary.mergedCount > 0) {
                        append(" · ${summary.mergedCount} merged same-day")
                    }
                    if (summary.failedCount > 0) {
                        append(" · ${summary.failedCount} failed")
                    }
                    if (summary.undatedKeptCount > 0) {
                        append(" · ${summary.undatedKeptCount} undated kept")
                    }
                }
            }
            showToast(msg, durationMs = 4500L)
            // Open ignorable Photo Preview Mode comparing each added photo against the Baseplate
            val updatedProject = repository.projects.value.find { it.id == projectId }
            val bpId = updatedProject?.activeBaseplate?.id
            val previewIds = summary.addedPhotoIds.filter { it != bpId }
            val willOpenPreview = settings.value.previewAddedPhotos && bpId != null && previewIds.isNotEmpty()
            val relevantGroups = if (willOpenPreview) {
                summary.candidateGroups
                    .filter { it.savedPhotoId in previewIds && it.candidates.size > 1 }
                    .associateBy { it.savedPhotoId }
            } else emptyMap()

            if (willOpenPreview) {
                val unusedGroups = summary.candidateGroups.filter { it.savedPhotoId !in relevantGroups }
                unusedGroups.forEach { repository.cleanupBatchStagingDir(it.stagingDirPath) }
                if (relevantGroups.isNotEmpty()) {
                    replaceBatchCandidateGroups(relevantGroups)
                    deferredBatchDelete = if (summary.rejectedSourceUris.isNotEmpty() && settings.value.offerTrashRejectedShots) {
                        DeferredBatchDelete(
                            projectId = projectId,
                            previewPhotoIds = previewIds.toSet(),
                            fixedRejectedSourceUris = BatchDeletePlanner.extractFixedRejectedUris(
                                summary.rejectedSourceUris,
                                relevantGroups
                            ),
                            deferredGroupPhotoIds = relevantGroups.keys,
                            fromImport = true
                        )
                    } else null
                } else {
                    deferredBatchDelete = null
                }
                navigateTo(AppRoute.PhotoPreview(projectId, previewIds))
            } else {
                deferredBatchDelete = null
                summary.candidateGroups.forEach { repository.cleanupBatchStagingDir(it.stagingDirPath) }
            }

            if (deferredBatchDelete == null &&
                summary.rejectedSourceUris.isNotEmpty() &&
                settings.value.offerTrashRejectedShots
            ) {
                queueDeleteDuds(
                    projectId = projectId,
                    rejectedSourceUris = summary.rejectedSourceUris,
                    fromImport = true
                )
            }
        }
    }

    fun commitCameraBatch(projectId: String, tempFiles: List<File>, onComplete: () -> Unit = {}) {
        if (tempFiles.isEmpty()) {
            onComplete()
            return
        }
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Ranking ${tempFiles.size} batch shots against baseplate…", 0.1f)
            val result = repository.commitCameraBatch(projectId, tempFiles) { done, total ->
                _importBanner.value = ProgressBanner(
                    label = "Scoring shot $done / $total against baseplate…",
                    progress = if (total > 0) done.toFloat() / total else 1f
                )
            }
            _importBanner.value = null
            val closeCount = result.candidateGroup?.candidates?.size ?: 0
            if (result.winner != null) {
                val msg = if (result.totalShots > 1) {
                    buildString {
                        append("Saved shot ${result.winningShotNumber} of ${result.totalShots} (${result.matchScorePercent}% match)")
                        if (closeCount > 1) append(" · $closeCount close")
                    }
                } else if (result.winner.activeAlignment != null) {
                    "Photo captured and aligned (${result.matchScorePercent}% match)"
                } else {
                    "Photo saved — tap to align manually"
                }
                showToast(msg, durationMs = 3500L)
            }
            onComplete()
            val winnerId = result.winner?.id
            val updatedProject = repository.projects.value.find { it.id == projectId }
            val bpId = updatedProject?.activeBaseplate?.id
            val group = result.candidateGroup
            if (winnerId != null && settings.value.previewAddedPhotos && bpId != null && bpId != winnerId) {
                if (group != null && group.candidates.size > 1) {
                    replaceBatchCandidateGroups(mapOf(winnerId to group))
                } else {
                    repository.cleanupBatchStagingDir(group?.stagingDirPath)
                }
                navigateTo(AppRoute.PhotoPreview(projectId, listOf(winnerId)))
            } else {
                repository.cleanupBatchStagingDir(group?.stagingDirPath)
            }
        }
    }

    fun setBaseplatePhoto(projectId: String, photoId: String) {
        viewModelScope.launch {
            val snapshot = repository.setBaseplatePhoto(projectId, photoId)
            if (snapshot != null) {
                pushUndoAndShowToast(
                    toastText = "Updated project baseplate",
                    undoLabel = "Undo baseplate change"
                ) {
                    if (repository.restoreBaseplate(snapshot)) "Restored previous baseplate" else null
                }
            } else {
                showToast("Updated project baseplate")
            }
        }
    }

    fun importStandaloneBaseplate(projectId: String, uri: Uri) {
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Analyzing baseplate…", 0.5f)
            val (entry, snapshot) = repository.importStandaloneBaseplate(projectId, uri)
            _importBanner.value = null
            if (entry != null && snapshot != null) {
                pushUndoAndShowToast(
                    toastText = "Standalone baseplate set",
                    undoLabel = "Undo standalone baseplate"
                ) {
                    if (repository.restoreBaseplate(snapshot)) "Restored previous baseplate" else null
                }
            } else {
                showToast("No face found in selected baseplate photo")
            }
        }
    }

    fun clearStandaloneBaseplate(projectId: String) {
        viewModelScope.launch {
            val snapshot = repository.clearStandaloneBaseplate(projectId)
            if (snapshot != null) {
                pushUndoAndShowToast(
                    toastText = "Reverted baseplate to timeline photo",
                    undoLabel = "Undo clear baseplate"
                ) {
                    if (repository.restoreBaseplate(snapshot)) "Restored standalone baseplate" else null
                }
            } else {
                showToast("Reverted baseplate to timeline photo")
            }
        }
    }

    fun setSmartDailyImportBatching(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(smartDailyImportBatching = enabled) }
        }
    }

    fun setDayStartHour(hour: Int) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(dayStartHour = hour.coerceIn(0, 11)) }
        }
    }

    fun setPreviewAddedPhotos(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(previewAddedPhotos = enabled) }
            if (!enabled) {
                showToast("Auto preview turned off (re-enable in Settings)", durationMs = 3000L)
            }
        }
    }

    fun resetBatchTrackRecord() {
        viewModelScope.launch {
            val previousHistory = repository.settings.value.batchWinHistory
            repository.updateSettings { it.copy(batchWinHistory = emptyList()) }
            if (previousHistory.isNotEmpty()) {
                pushUndoAndShowToast(
                    toastText = "Batch track record reset",
                    undoLabel = "Undo track record reset"
                ) {
                    repository.updateSettings { it.copy(batchWinHistory = previousHistory) }
                    "Restored batch track record"
                }
            } else {
                showToast("Batch track record reset")
            }
        }
    }

    fun selectFace(projectId: String, photoId: String, faceIndex: Int) {
        viewModelScope.launch {
            repository.selectFaceForPhoto(projectId, photoId, faceIndex)
        }
    }

    fun matchFaceAcrossProject(projectId: String, referencePhotoId: String) {
        viewModelScope.launch {
            val previousIndices = repository.matchFaceAcrossProject(projectId, referencePhotoId)
            if (previousIndices.isNotEmpty()) {
                pushUndoAndShowToast(
                    toastText = "Matched face across ${previousIndices.size} photos",
                    undoLabel = "Undo face match (${previousIndices.size})"
                ) {
                    repository.restoreSelectedFaces(projectId, previousIndices)
                    "Restored previous face selections"
                }
            } else {
                showToast("All multi-face photos already match this face")
            }
        }
    }

    fun setManualAlignment(projectId: String, photoId: String, alignment: FaceAlignment?) {
        viewModelScope.launch {
            val (ok, previous) = repository.setManualAlignment(projectId, photoId, alignment)
            val label = if (alignment != null) "Manual alignment saved" else "Reset to automatic 3D alignment"
            if (ok && previous != alignment) {
                pushUndoAndShowToast(
                    toastText = label,
                    undoLabel = if (alignment == null) "Undo reset alignment" else "Undo manual alignment"
                ) {
                    repository.setManualAlignment(projectId, photoId, previous)
                    "Restored previous alignment"
                }
            } else {
                showToast(label)
            }
        }
    }

    fun setPhotosExcluded(projectId: String, photoIds: Set<String>, excluded: Boolean) {
        viewModelScope.launch {
            val previousStates = repository.setPhotoExcluded(projectId, photoIds, excluded)
            if (previousStates.isNotEmpty()) {
                val n = previousStates.size
                val verb = if (excluded) "Hidden" else "Included"
                val noun = if (n == 1) "photo" else "$n photos"
                pushUndoAndShowToast(
                    toastText = "$verb $noun",
                    undoLabel = "Undo ${verb.lowercase()} $noun"
                ) {
                    repository.restorePhotoExcluded(projectId, previousStates)
                    if (excluded) "Restored $noun to timelapse" else "Re-hid $noun"
                }
            }
        }
    }

    fun updatePhotoDate(projectId: String, photoId: String, newMillis: Long) {
        viewModelScope.launch {
            val previousMillis = repository.updatePhotoDate(projectId, photoId, newMillis)
            if (previousMillis != null && previousMillis != newMillis) {
                pushUndoAndShowToast(
                    toastText = "Updated photo date",
                    undoLabel = "Undo date change"
                ) {
                    repository.updatePhotoDate(projectId, photoId, previousMillis)
                    "Restored previous photo date"
                }
            } else {
                showToast("Updated photo date")
            }
        }
    }

    fun rotatePhoto90(projectId: String, photoId: String) {
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Rotating and re-aligning…", 0.5f)
            repository.rotatePhoto90(projectId, photoId)
            _importBanner.value = null
        }
    }

    fun reanalyzeProject(projectId: String) {
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Re-aligning project…", 0f)
            repository.reanalyzeProject(projectId) { done, total ->
                _importBanner.value = ProgressBanner(
                    label = "Re-aligning $done / $total…",
                    progress = if (total > 0) done.toFloat() / total else 1f
                )
            }
            _importBanner.value = null
            showToast("Re-aligned all photos with 3D face mesh")
        }
    }

    fun deletePhotos(projectId: String, photoIds: Set<String>) {
        viewModelScope.launch {
            val snapshot = repository.deletePhotos(projectId, photoIds) ?: return@launch
            val n = snapshot.photos.size
            val text = if (n == 1) "Deleted photo" else "Deleted $n photos"
            pushUndoAndShowToast(
                toastText = text,
                undoLabel = if (n == 1) "Undo delete photo" else "Undo delete $n photos"
            ) {
                val restored = repository.restoreDeletedPhotos(snapshot)
                if (restored > 0) {
                    if (restored == 1) "Restored photo" else "Restored $restored photos"
                } else null
            }
        }
    }

    fun exportTimelapse(project: Project) {
        if (_exportProgress.value != null) return
        viewModelScope.launch {
            _exportProgress.value = 0f
            try {
                val exported = VideoExporter.exportProjectVideo(repository, project) { p ->
                    _exportProgress.value = p
                }
                _exportProgress.value = null
                navigateReplace(AppRoute.VideoPlayer(exported.id))
            } catch (t: Throwable) {
                _exportProgress.value = null
                showToast("Export failed: ${t.message ?: "unknown error"}", durationMs = 4000L)
            }
        }
    }

    fun saveVideoToGallery(video: ExportedVideo) {
        viewModelScope.launch {
            val file = repository.exportVideoFile(video.fileName)
            val uri = VideoExporter.saveToGallery(getApplication(), file, video.projectName)
            showToast(
                if (uri != null) "Saved to Movies/Agelapse" else "Could not save video to gallery"
            )
        }
    }

    fun deleteExportedVideo(videoId: String, goBack: Boolean = false) {
        viewModelScope.launch {
            val snapshot = repository.deleteExportedVideo(videoId)
            if (goBack) navigateBack()
            if (snapshot != null) {
                pushUndoAndShowToast(
                    toastText = "Video deleted",
                    undoLabel = "Undo delete video"
                ) {
                    if (repository.restoreDeletedVideo(snapshot)) "Restored video" else null
                }
            }
        }
    }

    fun toggleAlignedThumbnails() {
        viewModelScope.launch {
            repository.updateSettings { it.copy(showAlignedThumbnails = !it.showAlignedThumbnails) }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(themeMode = mode) }
        }
    }

    fun updateReminder(enabled: Boolean, hour: Int, minute: Int) {
        viewModelScope.launch {
            repository.updateSettings {
                it.copy(reminderEnabled = enabled, reminderHour = hour, reminderMinute = minute)
            }
            val ctx = getApplication<Application>()
            if (enabled) {
                ReminderScheduler.scheduleDaily(ctx, hour, minute)
                showToast("Daily reminder set for %02d:%02d".format(hour, minute))
            } else {
                ReminderScheduler.cancel(ctx)
                showToast("Daily reminder turned off")
            }
        }
    }

    fun setDefaultGhostOpacity(opacity: Float) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(defaultGhostOpacity = opacity.coerceIn(0.1f, 0.8f)) }
        }
    }

    fun setCameraGhostEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(showCameraGhost = enabled) }
        }
    }

    fun setCameraGuideEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(showCameraGuide = enabled) }
        }
    }

    fun setCameraAspectRatio(ratio: CameraAspectRatio) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraAspectRatio = ratio) }
        }
    }

    fun setCameraUseFront(useFront: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraUseFront = useFront) }
        }
    }

    fun setCameraMirrorFrontPhoto(mirror: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraMirrorFrontPhoto = mirror) }
        }
    }

    fun setCameraFlashMode(mode: CameraFlashMode) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraFlashMode = mode) }
        }
    }

    fun setCameraPreferHdr(preferHdr: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraPreferHdr = preferHdr) }
        }
    }

    fun setCameraGhostScale(scale: Float) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(cameraGhostScale = scale.coerceIn(0.7f, 1.4f)) }
        }
    }

    fun setUseNativeCameraByDefault(enabled: Boolean) {
        setShootBatchCameraMode(
            if (enabled) ShootBatchCameraMode.NATIVE_GALLERY else ShootBatchCameraMode.BUILT_IN
        )
    }

    fun setShootBatchCameraMode(mode: ShootBatchCameraMode) {
        viewModelScope.launch {
            repository.updateSettings {
                it.copy(
                    shootBatchCameraMode = mode,
                    useNativeCameraByDefault = mode != ShootBatchCameraMode.BUILT_IN
                )
            }
        }
    }

    fun setOfferTrashRejectedShots(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(offerTrashRejectedShots = enabled) }
            if (!enabled) {
                _pendingDeleteDuds.value = null
                deferredBatchDelete = null
            }
        }
    }

    fun exportProjectBackup(projectId: String, onReady: (File) -> Unit) {
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Creating project backup…", 0.5f)
            val file = repository.exportProjectBackupZip(projectId)
            _importBanner.value = null
            if (file != null) {
                onReady(file)
            } else {
                showToast("Could not create backup")
            }
        }
    }

    fun importProjectBackup(uri: Uri) {
        viewModelScope.launch {
            _importBanner.value = ProgressBanner("Restoring project backup…", 0.5f)
            val project = repository.importProjectBackupZip(uri)
            _importBanner.value = null
            if (project != null) {
                showToast("Restored \"${project.name}\" (${project.photos.size} photos)", durationMs = 3500L)
                navigateHome()
            } else {
                showToast("Invalid Agelapse backup file")
            }
        }
    }

    fun setAutoCheckUpdates(enabled: Boolean) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(autoCheckUpdates = enabled) }
            if (enabled) {
                checkForUpdates(manual = false)
            }
        }
    }

    fun checkForUpdates(manual: Boolean) {
        val current = _updateState.value
        if (current is AppUpdateState.Checking ||
            current is AppUpdateState.Downloading ||
            current is AppUpdateState.Verifying
        ) {
            return
        }
        val s = settings.value
        if (!manual && !AppUpdater.shouldAutoCheck(s.autoCheckUpdates, s.lastUpdateCheckMillis)) {
            return
        }

        viewModelScope.launch {
            if (manual) {
                _updateState.value = AppUpdateState.Checking
            }
            val result = AppUpdater.checkForUpdate(BuildConfig.VERSION_NAME)
            val now = System.currentTimeMillis()
            when (result) {
                is ReleaseCheckResult.UpdateAvailable -> {
                    repository.updateSettings { it.copy(lastUpdateCheckMillis = now) }
                    val cached = AppUpdater.cachedApkFile(getApplication(), result.release)
                    val nextState = if (cached.exists() && cached.length() > 0L) {
                        if (AppUpdater.canRequestPackageInstalls(getApplication())) {
                            AppUpdateState.ReadyToInstall(result.release, cached)
                        } else {
                            AppUpdateState.NeedsInstallPermission(result.release, cached)
                        }
                    } else {
                        AppUpdateState.Available(result.release)
                    }
                    _updateState.value = nextState
                }
                ReleaseCheckResult.UpToDate -> {
                    repository.updateSettings { it.copy(lastUpdateCheckMillis = now) }
                    _updateState.value = if (manual) {
                        AppUpdateState.UpToDate(BuildConfig.VERSION_NAME)
                    } else {
                        AppUpdateState.Idle
                    }
                }
                is ReleaseCheckResult.Failure -> {
                    if (manual) {
                        _updateState.value = AppUpdateState.Error(result.message)
                    } else {
                        _updateState.value = AppUpdateState.Idle
                    }
                }
            }
        }
    }

    fun startUpdateDownload(release: AppReleaseInfo) {
        if (updateJob?.isActive == true) return
        val ctx = getApplication<Application>()
        updateJob = viewModelScope.launch {
            _updateState.value = AppUpdateState.Downloading(
                release = release,
                downloadedBytes = 0L,
                totalBytes = release.asset.sizeBytes
            )
            try {
                val apkFile = AppUpdater.downloadAndVerifyApk(
                    context = ctx,
                    release = release,
                    currentVersionName = BuildConfig.VERSION_NAME,
                    currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    onProgress = { downloaded, total ->
                        _updateState.value = AppUpdateState.Downloading(
                            release = release,
                            downloadedBytes = downloaded,
                            totalBytes = total
                        )
                    },
                    onVerifying = {
                        _updateState.value = AppUpdateState.Verifying(release)
                    }
                )
                verifiedUpdateApkPaths.add(apkFile.absolutePath)
                proceedToInstall(release, apkFile)
            } catch (_: CancellationException) {
                _updateState.value = AppUpdateState.Available(release)
            } catch (e: Exception) {
                _updateState.value = AppUpdateState.Error(
                    message = e.message ?: "Update download failed",
                    release = release
                )
            }
        }
    }

    fun cancelUpdateDownload() {
        updateJob?.cancel()
        updateJob = null
    }

    fun installDownloadedUpdate() {
        val state = _updateState.value
        val (release, apkFile) = when (state) {
            is AppUpdateState.ReadyToInstall -> state.release to state.apkFile
            is AppUpdateState.NeedsInstallPermission -> state.release to state.apkFile
            else -> return
        }
        if (!apkFile.exists() || apkFile.length() <= 0L || apkFile.absolutePath !in verifiedUpdateApkPaths) {
            startUpdateDownload(release)
            return
        }
        proceedToInstall(release, apkFile)
    }

    fun dismissUpdateBanner() {
        val state = _updateState.value
        val tag = when (state) {
            is AppUpdateState.Available -> state.release.tagName
            is AppUpdateState.ReadyToInstall -> state.release.tagName
            is AppUpdateState.NeedsInstallPermission -> state.release.tagName
            is AppUpdateState.Error -> state.release?.tagName
            else -> null
        }
        if (state is AppUpdateState.Error) {
            _updateState.value = state.release?.let { AppUpdateState.Available(it) } ?: AppUpdateState.Idle
        }
        if (tag != null) {
            viewModelScope.launch {
                repository.updateSettings { it.copy(dismissedUpdateTag = tag) }
            }
        }
    }

    fun onInstallPermissionSettingsReturned() {
        resumePendingUpdateInstallIfPermitted()
    }

    fun onUpdateInstallLaunchFailed(message: String) {
        showToast(message, durationMs = 3500L)
    }

    private fun proceedToInstall(release: AppReleaseInfo, apkFile: File) {
        val ctx = getApplication<Application>()
        if (AppUpdater.canRequestPackageInstalls(ctx)) {
            _updateState.value = AppUpdateState.ReadyToInstall(release, apkFile)
            _updateEvents.tryEmit(UpdateActionEvent.LaunchInstaller(apkFile))
        } else {
            _updateState.value = AppUpdateState.NeedsInstallPermission(release, apkFile)
            showToast("Enable \"Allow from this source\" to finish updating", durationMs = 4000L)
            _updateEvents.tryEmit(UpdateActionEvent.RequestInstallPermission)
        }
    }

    private fun resumePendingUpdateInstallIfPermitted() {
        val state = _updateState.value as? AppUpdateState.NeedsInstallPermission ?: return
        val ctx = getApplication<Application>()
        if (AppUpdater.canRequestPackageInstalls(ctx) && state.apkFile.exists()) {
            installDownloadedUpdate()
        }
    }
}
