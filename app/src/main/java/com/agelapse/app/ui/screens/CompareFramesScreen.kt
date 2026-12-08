package com.agelapse.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agelapse.app.alignment.BaseplateScorer
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Project
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.render.FrameCompositor
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.components.BaseplateComparisonView
import com.agelapse.app.ui.components.PhotoGridThumbnail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

internal data class ComparableFrame(
    val photo: PhotoEntry,
    val isStandaloneBaseplate: Boolean,
    val isActiveBaseplate: Boolean
)

internal fun buildComparableFrames(project: Project): List<ComparableFrame> {
    val result = mutableListOf<ComparableFrame>()
    project.standaloneBaseplate?.takeIf { it.activeAlignment != null }?.let { sb ->
        result.add(ComparableFrame(sb, isStandaloneBaseplate = true, isActiveBaseplate = true))
    }
    val activeBaseId = if (project.standaloneBaseplate == null) project.activeBaseplate?.id else null
    project.chronologicalPhotos.forEach { photo ->
        if (photo.activeAlignment != null) {
            result.add(
                ComparableFrame(
                    photo = photo,
                    isStandaloneBaseplate = false,
                    isActiveBaseplate = photo.id == activeBaseId
                )
            )
        }
    }
    return result
}

internal fun resolveInitialComparePair(
    frames: List<ComparableFrame>,
    activeBaseplateId: String?,
    requestedLeftId: String?,
    requestedRightId: String?
): Pair<String, String>? {
    if (frames.size < 2) return null
    val ids = frames.map { it.photo.id }
    val validLeft = requestedLeftId?.takeIf { it in ids }
    val validRight = requestedRightId?.takeIf { it in ids }

    if (validLeft != null && validRight != null && validLeft != validRight) {
        return validLeft to validRight
    }

    val defaultBase = activeBaseplateId?.takeIf { it in ids } ?: ids.first()
    val defaultNewest = ids.lastOrNull { it != defaultBase } ?: ids.last()

    return when {
        validRight != null -> {
            val left = if (validRight != defaultBase) defaultBase else ids.lastOrNull { it != validRight } ?: ids.first()
            left to validRight
        }
        validLeft != null -> {
            val right = ids.lastOrNull { it != validLeft } ?: ids.first()
            validLeft to right
        }
        else -> defaultBase to defaultNewest
    }
}

