package com.agelapse.app.ui.screens

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Face
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.agelapse.app.R
import com.agelapse.app.alignment.BatchAdvisor
import com.agelapse.app.data.CameraRollScanner
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Project
import com.agelapse.app.model.ShootBatchCameraMode
import com.agelapse.app.model.SortOrder
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.PendingDeleteDuds
import com.agelapse.app.ui.PrivateBatchStepResult
import com.agelapse.app.ui.components.PhotoGridThumbnail
import com.agelapse.app.ui.theme.AmberNotice
import com.agelapse.app.update.AppUpdateState
import com.agelapse.app.update.AppUpdater
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ProjectHomeScreen(viewModel: AgelapseViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val projects by viewModel.projects.collectAsState()
    val project by viewModel.activeProject.collectAsState()
    val exports by viewModel.exports.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val importBanner by viewModel.importBanner.collectAsState()
    val pendingDeleteDuds by viewModel.pendingDeleteDuds.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val latestUndoLabel by viewModel.latestUndoLabel.collectAsState()

    var showOverflowMenu by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var showDeleteProjectDialog by remember { mutableStateOf(false) }
    var selectedPhotoIds by remember { mutableStateOf(setOf<String>()) }
    var pendingCameraLaunchProjectId by remember { mutableStateOf<String?>(null) }
    var pendingPrivateCapture by remember { mutableStateOf<Pair<File, String>?>(null) }

    val inSelectionMode = selectedPhotoIds.isNotEmpty()

    val privateCameraLauncher = rememberLauncherForActivityResult(
        contract = PrivateImageCaptureContract()
    ) { saved ->
        when (val step = viewModel.onPrivateCameraShotResult(saved)) {
            is PrivateBatchStepResult.CaptureNext -> {
                val targetProjectId = project?.id
                if (targetProjectId != null) {
                    pendingPrivateCapture = step.outputFile to targetProjectId
                } else {
                    viewModel.cancelPrivateCameraBatch()
                }
            }
            is PrivateBatchStepResult.ReadyToCommit,
            PrivateBatchStepResult.Cancelled -> Unit
        }
    }

    LaunchedEffect(pendingPrivateCapture) {
        val (file, fallbackProjectId) = pendingPrivateCapture ?: return@LaunchedEffect
        pendingPrivateCapture = null
        val launched = runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            privateCameraLauncher.launch(
                PrivateCaptureRequest(
                    outputUri = uri,
                    preferFrontCamera = settings.cameraUseFront
                )
            )
            true
        }.getOrDefault(false)
        if (!launched) {
            viewModel.cancelPrivateCameraBatch()
            viewModel.navigateTo(AppRoute.GuidedCamera(fallbackProjectId))
        }
    }

    fun launchNativeCameraApp(targetProjectId: String) {
        viewModel.beginExternalCameraSession(targetProjectId)
        val launched = runCatching {
            val intent = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (!launched) {
            viewModel.navigateTo(AppRoute.GuidedCamera(targetProjectId))
        }
    }

    val mediaPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        val pendingId = pendingCameraLaunchProjectId
        pendingCameraLaunchProjectId = null
        if (pendingId != null) {
            launchNativeCameraApp(pendingId)
        }
    }

    val deleteDudsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val current = viewModel.pendingDeleteDuds.value ?: return@rememberLauncherForActivityResult
        viewModel.onDeleteDudsActivityResult(
            requestId = current.id,
            approved = result.resultCode == Activity.RESULT_OK,
            fromAutoPrompt = false
        )
    }

    fun requestDeleteRejected(prompt: PendingDeleteDuds) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && prompt.uris.isNotEmpty()) {
            runCatching {
                val pi = MediaStore.createDeleteRequest(context.contentResolver, prompt.uris)
                deleteDudsLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            }.onFailure { err ->
                viewModel.finishDeleteDuds(0, "Could not delete rejected shots: ${err.message ?: "error"}")
            }
        } else {
            viewModel.finishDeleteDuds(0)
        }
    }

    fun triggerPrimaryCamera(targetProjectId: String) {
        when (settings.shootBatchCameraMode) {
            ShootBatchCameraMode.NATIVE_PRIVATE -> {
                val rec = BatchAdvisor.recommendBatchSize(settings.batchWinHistory)
                val first = viewModel.startPrivateCameraBatch(targetProjectId, targetCount = rec)
                pendingPrivateCapture = first.outputFile to targetProjectId
            }
            ShootBatchCameraMode.NATIVE_GALLERY -> {
                if (CameraRollScanner.hasMediaReadPermission(context)) {
                    launchNativeCameraApp(targetProjectId)
                } else {
                    pendingCameraLaunchProjectId = targetProjectId
                    mediaPermissionLauncher.launch(CameraRollScanner.mediaReadPermission())
                }
            }
            ShootBatchCameraMode.BUILT_IN -> {
                viewModel.navigateTo(AppRoute.GuidedCamera(targetProjectId))
            }
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 500)
    ) { uris ->
        val p = project
        if (p != null && uris.isNotEmpty()) {
            viewModel.importUris(p.id, uris)
        }
    }

    val baseplatePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val p = project
        if (p != null && uri != null) {
            viewModel.importStandaloneBaseplate(p.id, uri)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ProjectDrawerContent(
                projects = projects,
                activeProjectId = project?.id,
                exportsCount = exports.size,
                hasAvailableUpdate = updateState is AppUpdateState.Available ||
                    updateState is AppUpdateState.ReadyToInstall ||
                    updateState is AppUpdateState.NeedsInstallPermission,
                viewModel = viewModel,
                onSelectProject = { id ->
                    selectedPhotoIds = emptySet()
                    viewModel.selectProject(id)
                    scope.launch { drawerState.close() }
                },
                onCreateProject = {
                    scope.launch { drawerState.close() }
                    showCreateDialog = true
                },
                onOpenVideos = {
                    scope.launch { drawerState.close() }
                    viewModel.navigateTo(AppRoute.CreatedVideos)
                },
                onOpenSettings = {
                    scope.launch { drawerState.close() }
                    viewModel.navigateTo(AppRoute.Settings)
                }
            )
        }
    ) {
        val currentProject = project
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
            ) {
                // Top Bar
                if (inSelectionMode && currentProject != null) {
                    val selectedAligned = remember(selectedPhotoIds, currentProject.photos) {
                        currentProject.chronologicalPhotos.filter {
                            it.id in selectedPhotoIds && it.activeAlignment != null
                        }
                    }
                    val canCompareSelected = selectedPhotoIds.size == 2 && selectedAligned.size == 2
                    SelectionTopBar(
                        count = selectedPhotoIds.size,
                        canCompare = canCompareSelected,
                        onClear = { selectedPhotoIds = emptySet() },
                        onCompare = {
                            if (selectedAligned.size == 2) {
                                viewModel.navigateTo(
                                    AppRoute.CompareFrames(
                                        projectId = currentProject.id,
                                        initialLeftPhotoId = selectedAligned[0].id,
                                        initialRightPhotoId = selectedAligned[1].id
                                    )
                                )
                                selectedPhotoIds = emptySet()
                            }
                        },
                        onToggleExclude = {
                            val selected = currentProject.photos.filter { it.id in selectedPhotoIds }
                            val shouldExclude = selected.any { !it.excluded }
                            viewModel.setPhotosExcluded(currentProject.id, selectedPhotoIds, shouldExclude)
                            selectedPhotoIds = emptySet()
                        },
                        onDelete = {
                            viewModel.deletePhotos(currentProject.id, selectedPhotoIds)
                            selectedPhotoIds = emptySet()
                        }
                    )
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Outlined.Menu, contentDescription = "Projects menu")
                        }
                        Spacer(Modifier.weight(1f))
                        if (canUndo) {
                            IconButton(onClick = { viewModel.undoLastAction() }) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.Undo,
                                    contentDescription = latestUndoLabel ?: "Undo"
                                )
                            }
                        }
                        if (currentProject != null && currentProject.photos.isNotEmpty()) {
                            FilterChip(
                                selected = settings.showAlignedThumbnails,
                                onClick = { viewModel.toggleAlignedThumbnails() },
                                label = {
                                    Text(
                                        if (settings.showAlignedThumbnails) "Aligned" else "Original",
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Outlined.Face,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                        }
                        Box {
                            IconButton(onClick = { showOverflowMenu = true }) {
                                Icon(Icons.Outlined.MoreVert, contentDescription = "Project options")
                            }
                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false }
                            ) {
                                if (currentProject != null) {
                                    val nextSort = if (currentProject.sortOrder == SortOrder.CHRONOLOGICAL) {
                                        SortOrder.REVERSE_CHRONOLOGICAL
                                    } else SortOrder.CHRONOLOGICAL
                                    DropdownMenuItem(
                                        text = { Text("Sort: ${nextSort.label}") },
                                        leadingIcon = { Icon(Icons.Outlined.SwapVert, null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            viewModel.updateSortOrder(currentProject.id, nextSort)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Rename project") },
                                        leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            showRenameDialog = true
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Import standalone baseplate") },
                                        leadingIcon = { Icon(Icons.Outlined.Star, null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            baseplatePickerLauncher.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            )
                                        }
                                    )
                                    if (currentProject.standaloneBaseplate != null) {
                                        DropdownMenuItem(
                                            text = { Text("Use timeline photo as baseplate") },
                                            leadingIcon = { Icon(Icons.Outlined.Face, null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                viewModel.clearStandaloneBaseplate(currentProject.id)
                                            }
                                        )
                                    }
                                    if (currentProject.photos.isNotEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text("Re-align all photos") },
                                            leadingIcon = { Icon(Icons.Outlined.AutoFixHigh, null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                viewModel.reanalyzeProject(currentProject.id)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Export backup (.zip)") },
                                            leadingIcon = { Icon(Icons.Outlined.FolderZip, null) },
                                            onClick = {
                                                showOverflowMenu = false
                                                viewModel.exportProjectBackup(currentProject.id) { file ->
                                                    val uri = FileProvider.getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        file
                                                    )
                                                    val share = Intent(Intent.ACTION_SEND).apply {
                                                        type = "application/zip"
                                                        putExtra(Intent.EXTRA_STREAM, uri)
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    context.startActivity(Intent.createChooser(share, "Backup project"))
                                                }
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = {
                                            Text("Delete project", color = MaterialTheme.colorScheme.error)
                                        },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Outlined.Delete,
                                                null,
                                                tint = MaterialTheme.colorScheme.error
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            showDeleteProjectDialog = true
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                // Import / Alignment Progress Banner
                AnimatedVisibility(visible = importBanner != null) {
                    importBanner?.let { banner ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                                Text(
                                    text = banner.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { banner.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(5.dp)
                                        .clip(CircleShape)
                                )
                            }
                        }
                    }
                }

                // Fallback Delete Banner if user dismissed the automatic system delete prompt
                AnimatedVisibility(
                    visible = pendingDeleteDuds != null &&
                        pendingDeleteDuds?.autoPrompted == true &&
                        pendingDeleteDuds?.projectId == currentProject?.id &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ) {
                    pendingDeleteDuds?.let { prompt ->
                        DeleteDudsBanner(
                            count = prompt.totalPendingCount,
                            fromImport = prompt.fromImport,
                            onDelete = { requestDeleteRejected(prompt) },
                            onDismiss = { viewModel.finishDeleteDuds(0) }
                        )
                    }
                }

                // In-app Update Banner (shown when a newer signed GitHub release is available or in progress)
                val showUpdateBanner = when (val u = updateState) {
                    is AppUpdateState.Available -> settings.dismissedUpdateTag != u.release.tagName
                    is AppUpdateState.Downloading,
                    is AppUpdateState.Verifying -> true
                    is AppUpdateState.NeedsInstallPermission -> settings.dismissedUpdateTag != u.release.tagName
                    is AppUpdateState.ReadyToInstall -> settings.dismissedUpdateTag != u.release.tagName
                    is AppUpdateState.Error -> u.release != null && settings.dismissedUpdateTag != u.release.tagName
                    else -> false
                }
                AnimatedVisibility(visible = showUpdateBanner && !inSelectionMode) {
                    AppUpdateBanner(
                        state = updateState,
                        onDownload = { release -> viewModel.startUpdateDownload(release) },
                        onInstall = { viewModel.installDownloadedUpdate() },
                        onCancel = { viewModel.cancelUpdateDownload() },
                        onDismiss = { viewModel.dismissUpdateBanner() }
                    )
                }

                if (currentProject != null) {
                    val orderedPhotos = remember(currentProject.photos, currentProject.sortOrder) {
                        currentProject.orderedPhotos
                    }
                    val activeCount = remember(orderedPhotos) {
                        orderedPhotos.count { !it.excluded && it.activeAlignment != null }
                    }
                    val needsAttentionPhoto = remember(orderedPhotos) {
                        orderedPhotos.firstOrNull { it.needsAttention }
                    }

                    if (orderedPhotos.isEmpty()) {
                        EmptyProjectBody(
                            projectName = currentProject.name,
                            onTakePhoto = { triggerPrimaryCamera(currentProject.id) },
                            onImportPhotos = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        )
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(
                                start = 14.dp,
                                end = 14.dp,
                                top = 4.dp,
                                bottom = 112.dp
                            ),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            // Centered Hero Header (clean, focused, iconic Agelapse feel — upgraded!)
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                val comparableCount = remember(currentProject.photos, currentProject.standaloneBaseplate) {
                                    currentProject.photos.count { it.activeAlignment != null } +
                                        if (currentProject.standaloneBaseplate?.activeAlignment != null) 1 else 0
                                }
                                ProjectHeroHeader(
                                    project = currentProject,
                                    orderedPhotos = orderedPhotos,
                                    activeCount = activeCount,
                                    canCompare = comparableCount >= 2,
                                    needsAttentionCount = orderedPhotos.count { it.needsAttention },
                                    onAnimate = {
                                        viewModel.navigateTo(AppRoute.TimelapseStudio(currentProject.id))
                                    },
                                    onCompare = {
                                        viewModel.navigateTo(AppRoute.CompareFrames(currentProject.id))
                                    },
                                    onFixAttention = {
                                        needsAttentionPhoto?.let {
                                            viewModel.navigateTo(AppRoute.PhotoInspector(currentProject.id, it.id))
                                        }
                                    }
                                )
                            }

                            items(orderedPhotos, key = { it.id }) { photo ->
                                val isSelected = photo.id in selectedPhotoIds
                                PhotoGridCell(
                                    projectId = currentProject.id,
                                    photo = photo,
                                    file = viewModel.repository.photoFile(currentProject.id, photo.fileName),
                                    showAligned = settings.showAlignedThumbnails,
                                    isSelected = isSelected,
                                    isBaseplate = currentProject.isBaseplatePhoto(photo.id),
                                    onClick = {
                                        if (inSelectionMode) {
                                            selectedPhotoIds = if (isSelected) {
                                                selectedPhotoIds - photo.id
                                            } else {
                                                selectedPhotoIds + photo.id
                                            }
                                        } else {
                                            viewModel.navigateTo(
                                                AppRoute.PhotoInspector(currentProject.id, photo.id)
                                            )
                                        }
                                    },
                                    onLongClick = {
                                        selectedPhotoIds = selectedPhotoIds + photo.id
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Floating Dual Capture / Import Pill Bar
            if (currentProject != null && !inSelectionMode && currentProject.photos.isNotEmpty()) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 18.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 10.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = { triggerPrimaryCamera(currentProject.id) },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Outlined.CameraAlt, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            val rec = BatchAdvisor.recommendBatchSize(settings.batchWinHistory)
                            Text("Shoot Batch ($rec)")
                        }
                        if (settings.shootBatchCameraMode != ShootBatchCameraMode.BUILT_IN) {
                            IconButton(
                                onClick = {
                                    viewModel.navigateTo(AppRoute.GuidedCamera(currentProject.id))
                                },
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Layers,
                                    contentDescription = "Guided overlay camera",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                        ) {
                            Icon(Icons.Outlined.AddPhotoAlternate, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Import")
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        ProjectNameDialog(
            title = "New Project",
            confirmLabel = "Create",
            initialName = "",
            placeholder = "e.g. Baby Luka, 2026 Selfies, Beard",
            onDismiss = { showCreateDialog = false },
            onConfirm = { name ->
                showCreateDialog = false
                viewModel.createProject(name)
            }
        )
    }

    if (showRenameDialog && project != null) {
        ProjectNameDialog(
            title = "Rename Project",
            confirmLabel = "Save",
            initialName = project!!.name,
            placeholder = "Project name",
            onDismiss = { showRenameDialog = false },
            onConfirm = { name ->
                showRenameDialog = false
                viewModel.renameProject(project!!.id, name)
            }
        )
    }

    if (showDeleteProjectDialog && project != null) {
        AlertDialog(
            onDismissRequest = { showDeleteProjectDialog = false },
            title = { Text("Delete \"${project!!.name}\"?") },
            text = { Text("This deletes all ${project!!.photos.size} photos inside this project from Agelapse.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteProjectDialog = false
                        viewModel.deleteProject(project!!.id)
                    }
                ) {
                    Text("Delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteProjectDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun ProjectHeroHeader(
    project: Project,
    orderedPhotos: List<PhotoEntry>,
    activeCount: Int,
    canCompare: Boolean,
    needsAttentionCount: Int,
    onAnimate: () -> Unit,
    onCompare: () -> Unit,
    onFixAttention: () -> Unit
) {
    val dateRange = remember(orderedPhotos) {
        if (orderedPhotos.isEmpty()) ""
        else {
            val fmt = SimpleDateFormat("MMM yyyy", Locale.getDefault())
            val first = fmt.format(Date(orderedPhotos.minOf { it.capturedAtMillis }))
            val last = fmt.format(Date(orderedPhotos.maxOf { it.capturedAtMillis }))
            if (first == last) first else "$first – $last"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = project.name,
            style = MaterialTheme.typography.headlineLarge,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = buildString {
                append("${orderedPhotos.size} ${if (orderedPhotos.size == 1) "photo" else "photos"}")
                if (dateRange.isNotEmpty()) append(" · $dateRange")
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = onAnimate,
                enabled = activeCount >= 1,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 26.dp, vertical = 12.dp),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp)
            ) {
                Icon(Icons.Outlined.PlayArrow, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("ANIMATE", style = MaterialTheme.typography.labelLarge)
            }
            if (canCompare) {
                OutlinedButton(
                    onClick = onCompare,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp)
                ) {
                    Icon(Icons.Outlined.Compare, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(7.dp))
                    Text("Compare", style = MaterialTheme.typography.labelLarge)
                }
            }
        }

        if (needsAttentionCount > 0) {
            Spacer(Modifier.height(10.dp))
            Surface(
                onClick = onFixAttention,
                shape = CircleShape,
                color = AmberNotice.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, AmberNotice.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.WarningAmber,
                        null,
                        tint = AmberNotice,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "$needsAttentionCount ${if (needsAttentionCount == 1) "photo needs" else "photos need"} manual alignment",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoGridCell(
    projectId: String,
    photo: PhotoEntry,
    file: java.io.File,
    showAligned: Boolean,
    isSelected: Boolean,
    isBaseplate: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val borderColor = when {
        isSelected -> MaterialTheme.colorScheme.primary
        photo.needsAttention -> AmberNotice
        else -> Color.Transparent
    }
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .then(
                if (borderColor != Color.Transparent) {
                    Modifier.border(2.5.dp, borderColor, RoundedCornerShape(12.dp))
                } else Modifier
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        PhotoGridThumbnail(
            projectId = projectId,
            photo = photo,
            file = file,
            aligned = showAligned,
            modifier = Modifier
                .fillMaxSize()
                .alpha(if (photo.excluded) 0.42f else 1f)
        )

        // Baseplate badge on top-left when this photo is the active baseplate
        if (isBaseplate && !isSelected) {
            Surface(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.Star,
                        null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(10.dp)
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = "Base",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary
                    )
                }
            }
        }

        // Status corner badge
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(16.dp)
                )
            }
        } else if (photo.excluded) {
            SmallPhotoBadge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp),
                color = Color.Black.copy(alpha = 0.72f)
            ) {
                Icon(Icons.Outlined.VisibilityOff, null, tint = Color.White, modifier = Modifier.size(12.dp))
            }
        } else if (photo.needsAttention) {
            SmallPhotoBadge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp),
                color = AmberNotice
            ) {
                Icon(Icons.Outlined.WarningAmber, null, tint = Color.Black, modifier = Modifier.size(12.dp))
            }
        } else if (photo.manualAlignment != null) {
            SmallPhotoBadge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp),
                color = MaterialTheme.colorScheme.primary
            ) {
                Icon(Icons.Outlined.Tune, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(12.dp))
            }
        } else if (photo.hasMultipleFaces) {
            SmallPhotoBadge(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp),
                color = Color.Black.copy(alpha = 0.65f)
            ) {
                Icon(Icons.Outlined.Group, null, tint = Color.White, modifier = Modifier.size(12.dp))
            }
        }
    }
}

@Composable
private fun SmallPhotoBadge(
    modifier: Modifier = Modifier,
    color: Color,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .size(20.dp)
            .clip(CircleShape)
            .background(color),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun EmptyProjectBody(
    projectName: String,
    onTakePhoto: () -> Unit,
    onImportPhotos: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Image(
            painter = painterResource(R.drawable.ic_agelapse_logo),
            contentDescription = "Agelapse logo",
            modifier = Modifier.size(74.dp)
        )
        Spacer(Modifier.height(20.dp))
        Text(
            text = projectName,
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Shoot a selfie batch or import photos from your gallery. Agelapse locks your eyes on-device with sub-pixel baseplate alignment.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(28.dp))
        Button(
            onClick = onImportPhotos,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth(0.76f),
            contentPadding = PaddingValues(vertical = 13.dp)
        ) {
            Icon(Icons.Outlined.AddPhotoAlternate, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Import Photos")
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onTakePhoto,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth(0.76f),
            contentPadding = PaddingValues(vertical = 13.dp)
        ) {
            Icon(Icons.Outlined.CameraAlt, null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Shoot Selfie Batch")
        }
    }
}

@Composable
private fun SelectionTopBar(
    count: Int,
    canCompare: Boolean,
    onClear: () -> Unit,
    onCompare: () -> Unit,
    onToggleExclude: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(onClick = onClear) {
            Icon(Icons.Outlined.Close, contentDescription = "Cancel selection")
        }
        Text(
            text = "$count selected",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f)
        )
        if (canCompare) {
            IconButton(onClick = onCompare) {
                Icon(
                    Icons.Outlined.Compare,
                    contentDescription = "Compare selected frames",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
        IconButton(onClick = onToggleExclude) {
            Icon(Icons.Outlined.VisibilityOff, contentDescription = "Exclude or include")
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Outlined.Delete,
                contentDescription = "Delete selected",
                tint = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun ProjectDrawerContent(
    projects: List<Project>,
    activeProjectId: String?,
    exportsCount: Int,
    hasAvailableUpdate: Boolean,
    viewModel: AgelapseViewModel,
    onSelectProject: (String) -> Unit,
    onCreateProject: () -> Unit,
    onOpenVideos: () -> Unit,
    onOpenSettings: () -> Unit
) {
    ModalDrawerSheet(
        modifier = Modifier.width(304.dp),
        drawerContainerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_agelapse_logo),
                    contentDescription = "Agelapse logo",
                    modifier = Modifier.size(34.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Age",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "lapse",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Light
                )
            }

            Spacer(Modifier.height(10.dp))

            NavigationDrawerItem(
                label = { Text("Create new project", fontWeight = FontWeight.SemiBold) },
                selected = false,
                onClick = onCreateProject,
                icon = { Icon(Icons.Outlined.Add, null) },
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(Modifier.height(10.dp))
            Text(
                text = "PROJECTS",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                projects.forEach { proj ->
                    val coverPhoto = proj.chronologicalPhotos.lastOrNull { it.activeAlignment != null }
                        ?: proj.chronologicalPhotos.lastOrNull()
                    NavigationDrawerItem(
                        label = {
                            Text(
                                text = proj.name,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontWeight = if (proj.id == activeProjectId) FontWeight.SemiBold else FontWeight.Normal
                            )
                        },
                        selected = proj.id == activeProjectId,
                        onClick = { onSelectProject(proj.id) },
                        icon = {
                            if (coverPhoto != null) {
                                PhotoGridThumbnail(
                                    projectId = proj.id,
                                    photo = coverPhoto,
                                    file = viewModel.repository.photoFile(proj.id, coverPhoto.fileName),
                                    aligned = true,
                                    sizePx = 96,
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                )
                            } else {
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Outlined.Face,
                                        null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        },
                        badge = {
                            Text(
                                text = "${proj.photos.size}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = NavigationDrawerItemDefaults.colors(
                            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            selectedTextColor = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            }

            HorizontalDivider(Modifier.padding(vertical = 8.dp))

            NavigationDrawerItem(
                label = { Text("Created videos") },
                selected = false,
                onClick = onOpenVideos,
                icon = { Icon(Icons.Outlined.VideoLibrary, null) },
                badge = {
                    if (exportsCount > 0) {
                        Text(
                            text = "$exportsCount",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                shape = RoundedCornerShape(14.dp)
            )
            NavigationDrawerItem(
                label = { Text("Settings") },
                selected = false,
                onClick = onOpenSettings,
                icon = { Icon(Icons.Outlined.Settings, null) },
                badge = {
                    if (hasAvailableUpdate) {
                        Text(
                            text = "Update",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                },
                shape = RoundedCornerShape(14.dp)
            )
        }
    }
}

@Composable
private fun ProjectNameDialog(
    title: String,
    confirmLabel: String,
    initialName: String,
    placeholder: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                placeholder = { Text(placeholder) },
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(text) },
                enabled = text.isNotBlank()
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun AppUpdateBanner(
    state: AppUpdateState,
    onDownload: (com.agelapse.app.update.AppReleaseInfo) -> Unit,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        when (state) {
            is AppUpdateState.Available -> {
                val sizeText = AppUpdater.formatSizeMb(state.release.asset.sizeBytes)
                val headline = if (sizeText.isNotEmpty()) {
                    "Update available: v${state.release.versionName} ($sizeText)"
                } else {
                    "Update available: v${state.release.versionName}"
                }
                val summary = AppUpdater.firstSummaryLine(state.release.releaseNotes)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = headline,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!summary.isNullOrBlank()) {
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Button(
                        onClick = { onDownload(state.release) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Update", style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Dismiss update", modifier = Modifier.size(16.dp))
                    }
                }
            }

            is AppUpdateState.Downloading -> {
                val pct = (state.progress * 100f).toInt()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Outlined.SystemUpdate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (state.totalBytes > 0L) {
                                "Downloading v${state.release.versionName}… $pct%"
                            } else {
                                "Downloading v${state.release.versionName}…"
                            },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onCancel,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Cancel", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    if (state.totalBytes > 0L) {
                        LinearProgressIndicator(
                            progress = { state.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape)
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(CircleShape)
                        )
                    }
                }
            }

            is AppUpdateState.Verifying -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    Text(
                        text = "Verifying Agelapse v${state.release.versionName}…",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape)
                    )
                }
            }

            is AppUpdateState.NeedsInstallPermission -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Allow Agelapse to install v${state.release.versionName}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onInstall,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Allow", style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Dismiss update", modifier = Modifier.size(16.dp))
                    }
                }
            }

            is AppUpdateState.ReadyToInstall -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "Agelapse v${state.release.versionName} is ready",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onInstall,
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Install", style = MaterialTheme.typography.labelMedium)
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Dismiss update", modifier = Modifier.size(16.dp))
                    }
                }
            }

            is AppUpdateState.Error -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    state.release?.let { release ->
                        Button(
                            onClick = { onDownload(release) },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Retry", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Dismiss error", modifier = Modifier.size(16.dp))
                    }
                }
            }

            else -> Unit
        }
    }
}

@Composable
private fun DeleteDudsBanner(
    count: Int,
    fromImport: Boolean,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val sourceWord = if (fromImport) "imported" else "batch"
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                Icons.Outlined.DeleteSweep,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Text(
                text = "Delete $count rejected $sourceWord ${if (count == 1) "shot" else "shots"} from device?",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = onDelete,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Delete", style = MaterialTheme.typography.labelMedium)
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(30.dp)
            ) {
                Icon(Icons.Outlined.Close, contentDescription = "Keep photos", modifier = Modifier.size(16.dp))
            }
        }
    }
}

private data class PrivateCaptureRequest(
    val outputUri: Uri,
    val preferFrontCamera: Boolean
)

private class PrivateImageCaptureContract : ActivityResultContract<PrivateCaptureRequest, Boolean>() {
    override fun createIntent(context: Context, input: PrivateCaptureRequest): Intent {
        return Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, input.outputUri)
            clipData = ClipData.newRawUri("", input.outputUri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (input.preferFrontCamera) {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            }
        }
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Boolean {
        return resultCode == Activity.RESULT_OK
    }
}
