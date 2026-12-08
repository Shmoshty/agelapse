package com.agelapse.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Undo
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.GridOn
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Rotate90DegreesCw
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.render.FrameCompositor
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.theme.CoralAlert
import com.agelapse.app.ui.theme.EmeraldPrimaryDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.min

private enum class InspectorMode(val label: String) {
    SELECT_FACE("Select Face"),
    FINE_TUNE("Fine-Tune"),
    PREVIEW("Preview")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhotoInspectorScreen(
    viewModel: AgelapseViewModel,
    projectId: String,
    initialPhotoId: String
) {
    val projects by viewModel.projects.collectAsState()
    val canUndo by viewModel.canUndo.collectAsState()
    val latestUndoLabel by viewModel.latestUndoLabel.collectAsState()
    val project = projects.find { it.id == projectId } ?: run {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }
    val orderedPhotos = remember(project.photos, project.sortOrder) { project.orderedPhotos }
    var currentPhotoId by remember(initialPhotoId) { mutableStateOf(initialPhotoId) }

    val currentIndex = orderedPhotos.indexOfFirst { it.id == currentPhotoId }.let {
        if (it >= 0) it else 0
    }
    val photo = orderedPhotos.getOrNull(currentIndex) ?: run {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }

    var mode by remember(photo.id) {
        mutableStateOf(
            if (photo.activeAlignment == null) InspectorMode.FINE_TUNE else InspectorMode.SELECT_FACE
        )
    }
    var showGuides by remember { mutableStateOf(true) }
    var showDatePicker by remember { mutableStateOf(false) }

    val photoFile = remember(projectId, photo.fileName) {
        viewModel.repository.photoFile(projectId, photo.fileName)
    }

    var fullBitmap by remember(photo.id, photo.width, photo.height) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(photo.id, photo.width, photo.height, photoFile.lastModified()) {
        val decoded = withContext(Dispatchers.IO) {
            ImageUtils.decodeSampledBitmap(photoFile, 1440)
        }
        fullBitmap = decoded
    }

    // Manual fine-tune eye coordinates (in original photo pixel coordinates)
    var leftEye by remember(photo.id, photo.activeAlignment) {
        val a = photo.activeAlignment
        mutableStateOf(
            if (a != null) Offset(a.leftEyeX, a.leftEyeY)
            else Offset(photo.width * 0.40f, photo.height * 0.42f)
        )
    }
    var rightEye by remember(photo.id, photo.activeAlignment) {
        val a = photo.activeAlignment
        mutableStateOf(
            if (a != null) Offset(a.rightEyeX, a.rightEyeY)
            else Offset(photo.width * 0.60f, photo.height * 0.42f)
        )
    }

    val comparableCount = remember(project.photos, project.standaloneBaseplate) {
        project.photos.count { it.activeAlignment != null } +
            if (project.standaloneBaseplate?.activeAlignment != null) 1 else 0
    }

    val dateFormatted = remember(photo.capturedAtMillis) {
        SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(photo.capturedAtMillis))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Top Navigation Row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.navigateBack() }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Photo ${currentIndex + 1} of ${orderedPhotos.size}",
                    style = MaterialTheme.typography.titleMedium
                )
                val isBaseplate = project.isBaseplatePhoto(photo.id)
                val statusText = when {
                    photo.excluded -> "Excluded from timelapse"
                    isBaseplate -> "Active baseplate · 468-pt 3D aligned"
                    photo.manualAlignment != null -> "Manually aligned"
                    photo.activeAlignment?.used3DMesh == true -> "468-pt 3D mesh aligned · ${photo.faces.size} ${if (photo.faces.size == 1) "face" else "faces"}"
                    photo.activeAlignment != null -> "Auto aligned · ${photo.faces.size} ${if (photo.faces.size == 1) "face" else "faces"}"
                    else -> "No face detected — drag eyes in Fine-Tune"
                }
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (canUndo) {
                IconButton(onClick = { viewModel.undoLastAction() }) {
                    Icon(
                        Icons.AutoMirrored.Outlined.Undo,
                        contentDescription = latestUndoLabel ?: "Undo"
                    )
                }
            }
            if (photo.activeAlignment != null && comparableCount >= 2) {
                IconButton(
                    onClick = {
                        val baseId = project.activeBaseplate?.id?.takeIf { it != photo.id }
                        viewModel.navigateTo(
                            AppRoute.CompareFrames(
                                projectId = projectId,
                                initialLeftPhotoId = baseId,
                                initialRightPhotoId = photo.id
                            )
                        )
                    }
                ) {
                    Icon(Icons.Outlined.Compare, contentDescription = "Compare frames")
                }
            }
            IconButton(
                onClick = { if (currentIndex > 0) currentPhotoId = orderedPhotos[currentIndex - 1].id },
                enabled = currentIndex > 0
            ) {
                Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous photo")
            }
            IconButton(
                onClick = { if (currentIndex < orderedPhotos.lastIndex) currentPhotoId = orderedPhotos[currentIndex + 1].id },
                enabled = currentIndex < orderedPhotos.lastIndex
            ) {
                Icon(Icons.Outlined.ChevronRight, contentDescription = "Next photo")
            }
        }

        // Mode Switcher
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            InspectorMode.entries.forEachIndexed { idx, item ->
                SegmentedButton(
                    selected = mode == item,
                    onClick = { mode = item },
                    shape = SegmentedButtonDefaults.itemShape(idx, InspectorMode.entries.size),
                    label = { Text(item.label, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }

        // Main Interactive Viewport
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            when (mode) {
                InspectorMode.SELECT_FACE -> {
                    FaceSelectorCanvas(
                        photo = photo,
                        bitmap = fullBitmap,
                        onSelectFace = { idx -> viewModel.selectFace(projectId, photo.id, idx) }
                    )
                }
                InspectorMode.FINE_TUNE -> {
                    ManualEyeFineTuneCanvas(
                        photo = photo,
                        bitmap = fullBitmap,
                        leftEye = leftEye,
                        rightEye = rightEye,
                        onEyesChanged = { l, r ->
                            leftEye = l
                            rightEye = r
                        }
                    )
                }
                InspectorMode.PREVIEW -> {
                    AlignedPreviewCanvas(
                        photo = photo,
                        bitmap = fullBitmap,
                        config = project.renderConfig,
                        showGuides = showGuides
                    )
                }
            }
        }

        // Contextual Action Strip per Mode
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            when (mode) {
                InspectorMode.SELECT_FACE -> {
                    val isBaseplate = project.isBaseplatePhoto(photo.id)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (photo.activeAlignment != null && comparableCount >= 2) {
                            Button(
                                onClick = {
                                    val baseId = project.activeBaseplate?.id?.takeIf { it != photo.id }
                                    viewModel.navigateTo(
                                        AppRoute.CompareFrames(
                                            projectId = projectId,
                                            initialLeftPhotoId = baseId,
                                            initialRightPhotoId = photo.id
                                        )
                                    )
                                },
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Outlined.Compare, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Compare")
                            }
                        }
                        if (photo.activeAlignment != null && !isBaseplate) {
                            OutlinedButton(
                                onClick = { viewModel.setBaseplatePhoto(projectId, photo.id) },
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Outlined.StarBorder, null, Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Set Baseplate")
                            }
                        } else if (isBaseplate) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Outlined.Star,
                                        null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        "Active Baseplate",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                        if (photo.hasMultipleFaces) {
                            Button(
                                onClick = { viewModel.matchFaceAcrossProject(projectId, photo.id) },
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Icon(Icons.Outlined.People, null, Modifier.size(17.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Match Face")
                            }
                        }
                    }
                }
                InspectorMode.FINE_TUNE -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (photo.manualAlignment != null && photo.faces.isNotEmpty()) {
                            OutlinedButton(
                                onClick = { viewModel.setManualAlignment(projectId, photo.id, null) },
                                shape = CircleShape
                            ) {
                                Icon(Icons.Outlined.RestartAlt, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Reset Auto")
                            }
                        }
                        Button(
                            onClick = {
                                val alignment = FaceAlignment.fromTwoEyes(
                                    leftEyeX = leftEye.x,
                                    leftEyeY = leftEye.y,
                                    rightEyeX = rightEye.x,
                                    rightEyeY = rightEye.y,
                                    isManual = true
                                )
                                viewModel.setManualAlignment(projectId, photo.id, alignment)
                                mode = InspectorMode.PREVIEW
                            },
                            shape = CircleShape
                        ) {
                            Icon(Icons.Outlined.Check, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Save Eye Alignment")
                        }
                    }
                }
                InspectorMode.PREVIEW -> {
                    FilterChip(
                        selected = showGuides,
                        onClick = { showGuides = !showGuides },
                        label = { Text("Eye-Line Crosshair") },
                        leadingIcon = { Icon(Icons.Outlined.GridOn, null, Modifier.size(16.dp)) }
                    )
                }
            }
        }

        // Bottom Photo Utilities Bar
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { showDatePicker = true }) {
                    Icon(Icons.Outlined.CalendarToday, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(dateFormatted, style = MaterialTheme.typography.labelMedium)
                }
                IconButton(onClick = { viewModel.rotatePhoto90(projectId, photo.id) }) {
                    Icon(Icons.Outlined.Rotate90DegreesCw, contentDescription = "Rotate 90 degrees")
                }
                IconButton(
                    onClick = {
                        viewModel.setPhotosExcluded(projectId, setOf(photo.id), !photo.excluded)
                    }
                ) {
                    Icon(
                        if (photo.excluded) Icons.Outlined.Visibility else Icons.Outlined.VisibilityOff,
                        contentDescription = if (photo.excluded) "Include photo" else "Exclude photo"
                    )
                }
                IconButton(
                    onClick = {
                        val nextId = orderedPhotos.getOrNull(currentIndex + 1)?.id
                            ?: orderedPhotos.getOrNull(currentIndex - 1)?.id
                        viewModel.deletePhotos(projectId, setOf(photo.id))
                        if (nextId != null) currentPhotoId = nextId else viewModel.navigateBack()
                    }
                ) {
                    Icon(
                        Icons.Outlined.Delete,
                        contentDescription = "Delete photo",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    if (showDatePicker) {
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = photo.capturedAtMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let {
                            viewModel.updatePhotoDate(projectId, photo.id, it)
                        }
                        showDatePicker = false
                    }
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancel") }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }
}

@Composable
private fun FaceSelectorCanvas(
    photo: PhotoEntry,
    bitmap: Bitmap?,
    onSelectFace: (Int) -> Unit
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val imgW = photo.width.coerceAtLeast(1).toFloat()
    val imgH = photo.height.coerceAtLeast(1).toFloat()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0E1211))
            .onSizeChanged { boxSize = it }
            .pointerInput(photo.faces, boxSize) {
                detectTapGestures { tap ->
                    if (boxSize.width <= 0 || boxSize.height <= 0) return@detectTapGestures
                    val fit = computeFitRect(imgW, imgH, boxSize.width.toFloat(), boxSize.height.toFloat())
                    val ix = (tap.x - fit.offsetX) / fit.scale
                    val iy = (tap.y - fit.offsetY) / fit.scale
                    // Find tapped face box (with generous padding)
                    val tappedIndex = photo.faces.indexOfFirst { f ->
                        val pad = f.box.width * 0.14f
                        ix in (f.box.left - pad)..(f.box.right + pad) &&
                            iy in (f.box.top - pad)..(f.box.bottom + pad)
                    }
                    if (tappedIndex >= 0) {
                        onSelectFace(tappedIndex)
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            Canvas(modifier = Modifier.fillMaxSize()) {
                val fit = computeFitRect(imgW, imgH, size.width, size.height)
                photo.faces.forEachIndexed { idx, face ->
                    val isSelected = idx == photo.selectedFaceIndex && photo.manualAlignment == null
                    val color = if (isSelected) EmeraldPrimaryDark else CoralAlert
                    val left = fit.offsetX + face.box.left * fit.scale
                    val top = fit.offsetY + face.box.top * fit.scale
                    val w = face.box.width * fit.scale
                    val h = face.box.height * fit.scale

                    drawRoundRect(
                        color = color.copy(alpha = if (isSelected) 0.14f else 0.08f),
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(14f, 14f)
                    )
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(left, top),
                        size = Size(w, h),
                        cornerRadius = CornerRadius(14f, 14f),
                        style = Stroke(width = if (isSelected) 6f else 4f)
                    )

                    if (isSelected) {
                        val lx = fit.offsetX + face.alignment.leftEyeX * fit.scale
                        val ly = fit.offsetY + face.alignment.leftEyeY * fit.scale
                        val rx = fit.offsetX + face.alignment.rightEyeX * fit.scale
                        val ry = fit.offsetY + face.alignment.rightEyeY * fit.scale
                        drawLine(color.copy(alpha = 0.85f), Offset(lx, ly), Offset(rx, ry), strokeWidth = 3f)
                        drawCircle(color, radius = 7f, center = Offset(lx, ly))
                        drawCircle(color, radius = 7f, center = Offset(rx, ry))
                    }
                }
            }
        }
    }
}

@Composable
private fun ManualEyeFineTuneCanvas(
    photo: PhotoEntry,
    bitmap: Bitmap?,
    leftEye: Offset,
    rightEye: Offset,
    onEyesChanged: (Offset, Offset) -> Unit
) {
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var activeHandle by remember { mutableIntStateOf(0) } // 1 = left, 2 = right
    val imgW = photo.width.coerceAtLeast(1).toFloat()
    val imgH = photo.height.coerceAtLeast(1).toFloat()

    // Keep latest offsets readable inside pointerInput
    val latestLeft = remember { mutableStateOf(leftEye) }.apply { value = leftEye }
    val latestRight = remember { mutableStateOf(rightEye) }.apply { value = rightEye }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0E1211))
            .onSizeChanged { boxSize = it }
            .pointerInput(photo.id, boxSize) {
                detectDragGestures(
                    onDragStart = { start ->
                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectDragGestures
                        val fit = computeFitRect(imgW, imgH, boxSize.width.toFloat(), boxSize.height.toFloat())
                        val ls = Offset(fit.offsetX + latestLeft.value.x * fit.scale, fit.offsetY + latestLeft.value.y * fit.scale)
                        val rs = Offset(fit.offsetX + latestRight.value.x * fit.scale, fit.offsetY + latestRight.value.y * fit.scale)
                        val dl = hypot((start.x - ls.x).toDouble(), (start.y - ls.y).toDouble())
                        val dr = hypot((start.x - rs.x).toDouble(), (start.y - rs.y).toDouble())
                        activeHandle = if (dl <= dr) 1 else 2
                    },
                    onDragEnd = { activeHandle = 0 },
                    onDragCancel = { activeHandle = 0 },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        if (boxSize.width <= 0 || boxSize.height <= 0) return@detectDragGestures
                        val fit = computeFitRect(imgW, imgH, boxSize.width.toFloat(), boxSize.height.toFloat())
                        val dx = dragAmount.x / fit.scale
                        val dy = dragAmount.y / fit.scale
                        if (activeHandle == 1) {
                            val nl = Offset(
                                (latestLeft.value.x + dx).coerceIn(0f, imgW),
                                (latestLeft.value.y + dy).coerceIn(0f, imgH)
                            )
                            onEyesChanged(nl, latestRight.value)
                        } else if (activeHandle == 2) {
                            val nr = Offset(
                                (latestRight.value.x + dx).coerceIn(0f, imgW),
                                (latestRight.value.y + dy).coerceIn(0f, imgH)
                            )
                            onEyesChanged(latestLeft.value, nr)
                        }
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            Canvas(modifier = Modifier.fillMaxSize()) {
                val fit = computeFitRect(imgW, imgH, size.width, size.height)
                val lPos = Offset(fit.offsetX + leftEye.x * fit.scale, fit.offsetY + leftEye.y * fit.scale)
                val rPos = Offset(fit.offsetX + rightEye.x * fit.scale, fit.offsetY + rightEye.y * fit.scale)

                drawLine(EmeraldPrimaryDark.copy(alpha = 0.85f), lPos, rPos, strokeWidth = 4f)

                listOf(lPos to EmeraldPrimaryDark, rPos to Color(0xFF4CC9F0)).forEach { (center, col) ->
                    drawCircle(col.copy(alpha = 0.22f), radius = 36f, center = center)
                    drawCircle(col, radius = 36f, center = center, style = Stroke(width = 4f))
                    drawLine(col, Offset(center.x - 16f, center.y), Offset(center.x + 16f, center.y), strokeWidth = 3f)
                    drawLine(col, Offset(center.x, center.y - 16f), Offset(center.x, center.y + 16f), strokeWidth = 3f)
                    drawCircle(Color.White, radius = 4f, center = center)
                }
            }
        }
        Surface(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(10.dp),
            shape = CircleShape,
            color = Color.Black.copy(alpha = 0.65f)
        ) {
            Text(
                text = "Drag the two crosshairs onto the left and right eyes",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun AlignedPreviewCanvas(
    photo: PhotoEntry,
    bitmap: Bitmap?,
    config: RenderConfig,
    showGuides: Boolean
) {
    val alignment = photo.activeAlignment
    var rendered by remember(photo.id, alignment, showGuides, config) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(bitmap, alignment, showGuides, config) {
        if (bitmap == null || bitmap.isRecycled || alignment == null) {
            rendered = null
            return@LaunchedEffect
        }
        rendered = withContext(Dispatchers.Default) {
            val scaleX = bitmap.width.toFloat() / photo.width.coerceAtLeast(1)
            val scaleY = bitmap.height.toFloat() / photo.height.coerceAtLeast(1)
            val scaled = alignment.copy(
                leftEyeX = alignment.leftEyeX * scaleX,
                leftEyeY = alignment.leftEyeY * scaleY,
                rightEyeX = alignment.rightEyeX * scaleX,
                rightEyeY = alignment.rightEyeY * scaleY,
                eyeCenterX = alignment.eyeCenterX * scaleX,
                eyeCenterY = alignment.eyeCenterY * scaleY,
                effectiveEyeDist = alignment.effectiveEyeDist * ((scaleX + scaleY) * 0.5f)
            )
            FrameCompositor.renderFrame(
                src = bitmap,
                alignment = scaled,
                lighting = photo.activeLighting,
                lightingRef = null,
                config = config,
                outWidth = 720,
                outHeight = (720f / config.aspectRatio.aspectFloat).toInt().coerceIn(400, 1280),
                drawAlignmentGuides = showGuides
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF0E1211)),
        contentAlignment = Alignment.Center
    ) {
        rendered?.let { bmp ->
            if (!bmp.isRecycled) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Aligned preview",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        } ?: Text(
            text = "No face alignment set yet.",
            color = Color.White.copy(alpha = 0.7f),
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private data class FitRect(val scale: Float, val offsetX: Float, val offsetY: Float)

private fun computeFitRect(srcW: Float, srcH: Float, dstW: Float, dstH: Float): FitRect {
    val scale = min(dstW / srcW, dstH / srcH)
    val ox = (dstW - srcW * scale) * 0.5f
    val oy = (dstH - srcH * scale) * 0.5f
    return FitRect(scale, ox, oy)
}
