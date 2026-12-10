package com.agelapse.app.ui.screens

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.agelapse.app.alignment.BaseplateScorer
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.render.FrameCompositor
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.components.BaseplateComparisonView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Ignorable Photo Preview Mode shown after adding new photos so you can compare each one
 * against your project Baseplate via Overlay, Split-Wipe, or Flicker.
 * When a batch produces multiple close structural matches, lets you cycle through them in
 * ranked order and swap the saved pick in one tap.
 */
@Composable
fun PhotoPreviewScreen(
    viewModel: AgelapseViewModel,
    projectId: String,
    photoIds: List<String>
) {
    val context = LocalContext.current
    val projects by viewModel.projects.collectAsState()
    val pendingDeleteDuds by viewModel.pendingDeleteDuds.collectAsState()
    val batchGroups by viewModel.batchCandidateGroups.collectAsState()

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

    val project = projects.find { it.id == projectId } ?: run {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }
    val baseplate = project.activeBaseplate
    val entries = remember(project.photos, photoIds) {
        photoIds.mapNotNull { id -> project.photos.find { it.id == id } }
    }

    if (entries.isEmpty() || baseplate == null || baseplate.activeAlignment == null) {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }

    var currentIndex by remember { mutableIntStateOf(0) }
    val clampedIndex = currentIndex.coerceIn(0, entries.lastIndex)
    val currentPhoto = entries[clampedIndex]

    val candidateGroup = batchGroups[currentPhoto.id]?.takeIf { it.candidates.size > 1 }
    var viewingRankIndex by remember(currentPhoto.id) {
        mutableIntStateOf(candidateGroup?.selectedRankIndex ?: 0)
    }
    val clampedRankIndex = if (candidateGroup != null) {
        viewingRankIndex.coerceIn(0, candidateGroup.candidates.lastIndex)
    } else 0
    val activeCandidate = candidateGroup?.candidates?.getOrNull(clampedRankIndex)
    val isViewingSavedPick = candidateGroup == null || clampedRankIndex == candidateGroup.selectedRankIndex

    val displayedEntry = activeCandidate?.entry ?: currentPhoto
    val displayedFile = remember(activeCandidate?.filePath, currentPhoto.fileName, projectId) {
        if (activeCandidate != null) File(activeCandidate.filePath)
        else viewModel.repository.photoFile(projectId, currentPhoto.fileName)
    }

    val matchPct = remember(activeCandidate, currentPhoto, baseplate) {
        activeCandidate?.scorePercent
            ?: (BaseplateScorer.scoreCandidate(currentPhoto, baseplate) * 100f).roundToInt().coerceIn(1, 100)
    }
    val dateText = remember(displayedEntry.capturedAtMillis) {
        SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(displayedEntry.capturedAtMillis))
    }

    var baseBitmap by remember(baseplate.id) { mutableStateOf<Bitmap?>(null) }
    var candBitmap by remember(displayedFile.absolutePath, displayedEntry.activeAlignment) {
        mutableStateOf<Bitmap?>(null)
    }

    val previewConfig = remember(project.renderConfig) {
        RenderConfig(
            faceSize = project.renderConfig.faceSize,
            eyeVerticalAnchor = project.renderConfig.eyeVerticalAnchor,
            offsetX = project.renderConfig.offsetX,
            offsetY = project.renderConfig.offsetY,
            edgeFillStyle = EdgeFillStyle.LARGE_BLUR,
            lightingStrength = 0f
        )
    }

    LaunchedEffect(baseplate.id, previewConfig) {
        val baseFile = viewModel.repository.photoFile(projectId, baseplate.fileName)
        val rendered = withContext(Dispatchers.Default) {
            renderAlignedForCompare(baseFile, baseplate, previewConfig)
        }
        val old = baseBitmap
        baseBitmap = rendered
        old?.recycle()
    }

    LaunchedEffect(displayedFile.absolutePath, displayedEntry.activeAlignment, previewConfig) {
        val rendered = withContext(Dispatchers.Default) {
            renderAlignedForCompare(displayedFile, displayedEntry, previewConfig)
        }
        val old = candBitmap
        candBitmap = rendered
        old?.recycle()
    }

    DisposableEffect(Unit) {
        onDispose {
            baseBitmap?.recycle()
            candBitmap?.recycle()
            viewModel.finalizeBatchPreview(photoIds)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp)
    ) {
        // Top Bar with instant Skip / Ignore
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.navigateBack() }) {
                Icon(Icons.Outlined.Close, contentDescription = "Skip preview")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        entries.size > 1 -> "Preview ${clampedIndex + 1} of ${entries.size}"
                        candidateGroup != null -> "Close Matches (${candidateGroup.candidates.size})"
                        else -> "Baseplate Match Preview"
                    },
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = buildString {
                        if (activeCandidate != null && candidateGroup != null) {
                            append("#${activeCandidate.rank} of ${candidateGroup.candidates.size}")
                            append(" · $matchPct% match · Shot ${activeCandidate.originalShotNumber}")
                            if (isViewingSavedPick) append(" · Saved")
                        } else {
                            append("$dateText · $matchPct% match")
                            if (currentPhoto.activeAlignment?.refinedToBaseplate == true) append(" · Sub-pixel locked")
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            TextButton(onClick = { viewModel.navigateBack() }) {
                Text("Skip")
            }
        }

        // Interactive Comparison Viewport
        BaseplateComparisonView(
            baseplateBitmap = baseBitmap,
            candidateBitmap = candBitmap,
            candidateLabel = if (activeCandidate != null) "#${activeCandidate.rank} · Shot ${activeCandidate.originalShotNumber}" else dateText,
            aspectRatio = previewConfig.aspectRatio.aspectFloat,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 6.dp)
        )

        // Ranked Close-Match Switcher Bar (shown only when >= 2 close matches exist)
        if (candidateGroup != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            viewingRankIndex = if (clampedRankIndex > 0) {
                                clampedRankIndex - 1
                            } else {
                                candidateGroup.candidates.lastIndex
                            }
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous close match")
                    }

                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        candidateGroup.candidates.forEachIndexed { idx, cand ->
                            val isViewing = idx == clampedRankIndex
                            val isSaved = idx == candidateGroup.selectedRankIndex
                            Surface(
                                onClick = { viewingRankIndex = idx },
                                shape = CircleShape,
                                color = if (isViewing) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.surface
                                },
                                border = if (!isViewing && isSaved) {
                                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
                                } else if (!isViewing) {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                } else null
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (isSaved) {
                                        Icon(
                                            Icons.Outlined.Check,
                                            contentDescription = "Saved pick",
                                            modifier = Modifier.size(13.dp),
                                            tint = if (isViewing) {
                                                MaterialTheme.colorScheme.onPrimary
                                            } else {
                                                MaterialTheme.colorScheme.primary
                                            }
                                        )
                                    }
                                    Text(
                                        text = "#${cand.rank} · ${cand.scorePercent}%",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (isViewing) {
                                            MaterialTheme.colorScheme.onPrimary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        }
                                    )
                                }
                            }
                        }
                    }

                    IconButton(
                        onClick = {
                            viewingRankIndex = if (clampedRankIndex < candidateGroup.candidates.lastIndex) {
                                clampedRankIndex + 1
                            } else {
                                0
                            }
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(Icons.Outlined.ChevronRight, contentDescription = "Next close match")
                    }
                }
            }
        }

        // Fallback Delete Banner if user dismissed the automatic system delete prompt
        val activeDelete = pendingDeleteDuds?.takeIf {
            it.autoPrompted && it.projectId == projectId && it.uris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        }
        if (activeDelete != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        Icons.Outlined.DeleteSweep,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    val sourceWord = if (activeDelete.fromImport) "imported" else "batch"
                    val pendingCount = activeDelete.totalPendingCount
                    Text(
                        text = "Delete $pendingCount rejected $sourceWord ${if (pendingCount == 1) "shot" else "shots"} from device?",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                runCatching {
                                    val pi = MediaStore.createDeleteRequest(context.contentResolver, activeDelete.uris)
                                    deleteDudsLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                                }.onFailure { err ->
                                    viewModel.finishDeleteDuds(0, "Could not delete rejected shots: ${err.message ?: "error"}")
                                }
                            }
                        }
                    ) {
                        Text("Delete")
                    }
                    IconButton(
                        onClick = { viewModel.finishDeleteDuds(0) },
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Keep", modifier = Modifier.size(15.dp))
                    }
                }
            }
        }

        // Action Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedButton(
                onClick = {
                    viewModel.deletePhotos(projectId, setOf(currentPhoto.id))
                    if (entries.size <= 1) {
                        viewModel.navigateBack()
                    } else if (clampedIndex >= entries.lastIndex) {
                        currentIndex = (clampedIndex - 1).coerceAtLeast(0)
                    }
                },
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Icon(Icons.Outlined.Delete, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.error)
            }
            OutlinedButton(
                onClick = {
                    viewModel.navigateReplace(AppRoute.PhotoInspector(projectId, currentPhoto.id))
                },
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Icon(Icons.Outlined.Tune, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text("Adjust")
            }
            Button(
                onClick = {
                    if (!isViewingSavedPick && candidateGroup != null) {
                        viewModel.selectBatchCandidate(currentPhoto.id, clampedRankIndex)
                    } else if (clampedIndex < entries.lastIndex) {
                        currentIndex = clampedIndex + 1
                    } else {
                        viewModel.navigateBack()
                    }
                },
                shape = CircleShape,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(vertical = 12.dp)
            ) {
                Icon(Icons.Outlined.Check, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    when {
                        !isViewingSavedPick && activeCandidate != null -> "Use #${activeCandidate.rank}"
                        clampedIndex < entries.lastIndex -> "Next Photo"
                        else -> "Done"
                    }
                )
            }
        }

        // One-tap opt-out so preview mode stays completely ignorable
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.Center
        ) {
            TextButton(
                onClick = {
                    viewModel.setPreviewAddedPhotos(false)
                    viewModel.navigateBack()
                }
            ) {
                Text(
                    "Don't open preview automatically",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

private fun renderAlignedForCompare(
    file: File,
    entry: PhotoEntry,
    config: RenderConfig
): Bitmap? {
    val align = entry.activeAlignment ?: return null
    val src = ImageUtils.decodeSampledBitmap(file, 900) ?: return null
    return try {
        val sx = src.width.toFloat() / entry.width.coerceAtLeast(1)
        val sy = src.height.toFloat() / entry.height.coerceAtLeast(1)
        val scaled = align.copy(
            leftEyeX = align.leftEyeX * sx,
            leftEyeY = align.leftEyeY * sy,
            rightEyeX = align.rightEyeX * sx,
            rightEyeY = align.rightEyeY * sy,
            eyeCenterX = align.eyeCenterX * sx,
            eyeCenterY = align.eyeCenterY * sy,
            effectiveEyeDist = align.effectiveEyeDist * ((sx + sy) * 0.5f)
        )
        FrameCompositor.renderFrame(
            src = src,
            alignment = scaled,
            lighting = entry.activeLighting,
            lightingRef = null,
            config = config,
            outWidth = 640,
            outHeight = 640
        )
    } finally {
        src.recycle()
    }
}