private enum class PickerSlot { LEFT, RIGHT }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompareFramesScreen(
    viewModel: AgelapseViewModel,
    projectId: String,
    initialLeftPhotoId: String? = null,
    initialRightPhotoId: String? = null
) {
    val projects by viewModel.projects.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val project = projects.find { it.id == projectId } ?: run {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }

    val frames = remember(project.photos, project.standaloneBaseplate, project.baseplatePhotoId) {
        buildComparableFrames(project)
    }

    if (frames.size < 2) {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }

    val initialPair = remember(project.id, initialLeftPhotoId, initialRightPhotoId) {
        resolveInitialComparePair(
            frames = frames,
            activeBaseplateId = project.activeBaseplate?.id,
            requestedLeftId = initialLeftPhotoId,
            requestedRightId = initialRightPhotoId
        ) ?: (frames.first().photo.id to frames.last().photo.id)
    }

    var leftId by remember(project.id, initialLeftPhotoId, initialRightPhotoId) { mutableStateOf(initialPair.first) }
    var rightId by remember(project.id, initialLeftPhotoId, initialRightPhotoId) { mutableStateOf(initialPair.second) }
    var activePickerSlot by remember { mutableStateOf<PickerSlot?>(null) }

    val leftFrame = frames.find { it.photo.id == leftId } ?: frames.first()
    val rightFrame = frames.find { it.photo.id == rightId } ?: frames.last { it.photo.id != leftFrame.photo.id }

    // Keep state synced if a frame was removed externally
    LaunchedEffect(leftFrame.photo.id, rightFrame.photo.id) {
        leftId = leftFrame.photo.id
        rightId = rightFrame.photo.id
    }

    val shortFmt = remember { SimpleDateFormat("MMM d", Locale.getDefault()) }
    val fullFmt = remember { SimpleDateFormat("MMM d, yyyy", Locale.getDefault()) }

    fun frameFullLabel(f: ComparableFrame): String = when {
        f.isStandaloneBaseplate -> "Baseplate"
        f.isActiveBaseplate -> "Base · ${fullFmt.format(Date(f.photo.capturedAtMillis))}"
        else -> fullFmt.format(Date(f.photo.capturedAtMillis))
    }

    fun frameShortLabel(f: ComparableFrame): String = when {
        f.isStandaloneBaseplate -> "Baseplate"
        f.isActiveBaseplate -> "Base"
        else -> shortFmt.format(Date(f.photo.capturedAtMillis))
    }

    val leftLabel = frameFullLabel(leftFrame)
    val rightLabel = frameFullLabel(rightFrame)
    val leftShort = frameShortLabel(leftFrame)
    val rightShort = frameShortLabel(rightFrame)

    val matchPct = remember(leftFrame.photo, rightFrame.photo) {
        (BaseplateScorer.scoreCandidate(rightFrame.photo, leftFrame.photo) * 100f)
            .roundToInt()
            .coerceIn(1, 100)
    }

    val dayDeltaLabel = remember(leftFrame, rightFrame, settings.dayStartHour) {
        if (leftFrame.isStandaloneBaseplate || rightFrame.isStandaloneBaseplate) null
        else {
            val d1 = BaseplateScorer.projectLocalDate(leftFrame.photo.capturedAtMillis, settings.dayStartHour)
            val d2 = BaseplateScorer.projectLocalDate(rightFrame.photo.capturedAtMillis, settings.dayStartHour)
            val diff = abs(ChronoUnit.DAYS.between(d1, d2))
            when (diff) {
                0L -> "Same day"
                1L -> "1 day apart"
                else -> "$diff days apart"
            }
        }
    }

    val compareConfig = remember(project.renderConfig) {
        RenderConfig(
            faceSize = project.renderConfig.faceSize,
            eyeVerticalAnchor = project.renderConfig.eyeVerticalAnchor,
            offsetX = project.renderConfig.offsetX,
            offsetY = project.renderConfig.offsetY,
            aspectRatio = project.renderConfig.aspectRatio,
            edgeFillStyle = EdgeFillStyle.LARGE_BLUR,
            lightingStrength = 0f
        )
    }

    var leftBitmap by remember(leftFrame.photo.id, leftFrame.photo.activeAlignment, compareConfig) {
        mutableStateOf<Bitmap?>(null)
    }
    var rightBitmap by remember(rightFrame.photo.id, rightFrame.photo.activeAlignment, compareConfig) {
        mutableStateOf<Bitmap?>(null)
    }

    LaunchedEffect(leftFrame.photo.id, leftFrame.photo.activeAlignment, compareConfig) {
        val rendered = withContext(Dispatchers.Default) {
            renderAlignedFrameForCompare(viewModel, projectId, leftFrame.photo, compareConfig)
        }
        val old = leftBitmap
        leftBitmap = rendered
        old?.recycle()
    }

    LaunchedEffect(rightFrame.photo.id, rightFrame.photo.activeAlignment, compareConfig) {
        val rendered = withContext(Dispatchers.Default) {
            renderAlignedFrameForCompare(viewModel, projectId, rightFrame.photo, compareConfig)
        }
        val old = rightBitmap
        rightBitmap = rendered
        old?.recycle()
    }

    DisposableEffect(Unit) {
        onDispose {
            leftBitmap?.recycle()
            rightBitmap?.recycle()
        }
    }

    fun stepSlot(slot: PickerSlot, delta: Int) {
        if (frames.size < 2) return
        val currentId = if (slot == PickerSlot.LEFT) leftFrame.photo.id else rightFrame.photo.id
        val otherId = if (slot == PickerSlot.LEFT) rightFrame.photo.id else leftFrame.photo.id
        val curIdx = frames.indexOfFirst { it.photo.id == currentId }.coerceAtLeast(0)
        var nextIdx = (curIdx + delta + frames.size) % frames.size
        if (frames[nextIdx].photo.id == otherId && frames.size > 2) {
            nextIdx = (nextIdx + delta + frames.size) % frames.size
        }
        val nextId = frames[nextIdx].photo.id
        if (slot == PickerSlot.LEFT) leftId = nextId else rightId = nextId
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 14.dp)
    ) {
        // Top Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.navigateBack() }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("Compare Frames", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = buildString {
                        append("$matchPct% pose match")
                        if (dayDeltaLabel != null) append(" · $dayDeltaLabel")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (!rightFrame.isStandaloneBaseplate) {
                IconButton(
                    onClick = {
                        viewModel.navigateTo(AppRoute.PhotoInspector(projectId, rightFrame.photo.id))
                    }
                ) {
                    Icon(Icons.Outlined.Tune, contentDescription = "Adjust right frame")
                }
            }
        }

        // Frame A <-> Frame B Selector Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FrameSlotChip(
                projectId = projectId,
                frame = leftFrame,
                file = viewModel.repository.photoFile(projectId, leftFrame.photo.fileName),
                label = leftShort,
                accented = false,
                onPick = { activePickerSlot = PickerSlot.LEFT },
                onStepPrev = { stepSlot(PickerSlot.LEFT, -1) },
                onStepNext = { stepSlot(PickerSlot.LEFT, 1) },
                modifier = Modifier.weight(1f)
            )

            Surface(
                onClick = {
                    val tmp = leftId
                    leftId = rightId
                    rightId = tmp
                },
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Outlined.SwapHoriz,
                        contentDescription = "Swap frames",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            FrameSlotChip(
                projectId = projectId,
                frame = rightFrame,
                file = viewModel.repository.photoFile(projectId, rightFrame.photo.fileName),
                label = rightShort,
                accented = true,
                onPick = { activePickerSlot = PickerSlot.RIGHT },
                onStepPrev = { stepSlot(PickerSlot.RIGHT, -1) },
                onStepNext = { stepSlot(PickerSlot.RIGHT, 1) },
                modifier = Modifier.weight(1f)
            )
        }

        // Interactive Overlay / Split / Flicker Viewport
        BaseplateComparisonView(
            baseplateBitmap = leftBitmap,
            candidateBitmap = rightBitmap,
            baseLabel = leftLabel,
            candidateLabel = rightLabel,
            baseShortLabel = leftShort,
            candidateShortLabel = rightShort,
            aspectRatio = compareConfig.aspectRatio.aspectFloat,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(bottom = 12.dp)
        )
    }

    // Frame Picker Bottom Sheet (pick ANY aligned photo in the project for Slot A or Slot B)
    activePickerSlot?.let { slot ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val currentSelectedId = if (slot == PickerSlot.LEFT) leftFrame.photo.id else rightFrame.photo.id
        val otherSelectedId = if (slot == PickerSlot.LEFT) rightFrame.photo.id else leftFrame.photo.id

        ModalBottomSheet(
            onDismissRequest = { activePickerSlot = null },
            sheetState = sheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
            ) {
                Text(
                    text = if (slot == PickerSlot.LEFT) "Choose Left Frame" else "Choose Right Frame",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(bottom = 10.dp)
                )

                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                ) {
                    // Show newest first (matching home gallery) while keeping standalone baseplate at top
                    val pickerFrames = buildList {
                        frames.firstOrNull { it.isStandaloneBaseplate }?.let { add(it) }
                        addAll(frames.filterNot { it.isStandaloneBaseplate }.reversed())
                    }
                    items(pickerFrames, key = { it.photo.id }) { item ->
                        val isCurrent = item.photo.id == currentSelectedId
                        val isOther = item.photo.id == otherSelectedId
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .then(
                                    when {
                                        isCurrent -> Modifier.border(2.5.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                                        isOther -> Modifier.border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                                        else -> Modifier
                                    }
                                )
                                .clickable {
                                    if (item.photo.id == otherSelectedId) {
                                        // Picking the other slot's photo cleanly swaps them
                                        val tmp = leftId
                                        leftId = rightId
                                        rightId = tmp
                                    } else if (slot == PickerSlot.LEFT) {
                                        leftId = item.photo.id
                                    } else {
                                        rightId = item.photo.id
                                    }
                                    activePickerSlot = null
                                }
                        ) {
                            PhotoGridThumbnail(
                                projectId = projectId,
                                photo = item.photo,
                                file = viewModel.repository.photoFile(projectId, item.photo.fileName),
                                aligned = settings.showAlignedThumbnails,
                                sizePx = 280,
                                modifier = Modifier.fillMaxSize()
                            )

                            if (item.isActiveBaseplate) {
                                Surface(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(5.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primary
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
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
                                            "Base",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                    }
                                }
                            }

                            if (isCurrent) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(5.dp)
                                        .size(20.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Outlined.CheckCircle,
                                        null,
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }

                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth(),
                                color = Color.Black.copy(alpha = 0.56f)
                            ) {
                                Text(
                                    text = if (item.isStandaloneBaseplate) "Baseplate" else shortFmt.format(Date(item.photo.capturedAtMillis)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FrameSlotChip(
    projectId: String,
    frame: ComparableFrame,
    file: java.io.File,
    label: String,
    accented: Boolean,
    onPick: () -> Unit,
    onStepPrev: () -> Unit,
    onStepNext: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        border = BorderStroke(
            width = 1.dp,
            color = if (accented) MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onStepPrev,
                modifier = Modifier.size(26.dp)
            ) {
                Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous", modifier = Modifier.size(16.dp))
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onPick)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                PhotoGridThumbnail(
                    projectId = projectId,
                    photo = frame.photo,
                    file = file,
                    aligned = true,
                    sizePx = 96,
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (accented) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onStepNext,
                modifier = Modifier.size(26.dp)
            ) {
                Icon(Icons.Outlined.ChevronRight, contentDescription = "Next", modifier = Modifier.size(16.dp))
            }
        }
    }
}

private fun renderAlignedFrameForCompare(
    viewModel: AgelapseViewModel,
    projectId: String,
    entry: PhotoEntry,
    config: RenderConfig
): Bitmap? {
    val align = entry.activeAlignment ?: return null
    val file = viewModel.repository.photoFile(projectId, entry.fileName)
    val src = ImageUtils.decodeSampledBitmap(file, 960) ?: return null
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
        val aspect = config.aspectRatio.aspectFloat
        val outW = if (aspect >= 1f) 720 else (720f * aspect).roundToInt().coerceAtLeast(360)
        val outH = if (aspect >= 1f) (720f / aspect).roundToInt().coerceAtLeast(360) else 720
        FrameCompositor.renderFrame(
            src = src,
            alignment = scaled,
            lighting = entry.activeLighting,
            lightingRef = null,
            config = config,
            outWidth = outW,
            outHeight = outH
        )
    } finally {
        src.recycle()
    }
}
