package com.agelapse.app.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.agelapse.app.ui.screens.computeFitViewportSize
import com.agelapse.app.ui.theme.EmeraldPrimaryDark
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

enum class CompareStyle(val label: String) {
    OVERLAY("Overlay"),
    SPLIT("Split"),
    FLICKER("Flicker")
}

/**
 * Interactive overlay / split-wipe / flicker comparison of any two aligned frames
 * (defaulting to Baseplate vs New Photo).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BaseplateComparisonView(
    baseplateBitmap: Bitmap?,
    candidateBitmap: Bitmap?,
    modifier: Modifier = Modifier,
    baseLabel: String = "Baseplate",
    candidateLabel: String = "New Photo",
    baseShortLabel: String = if (baseLabel == "Baseplate") "Base" else baseLabel,
    candidateShortLabel: String = if (candidateLabel == "New Photo") "New" else candidateLabel,
    aspectRatio: Float = 1f
) {
    var style by remember { mutableStateOf(CompareStyle.OVERLAY) }
    var overlayAlpha by remember { mutableFloatStateOf(0.5f) }
    var splitFraction by remember { mutableFloatStateOf(0.5f) }
    var showCandidateFlicker by remember { mutableStateOf(true) }
    var canvasWidthPx by remember { mutableFloatStateOf(1f) }

    LaunchedEffect(style) {
        if (style != CompareStyle.FLICKER) return@LaunchedEffect
        while (true) {
            delay(380L)
            showCandidateFlicker = !showCandidateFlicker
        }
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center
        ) {
            val (fitW, fitH) = computeFitViewportSize(
                maxWidth = maxWidth.value,
                maxHeight = maxHeight.value,
                aspectRatio = aspectRatio
            )
            Box(
                modifier = Modifier
                    .width(fitW.dp)
                    .height(fitH.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xFF0E1211))
                    .onSizeChanged { canvasWidthPx = it.width.coerceAtLeast(1).toFloat() }
                    .pointerInput(style) {
                        if (style == CompareStyle.SPLIT) {
                            detectHorizontalDragGestures { change, dragAmount ->
                                change.consume()
                                splitFraction = (splitFraction + dragAmount / canvasWidthPx).coerceIn(0.05f, 0.95f)
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (baseplateBitmap != null && !baseplateBitmap.isRecycled &&
                    candidateBitmap != null && !candidateBitmap.isRecycled
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val dst = IntSize(size.width.roundToInt(), size.height.roundToInt())
                        when (style) {
                            CompareStyle.OVERLAY -> {
                                drawImage(baseplateBitmap.asImageBitmap(), dstOffset = IntOffset.Zero, dstSize = dst)
                                drawImage(
                                    candidateBitmap.asImageBitmap(),
                                    dstOffset = IntOffset.Zero,
                                    dstSize = dst,
                                    alpha = overlayAlpha
                                )
                            }
                            CompareStyle.SPLIT -> {
                                val splitX = size.width * splitFraction
                                clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
                                    drawImage(baseplateBitmap.asImageBitmap(), dstOffset = IntOffset.Zero, dstSize = dst)
                                }
                                clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
                                    drawImage(candidateBitmap.asImageBitmap(), dstOffset = IntOffset.Zero, dstSize = dst)
                                }
                                drawLine(
                                    color = EmeraldPrimaryDark,
                                    start = Offset(splitX, 0f),
                                    end = Offset(splitX, size.height),
                                    strokeWidth = 4f
                                )
                                drawCircle(
                                    color = EmeraldPrimaryDark,
                                    radius = 18f,
                                    center = Offset(splitX, size.height * 0.5f)
                                )
                            }
                            CompareStyle.FLICKER -> {
                                val active = if (showCandidateFlicker) candidateBitmap else baseplateBitmap
                                drawImage(active.asImageBitmap(), dstOffset = IntOffset.Zero, dstSize = dst)
                            }
                        }
                    }

                    // Corner indicator pills
                    when (style) {
                        CompareStyle.SPLIT -> {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(10.dp),
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.62f)
                            ) {
                                Text(
                                    text = baseLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(10.dp),
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.62f)
                            ) {
                                Text(
                                    text = candidateLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = EmeraldPrimaryDark,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                        CompareStyle.FLICKER -> {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(10.dp),
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.68f)
                            ) {
                                Text(
                                    text = if (showCandidateFlicker) candidateLabel else baseLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (showCandidateFlicker) EmeraldPrimaryDark else Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                )
                            }
                        }
                        CompareStyle.OVERLAY -> Unit
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            CompareStyle.entries.forEachIndexed { idx, item ->
                SegmentedButton(
                    selected = style == item,
                    onClick = { style = item },
                    shape = SegmentedButtonDefaults.itemShape(idx, CompareStyle.entries.size),
                    label = { Text(item.label, style = MaterialTheme.typography.labelMedium) }
                )
            }
        }

        if (style == CompareStyle.OVERLAY) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = baseShortLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Slider(
                    value = overlayAlpha,
                    onValueChange = { overlayAlpha = it },
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = candidateShortLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1
                )
            }
        } else if (style == CompareStyle.SPLIT) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Drag across the photo to compare $baseShortLabel vs $candidateShortLabel",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
