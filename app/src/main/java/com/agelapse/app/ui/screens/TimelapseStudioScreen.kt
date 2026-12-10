package com.agelapse.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Compare
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.agelapse.app.alignment.HybridFaceAnalyzer
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.AspectRatioPreset
import com.agelapse.app.model.BlendPreset
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.LightingPreset
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.TrackerCardLayout
import com.agelapse.app.render.FrameCompositor
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.theme.EmeraldPrimaryDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

private const val STUDIO_HIRES_EDGE_PX = 960
private const val STUDIO_SCRUB_EDGE_PX = 384
private const val STUDIO_HIRES_MAX_BYTES = 140 * 1024 * 1024
private const val STUDIO_SCRUB_MAX_BYTES = 32 * 1024 * 1024
private const val STUDIO_PREFETCH_AHEAD = 64
private const val STUDIO_PREFETCH_BEHIND = 12

private data class PreloadedLiveFrame(
    val photo: PhotoEntry,
    val srcBitmap: Bitmap,
    val blurredBackdrop: Bitmap,
    val scaledAlignment: FaceAlignment,
    val lighting: LightingStats
) {
    val approxBytes: Int
        get() = srcBitmap.byteCount + blurredBackdrop.byteCount
}

/**
 * Returns sequence indices to prefetch in priority order: center first, then immediate neighbors
 * and lookahead frames ahead of playback, wrapping cleanly modulo [totalCount].
 */
internal fun computeStudioPrefetchOrder(
    centerIndex: Int,
    totalCount: Int,
    ahead: Int = 10,
    behind: Int = 2
): List<Int> {
    if (totalCount <= 0) return emptyList()
    val safeCenter = ((centerIndex % totalCount) + totalCount) % totalCount
    val seen = HashSet<Int>(minOf(totalCount, ahead + behind + 1))
    val order = ArrayList<Int>(minOf(totalCount, ahead + behind + 1))
    fun addIdx(raw: Int) {
        val idx = ((raw % totalCount) + totalCount) % totalCount
        if (seen.add(idx)) order.add(idx)
    }
    addIdx(safeCenter)
    if (ahead >= 1) addIdx(safeCenter + 1)
    if (behind >= 1) addIdx(safeCenter - 1)
    for (step in 2..ahead) addIdx(safeCenter + step)
    for (step in 2..behind) addIdx(safeCenter - step)
    return order
}

private fun decodeLiveFrame(
    photo: PhotoEntry,
    file: File,
    maxEdgePx: Int,
    computeBlur: Boolean,
    upgradeLighting: Boolean
): Pair<PreloadedLiveFrame, LightingStats?>? {
    val align = photo.activeAlignment ?: return null
    val src = ImageUtils.decodeSampledBitmap(
        file = file,
        maxLongEdge = maxEdgePx,
        preferredConfig = Bitmap.Config.RGB_565
    ) ?: return null
    val sx = src.width.toFloat() / photo.width.coerceAtLeast(1)
    val sy = src.height.toFloat() / photo.height.coerceAtLeast(1)
    val scaledAlign = align.copy(
        leftEyeX = align.leftEyeX * sx,
        leftEyeY = align.leftEyeY * sy,
        rightEyeX = align.rightEyeX * sx,
        rightEyeY = align.rightEyeY * sy,
        eyeCenterX = align.eyeCenterX * sx,
        eyeCenterY = align.eyeCenterY * sy,
        effectiveEyeDist = align.effectiveEyeDist * ((sx + sy) * 0.5f)
    )
    var upgraded: LightingStats? = null
    val lighting = if (!upgradeLighting || photo.activeLighting.sampledV2) {
        photo.activeLighting
    } else {
        // Ensure legacy lighting backfill samples at >= 640px (matching VideoExporter) so
        // midtone contrast spread isn't softened by tiny 192px scrub thumbnails.
        val sampleBmp = if (maxEdgePx >= 640) src else ImageUtils.decodeSampledBitmap(file, 640) ?: src
        val fresh = try {
            val sampleAlign = if (sampleBmp === src) {
                scaledAlign
            } else {
                val lsx = sampleBmp.width.toFloat() / photo.width.coerceAtLeast(1)
                val lsy = sampleBmp.height.toFloat() / photo.height.coerceAtLeast(1)
                align.copy(
                    leftEyeX = align.leftEyeX * lsx,
                    leftEyeY = align.leftEyeY * lsy,
                    rightEyeX = align.rightEyeX * lsx,
                    rightEyeY = align.rightEyeY * lsy,
                    eyeCenterX = align.eyeCenterX * lsx,
                    eyeCenterY = align.eyeCenterY * lsy,
                    effectiveEyeDist = align.effectiveEyeDist * ((lsx + lsy) * 0.5f)
                )
            }
            HybridFaceAnalyzer.sampleFaceLightingFromBitmap(sampleBmp, sampleAlign)
        } finally {
            if (sampleBmp !== src) sampleBmp.recycle()
        }
        if (fresh.sampledV2) {
            upgraded = fresh
            fresh
        } else {
            photo.activeLighting
        }
    }
    val blurred = if (computeBlur) {
        FrameCompositor.createBlurredBackdropBitmap(src)
    } else {
        src
    }
    return PreloadedLiveFrame(photo, src, blurred, scaledAlign, lighting) to upgraded
}

internal fun computeFitViewportSize(
    maxWidth: Float,
    maxHeight: Float,
    aspectRatio: Float
): Pair<Float, Float> {
    if (maxWidth <= 0f || maxHeight <= 0f || aspectRatio <= 0f) return 0f to 0f
    val containerAspect = maxWidth / maxHeight
    return if (containerAspect > aspectRatio) {
        (maxHeight * aspectRatio) to maxHeight
    } else {
        maxWidth to (maxWidth / aspectRatio)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalCoroutinesApi::class)
@Composable
fun TimelapseStudioScreen(
    viewModel: AgelapseViewModel,
    projectId: String
) {
    val projects by viewModel.projects.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val exportProgress by viewModel.exportProgress.collectAsState()
    val project = projects.find { it.id == projectId } ?: run {
        LaunchedEffect(Unit) { viewModel.navigateBack() }
        return
    }

    val activePhotos = remember(project.photos, project.sortOrder) { project.activePhotos }
    var config by remember(project.id) { mutableStateOf(project.renderConfig) }

    // Debounced persistence so 60fps dragging/slider scrubs never stall on disk I/O
    LaunchedEffect(config) {
        if (config != project.renderConfig) {
            delay(220L)
            viewModel.updateRenderConfig(project.id, config)
        }
    }

    val sequence = remember(activePhotos, config.boomerang) {
        if (config.boomerang && activePhotos.size > 2) {
            activePhotos + activePhotos.subList(1, activePhotos.size - 1).reversed()
        } else {
            activePhotos
        }
    }

    val firstMillis = remember(activePhotos) {
        activePhotos.minOfOrNull { it.capturedAtMillis } ?: 0L
    }
    val activePhotoIndexById = remember(activePhotos) {
        activePhotos.withIndex().associate { (i, p) -> p.id to i }
    }

    // Two-tier memory-bounded frame cache (RGB_565 cuts RAM in half):
    // 1. hiResCache holds up to ~140 MB (~85 full 960px frames + blurred backdrops)
    // 2. scrubCache holds up to ~32 MB of 384px + blurred fallback frames for instant distant scrubs
    val hiResCache = remember { LinkedHashMap<String, PreloadedLiveFrame>(64, 0.75f, true) }
    var hiResCacheBytes by remember { mutableIntStateOf(0) }
    val scrubCache = remember { LinkedHashMap<String, PreloadedLiveFrame>(64, 0.75f, true) }
    var scrubCacheBytes by remember { mutableIntStateOf(0) }
    var cacheRevision by remember { mutableIntStateOf(0) }
    var lightingOverrides by remember(project.id) { mutableStateOf<Map<String, LightingStats>>(emptyMap()) }
    var isLoadingAssets by remember { mutableStateOf(true) }
    val drawScratch = remember { FrameCompositor.DrawScratch() }

    val lightingRefs = remember(activePhotos, lightingOverrides) {
        FrameCompositor.computePerPhotoLightingReferences(
            photos = activePhotos,
            lightingOverride = lightingOverrides
        )
    }

    val photoDataKey = remember(activePhotos) {
        activePhotos.map {
            listOf(it.id, it.fileName, it.activeAlignment, it.selectedFaceIndex, it.extraRotationDeg)
        }
    }

    // Restore exact frame position when returning from PhotoInspector or CompareFrames
    val initialBookmark = remember(project.id) { viewModel.consumeStudioBookmark(project.id) }
    var isPlaying by remember(project.id) {
        mutableStateOf(initialBookmark?.wasPlaying ?: true)
    }
    var playhead by remember(project.id) {
        val restoredIndex = initialBookmark?.photoId?.let { id ->
            sequence.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        } ?: 0
        mutableFloatStateOf(restoredIndex.toFloat())
    }

    // Track latest integer playhead without cancelling in-flight frame decodes
    val latestCurIdx = remember { AtomicInteger(0) }
    val prefetchWake = remember { Channel<Unit>(Channel.CONFLATED) }

    // Clamp playhead if sequence shrinks (e.g., after deleting or excluding a frame)
    LaunchedEffect(sequence.size) {
        if (sequence.isNotEmpty() && playhead >= sequence.size.toFloat()) {
            playhead = (sequence.size - 1).toFloat().coerceAtLeast(0f)
        }
    }

    val curIdx = floor(playhead).toInt().coerceIn(0, (sequence.size - 1).coerceAtLeast(0))
    if (latestCurIdx.getAndSet(curIdx) != curIdx) {
        prefetchWake.trySend(Unit)
    }

    // Persistent, non-cancelling parallel hi-res prefetch loop (never aborts mid-decode at 60 fps!)
    LaunchedEffect(photoDataKey, sequence.size) {
        hiResCache.clear()
        hiResCacheBytes = 0
        scrubCache.clear()
        scrubCacheBytes = 0
        cacheRevision++

        if (sequence.isEmpty()) {
            isLoadingAssets = false
            return@LaunchedEffect
        }
        isLoadingAssets = true

        val decodeDispatcher = Dispatchers.Default.limitedParallelism(3)
        val pendingUpgrades = LinkedHashMap<String, LightingStats>()

        suspend fun flushLightingUpgrades() {
            if (pendingUpgrades.isEmpty()) return
            val snapshot = LinkedHashMap(pendingUpgrades)
            pendingUpgrades.clear()
            lightingOverrides = lightingOverrides + snapshot
            viewModel.repository.updatePhotoLightingStats(project.id, snapshot)
        }

        while (true) {
            ensureActive()
            val center = latestCurIdx.get().coerceIn(0, sequence.size - 1)
            val order = computeStudioPrefetchOrder(
                centerIndex = center,
                totalCount = sequence.size,
                ahead = STUDIO_PREFETCH_AHEAD,
                behind = STUDIO_PREFETCH_BEHIND
            )
            val activeWindowPhotoIds = HashSet<String>(order.size)
            val missing = ArrayList<PhotoEntry>(3)
            val missingSeen = HashSet<String>(4)
            for (seqIdx in order) {
                val p = sequence.getOrNull(seqIdx) ?: continue
                activeWindowPhotoIds.add(p.id)
                if (p.id !in hiResCache && missing.size < 3 && missingSeen.add(p.id)) {
                    missing.add(p)
                }
            }

            if (missing.isEmpty()) {
                isLoadingAssets = false
                flushLightingUpgrades()
                // Wait until playhead moves to a region with uncached frames
                prefetchWake.receive()
                continue
            }

            val batchResults = coroutineScope {
                missing.map { photo ->
                    async(decodeDispatcher) {
                        val file = viewModel.repository.photoFile(project.id, photo.fileName)
                        decodeLiveFrame(
                            photo = photo,
                            file = file,
                            maxEdgePx = STUDIO_HIRES_EDGE_PX,
                            computeBlur = true,
                            upgradeLighting = !photo.activeLighting.sampledV2 && photo.id !in lightingOverrides
                        )?.let { photo.id to it }
                    }
                }.awaitAll()
            }

            var addedAny = false
            for (item in batchResults) {
                if (item == null) continue
                val (photoId, pair) = item
                val (frame, upgraded) = pair
                if (upgraded != null) {
                    pendingUpgrades[photoId] = upgraded
                }
                val frameBytes = frame.approxBytes
                // Evict oldest frames outside the active playback window first so loops never thrash
                while (hiResCache.isNotEmpty() && hiResCacheBytes + frameBytes > STUDIO_HIRES_MAX_BYTES) {
                    var evictKey: String? = null
                    for (key in hiResCache.keys) {
                        if (key !in activeWindowPhotoIds) {
                            evictKey = key
                            break
                        }
                    }
                    if (evictKey == null) {
                        // All cached frames are inside active window; stop growing past ceiling
                        break
                    }
                    val removed = hiResCache.remove(evictKey)
                    if (removed != null) {
                        hiResCacheBytes = (hiResCacheBytes - removed.approxBytes).coerceAtLeast(0)
                    }
                }
                if (hiResCacheBytes + frameBytes <= STUDIO_HIRES_MAX_BYTES || hiResCache.isEmpty()) {
                    val prev = hiResCache.put(photoId, frame)
                    if (prev != null) {
                        hiResCacheBytes = (hiResCacheBytes - prev.approxBytes).coerceAtLeast(0)
                    }
                    hiResCacheBytes += frameBytes
                    addedAny = true
                }
            }

            val centerId = sequence.getOrNull(latestCurIdx.get().coerceIn(0, sequence.size - 1))?.id
            if (isLoadingAssets && (centerId == null || centerId in hiResCache || !addedAny)) {
                isLoadingAssets = false
            }
            if (addedAny) {
                cacheRevision++
            } else {
                // Ceiling reached for current window; wait until playhead shifts
                flushLightingUpgrades()
                prefetchWake.receive()
            }
        }
    }

    // Background 384px + blurred scrub cache for instant distant scrubbing on very large (>85 photo) projects
    LaunchedEffect(photoDataKey) {
        if (activePhotos.size <= 40) return@LaunchedEffect
        delay(350L) // Let initial hi-res frames decode first with zero contention
        val pendingUpgrades = LinkedHashMap<String, LightingStats>()
        for (photo in activePhotos) {
            ensureActive()
            if (photo.id in hiResCache || photo.id in scrubCache) continue
            val file = viewModel.repository.photoFile(project.id, photo.fileName)
            val decoded = withContext(Dispatchers.Default) {
                decodeLiveFrame(
                    photo = photo,
                    file = file,
                    maxEdgePx = STUDIO_SCRUB_EDGE_PX,
                    computeBlur = true,
                    upgradeLighting = !photo.activeLighting.sampledV2 && photo.id !in lightingOverrides
                )
            } ?: continue
            val (frame, upgraded) = decoded
            if (upgraded != null) {
                pendingUpgrades[photo.id] = upgraded
            }
            val frameBytes = frame.approxBytes
            while (scrubCache.isNotEmpty() && scrubCacheBytes + frameBytes > STUDIO_SCRUB_MAX_BYTES) {
                val eldest = scrubCache.entries.iterator().next()
                scrubCacheBytes = (scrubCacheBytes - eldest.value.approxBytes).coerceAtLeast(0)
                scrubCache.remove(eldest.key)
            }
            scrubCache[photo.id] = frame
            scrubCacheBytes += frameBytes
            cacheRevision++
        }
        if (pendingUpgrades.isNotEmpty()) {
            lightingOverrides = lightingOverrides + pendingUpgrades
            viewModel.repository.updatePhotoLightingStats(project.id, pendingUpgrades)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            hiResCache.clear()
            hiResCacheBytes = 0
            scrubCache.clear()
            scrubCacheBytes = 0
        }
    }

    // VSync-locked Playback Loop (runs at display refresh rate, up to 60 photos/sec)
    LaunchedEffect(isPlaying, isLoadingAssets, config.fps, sequence.size) {
        if (!isPlaying || isLoadingAssets || sequence.size <= 1) return@LaunchedEffect
        var lastNs = 0L
        while (true) {
            withFrameNanos { frameNs ->
                if (lastNs != 0L) {
                    val dtSec = ((frameNs - lastNs) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.1f)
                    val maxPos = sequence.size.toFloat()
                    playhead = (playhead + dtSec * config.fps.toFloat()) % maxPos
                }
                lastNs = frameNs
            }
        }
    }

    var selectedTab by remember { mutableIntStateOf(0) } // 0 = Speed & Crop, 1 = Zoom & Offset, 2 = Look
    var controlsExpanded by remember { mutableStateOf(true) }
    var previewCanvasSize by remember { mutableStateOf(IntSize.Zero) }
    var isDraggingPreview by remember { mutableStateOf(false) }

    val durationSec = if (sequence.isEmpty()) 0f else max(1f, sequence.size.toFloat() / config.fps.toFloat())
    val curPhoto = sequence.getOrNull(curIdx)
    val curDate = remember(curPhoto?.capturedAtMillis, settings.dayStartHour) {
        curPhoto?.capturedAtMillis?.let {
            FrameCompositor.formatProjectDate(it, settings.dayStartHour)
        } ?: ""
    }

    val comparableCount = remember(project.photos, project.standaloneBaseplate) {
        val alignedPhotos = project.photos.count { it.activeAlignment != null }
        val standaloneExtra = if (project.standaloneBaseplate?.activeAlignment != null) 1 else 0
        alignedPhotos + standaloneExtra
    }

    val hasCustomFraming = abs(config.offsetX) > 0.005f || abs(config.offsetY) > 0.005f || abs(config.faceSize - 0.26f) > 0.01f

    // Keep latest config accessible inside pointerInput without restarting gesture detector
    val latestConfig = remember { mutableStateOf(config) }.apply { value = config }

    fun stepFrame(delta: Int) {
        if (sequence.isEmpty()) return
        isPlaying = false
        val next = (curIdx + delta + sequence.size) % sequence.size
        playhead = next.toFloat()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // Top Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { viewModel.navigateBack() }) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text("Timelapse", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = "${sequence.size} frames · ${"%.1f".format(durationSec)}s · ${config.fps} fps",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Button(
                    onClick = {
                        viewModel.exportTimelapse(project.copy(renderConfig = config))
                    },
                    enabled = activePhotos.isNotEmpty() && exportProgress == null,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                    modifier = Modifier.padding(end = 6.dp)
                ) {
                    Text("SAVE", style = MaterialTheme.typography.labelLarge)
                }
            }

            // Full-Fit Real-Time Interactive Preview Stage (expands to fill all remaining screen space!)
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                val (fitW, fitH) = computeFitViewportSize(
                    maxWidth = maxWidth.value,
                    maxHeight = maxHeight.value,
                    aspectRatio = config.aspectRatio.aspectFloat
                )
                Box(
                    modifier = Modifier
                        .width(fitW.dp)
                        .height(fitH.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0E1211))
                        .onSizeChanged { previewCanvasSize = it }
                        .pointerInput(previewCanvasSize) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val w = previewCanvasSize.width.coerceAtLeast(1).toFloat()
                                val h = previewCanvasSize.height.coerceAtLeast(1).toFloat()
                                val cur = latestConfig.value
                                val nextX = (cur.offsetX + pan.x / w).coerceIn(-0.25f, 0.25f)
                                val nextY = (cur.offsetY + pan.y / h).coerceIn(-0.25f, 0.25f)
                                val nextZoom = (cur.faceSize * zoom).coerceIn(0.08f, 0.50f)
                                isDraggingPreview = true
                                config = cur.copy(
                                    offsetX = nextX,
                                    offsetY = nextY,
                                    faceSize = nextZoom
                                )
                            }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (sequence.isNotEmpty()) {
                        val weights = FrameCompositor.computeBlendWeights(
                            exactPos = playhead,
                            frameCount = sequence.size,
                            blendStrength = config.blendStrength,
                            wrapLoop = true
                        )
                        val primaryPhoto = weights.firstOrNull()?.first?.let { sequence.getOrNull(it) }
                        val topStamps = remember(
                            primaryPhoto?.id,
                            config.showDayCounterStamp,
                            config.showWeekCounterStamp,
                            config.showMonthCounterStamp,
                            config.showElapsedStamp,
                            config.showDateStamp,
                            config.showTimeStamp,
                            config.showPhotoCounterStamp,
                            config.showProgressStamp,
                            firstMillis,
                            settings.dayStartHour,
                            activePhotos.size
                        ) {
                            primaryPhoto?.let {
                                FrameCompositor.formatStamps(
                                    config = config,
                                    photoMillis = it.capturedAtMillis,
                                    firstPhotoMillis = firstMillis,
                                    dayStartHour = settings.dayStartHour,
                                    photoIndex = activePhotoIndexById[it.id] ?: 0,
                                    totalPhotos = activePhotos.size
                                )
                            }.orEmpty()
                        }
                        // Observe cacheRevision so Canvas redraws as prefetched frames finish decoding
                        val rev = cacheRevision
                        val lastDrawnHolder = remember(photoDataKey) { arrayOfNulls<PreloadedLiveFrame>(1) }

                        Canvas(modifier = Modifier.fillMaxSize()) {
                            @Suppress("UNUSED_VARIABLE")
                            val observeRev = rev
                            val outW = size.width.roundToInt().coerceAtLeast(1)
                            val outH = size.height.roundToInt().coerceAtLeast(1)
                            drawIntoCanvas { canvas ->
                                val nc = canvas.nativeCanvas
                                var accumWeight = 0f
                                var drawnLayers = 0
                                weights.forEach { (frameIdx, weight) ->
                                    val photo = sequence.getOrNull(frameIdx) ?: return@forEach
                                    val frame = hiResCache[photo.id] ?: scrubCache[photo.id] ?: return@forEach
                                    if (weight <= 0.004f) return@forEach
                                    val effectiveLighting = lightingOverrides[photo.id] ?: frame.lighting
                                    accumWeight += weight
                                    if (drawnLayers == 0) {
                                        lastDrawnHolder[0] = frame
                                        FrameCompositor.drawLiveFrameFast(
                                            canvas = nc,
                                            src = frame.srcBitmap,
                                            preBlurredBackdrop = frame.blurredBackdrop,
                                            alignment = frame.scaledAlignment,
                                            lighting = effectiveLighting,
                                            lightingRef = lightingRefs[frame.photo.id],
                                            config = config,
                                            outWidth = outW,
                                            outHeight = outH,
                                            dateLabel = null,
                                            scratch = drawScratch
                                        )
                                    } else {
                                        val alpha = ((weight / accumWeight) * 255f).roundToInt().coerceIn(0, 255)
                                        val save = nc.saveLayerAlpha(0f, 0f, outW.toFloat(), outH.toFloat(), alpha)
                                        FrameCompositor.drawLiveFrameFast(
                                            canvas = nc,
                                            src = frame.srcBitmap,
                                            preBlurredBackdrop = frame.blurredBackdrop,
                                            alignment = frame.scaledAlignment,
                                            lighting = effectiveLighting,
                                            lightingRef = lightingRefs[frame.photo.id],
                                            config = config,
                                            outWidth = outW,
                                            outHeight = outH,
                                            dateLabel = null,
                                            scratch = drawScratch
                                        )
                                        nc.restoreToCount(save)
                                    }
                                    drawnLayers++
                                }
                                // Hold previous frame if target frame is still decoding so playback never flashes black
                                if (drawnLayers == 0) {
                                    val fallback = lastDrawnHolder[0]
                                    if (fallback != null && !fallback.srcBitmap.isRecycled) {
                                        val effectiveLighting = lightingOverrides[fallback.photo.id] ?: fallback.lighting
                                        FrameCompositor.drawLiveFrameFast(
                                            canvas = nc,
                                            src = fallback.srcBitmap,
                                            preBlurredBackdrop = fallback.blurredBackdrop,
                                            alignment = fallback.scaledAlignment,
                                            lighting = effectiveLighting,
                                            lightingRef = lightingRefs[fallback.photo.id],
                                            config = config,
                                            outWidth = outW,
                                            outHeight = outH,
                                            dateLabel = null,
                                            scratch = drawScratch
                                        )
                                        drawnLayers = 1
                                    }
                                }
                                // Draw crisp tracker cards once on top of blended layers so text never ghosts
                                if (topStamps.isNotEmpty() && drawnLayers > 0) {
                                    FrameCompositor.drawStamps(
                                        canvas = nc,
                                        outWidth = outW,
                                        outHeight = outH,
                                        stamps = topStamps,
                                        layout = config.trackerCardLayout,
                                        scratch = drawScratch
                                    )
                                }
                            }

                            // Subtle alignment center ticks when user has non-zero drag offset on Zoom & Offset tab
                            if (controlsExpanded && selectedTab == 1 && (abs(config.offsetX) > 0.004f || abs(config.offsetY) > 0.004f)) {
                                drawLine(
                                    color = EmeraldPrimaryDark.copy(alpha = 0.28f),
                                    start = Offset(size.width * 0.5f, 0f),
                                    end = Offset(size.width * 0.5f, size.height),
                                    strokeWidth = 1.5f
                                )
                                drawLine(
                                    color = EmeraldPrimaryDark.copy(alpha = 0.28f),
                                    start = Offset(0f, size.height * config.eyeVerticalAnchor),
                                    end = Offset(size.width, size.height * config.eyeVerticalAnchor),
                                    strokeWidth = 1.5f
                                )
                            }
                        }
                    }

                    if (isLoadingAssets) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 3.dp)
                        }
                    }

                    if (controlsExpanded && selectedTab == 1 && !isLoadingAssets && !isDraggingPreview) {
                        Surface(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 8.dp),
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.55f)
                        ) {
                            Text(
                                text = "Drag to offset · Pinch to zoom",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    // Toggle collapse/expand controls for maximum full-screen viewport
                    Surface(
                        onClick = { controlsExpanded = !controlsExpanded },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp),
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.54f)
                    ) {
                        Icon(
                            imageVector = if (controlsExpanded) Icons.Outlined.Fullscreen else Icons.Outlined.FullscreenExit,
                            contentDescription = if (controlsExpanded) "Expand viewport" else "Show controls",
                            tint = Color.White,
                            modifier = Modifier
                                .padding(7.dp)
                                .size(18.dp)
                        )
                    }
                }
            }

            // Playback Scrubber + Frame Step Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = { isPlaying = !isPlaying },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                        contentDescription = if (isPlaying) "Pause" else "Play"
                    )
                }
                IconButton(
                    onClick = { stepFrame(-1) },
                    enabled = sequence.size > 1,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous frame")
                }
                Slider(
                    value = if (sequence.size <= 1) 0f else (playhead / sequence.size.toFloat()).coerceIn(0f, 1f),
                    onValueChange = { v ->
                        isPlaying = false
                        playhead = (v * sequence.size.toFloat()).coerceIn(0f, (sequence.size - 0.001f).coerceAtLeast(0f))
                    },
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = { stepFrame(1) },
                    enabled = sequence.size > 1,
                    modifier = Modifier.size(34.dp)
                ) {
                    Icon(Icons.Outlined.ChevronRight, contentDescription = "Next frame")
                }
                IconButton(
                    onClick = { config = config.copy(boomerang = !config.boomerang) },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        Icons.Outlined.Repeat,
                        contentDescription = "Boomerang loop",
                        tint = if (config.boomerang) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Current Frame Info + Direct Jump-to-Adjust & Compare Shortcuts
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (sequence.isNotEmpty()) "$curDate · ${curIdx + 1}/${sequence.size}" else "No frames",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (curPhoto != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (comparableCount >= 2) {
                            Surface(
                                onClick = {
                                    isPlaying = false
                                    viewModel.saveStudioBookmark(project.id, curPhoto.id, wasPlaying = false)
                                    val baseId = project.activeBaseplate?.id?.takeIf { it != curPhoto.id }
                                    viewModel.navigateTo(
                                        AppRoute.CompareFrames(
                                            projectId = project.id,
                                            initialLeftPhotoId = baseId,
                                            initialRightPhotoId = curPhoto.id
                                        )
                                    )
                                },
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceVariant
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Outlined.Compare,
                                        contentDescription = "Compare current frame",
                                        modifier = Modifier.size(14.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "Compare",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }

                        Surface(
                            onClick = {
                                isPlaying = false
                                viewModel.saveStudioBookmark(project.id, curPhoto.id, wasPlaying = false)
                                viewModel.navigateTo(AppRoute.PhotoInspector(project.id, curPhoto.id))
                            },
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    Icons.Outlined.Tune,
                                    contentDescription = "Adjust current frame",
                                    modifier = Modifier.size(14.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = "Edit Frame",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            // 3 Crisp Tabs: Speed & Crop | Zoom & Offset | Look (tap active tab again to collapse tray)
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp)
            ) {
                listOf("Speed & Crop", "Zoom & Offset", "Look").forEachIndexed { idx, label ->
                    SegmentedButton(
                        selected = controlsExpanded && selectedTab == idx,
                        onClick = {
                            if (controlsExpanded && selectedTab == idx) {
                                controlsExpanded = false
                            } else {
                                selectedTab = idx
                                controlsExpanded = true
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(idx, 3),
                        label = { Text(label, style = MaterialTheme.typography.labelMedium) }
                    )
                }
            }

            // Compact Collapsible Studio Controls Body (bounded height so viewport stays large!)
            AnimatedVisibility(visible = controlsExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (selectedTab) {
                        0 -> {
                            // FPS Slider (1..60)
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("Frames Per Second", style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        text = "${config.fps} fps",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = config.fps.toFloat(),
                                    onValueChange = { config = config.copy(fps = it.roundToInt().coerceIn(1, 60)) },
                                    valueRange = 1f..60f
                                )
                            }

                            // Aspect Ratio Pills
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Crop",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 4.dp)
                                )
                                AspectRatioPreset.entries.forEach { preset ->
                                    FilterChip(
                                        selected = config.aspectRatio == preset,
                                        onClick = { config = config.copy(aspectRatio = preset) },
                                        label = { Text(preset.label) }
                                    )
                                }
                            }

                            // Background Fill Style Pills
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Fill",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 4.dp)
                                )
                                EdgeFillStyle.entries.forEach { style ->
                                    FilterChip(
                                        selected = config.edgeFillStyle == style,
                                        onClick = { config = config.copy(edgeFillStyle = style) },
                                        label = { Text(style.label) }
                                    )
                                }
                            }
                        }

                        1 -> {
                            // Zoom Slider (real-time!)
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("Zoom", style = MaterialTheme.typography.labelLarge)
                                    val zoomPct = (config.faceSize / 0.26f * 100f).roundToInt()
                                    Text(
                                        text = "$zoomPct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = config.faceSize,
                                    onValueChange = { config = config.copy(faceSize = it) },
                                    valueRange = 0.08f..0.50f
                                )
                            }

                            // Horizontal Offset Slider
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("Horizontal Offset", style = MaterialTheme.typography.labelLarge)
                                    val xPct = (config.offsetX * 100f).roundToInt()
                                    Text(
                                        text = if (xPct > 0) "+$xPct%" else "$xPct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = config.offsetX,
                                    onValueChange = { config = config.copy(offsetX = it) },
                                    valueRange = -0.25f..0.25f
                                )
                            }

                            // Vertical Offset Slider
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text("Vertical Offset", style = MaterialTheme.typography.labelLarge)
                                    val yPct = (config.offsetY * 100f).roundToInt()
                                    Text(
                                        text = if (yPct > 0) "+$yPct%" else "$yPct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Slider(
                                    value = config.offsetY,
                                    onValueChange = { config = config.copy(offsetY = it) },
                                    valueRange = -0.25f..0.25f
                                )
                            }

                            if (hasCustomFraming) {
                                TextButton(
                                    onClick = {
                                        config = config.copy(faceSize = 0.26f, offsetX = 0f, offsetY = 0f)
                                    }
                                ) {
                                    Icon(Icons.Outlined.RestartAlt, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Reset zoom & offset")
                                }
                            }
                        }

                        else -> {
                            // Match Lighting Intensity Spectrum with pinned presets
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val lightingPct = (config.lightingStrength * 100f).roundToInt()
                                val matchedLighting = LightingPreset.entries.firstOrNull {
                                    abs(it.strength - config.lightingStrength) < 0.03f
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Match Lighting", style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        text = if (matchedLighting != null) "${matchedLighting.label} ($lightingPct%)" else "$lightingPct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    Slider(
                                        value = config.lightingStrength,
                                        onValueChange = { config = config.copy(lightingStrength = it.coerceIn(0f, 1f)) },
                                        valueRange = 0f..1f,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Canvas(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(10.dp)
                                            .align(Alignment.BottomCenter)
                                            .padding(horizontal = 10.dp)
                                    ) {
                                        LightingPreset.entries.forEach { preset ->
                                            val frac = preset.strength.coerceIn(0f, 1f)
                                            val x = size.width * frac
                                            val isActive = abs(preset.strength - config.lightingStrength) < 0.04f
                                            drawCircle(
                                                color = if (isActive) EmeraldPrimaryDark else Color.Gray.copy(alpha = 0.65f),
                                                radius = if (isActive) 5.5f else 3.5f,
                                                center = Offset(x, size.height * 0.5f)
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    LightingPreset.entries.forEach { preset ->
                                        val selected = abs(preset.strength - config.lightingStrength) < 0.04f
                                        FilterChip(
                                            selected = selected,
                                            onClick = { config = config.copy(lightingStrength = preset.strength) },
                                            label = { Text(preset.label, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                }
                            }

                            // Smooth Blend Slider with pinned presets
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val blendPct = (config.blendStrength * 100f).roundToInt()
                                val matchedPreset = BlendPreset.entries.firstOrNull {
                                    abs(it.strength - config.blendStrength) < 0.03f
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Smooth Blend", style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        text = if (matchedPreset != null) "${matchedPreset.label} ($blendPct%)" else "$blendPct%",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    Slider(
                                        value = config.blendStrength,
                                        onValueChange = { config = config.copy(blendStrength = it.coerceIn(0f, 1.5f)) },
                                        valueRange = 0f..1.5f,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Canvas(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(10.dp)
                                            .align(Alignment.BottomCenter)
                                            .padding(horizontal = 10.dp)
                                    ) {
                                        BlendPreset.entries.forEach { preset ->
                                            val frac = (preset.strength / 1.5f).coerceIn(0f, 1f)
                                            val x = size.width * frac
                                            val isActive = abs(preset.strength - config.blendStrength) < 0.04f
                                            drawCircle(
                                                color = if (isActive) EmeraldPrimaryDark else Color.Gray.copy(alpha = 0.65f),
                                                radius = if (isActive) 5.5f else 3.5f,
                                                center = Offset(x, size.height * 0.5f)
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    BlendPreset.entries.forEach { preset ->
                                        val selected = abs(preset.strength - config.blendStrength) < 0.04f
                                        FilterChip(
                                            selected = selected,
                                            onClick = { config = config.copy(blendStrength = preset.strength) },
                                            label = { Text(preset.label, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                }
                            }

                            // Tracker Cards & Card Layout (Stacked vs Merged)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Tracker Cards", style = MaterialTheme.typography.labelLarge)
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        TrackerCardLayout.entries.forEach { cardLayout ->
                                            FilterChip(
                                                selected = config.trackerCardLayout == cardLayout,
                                                onClick = { config = config.copy(trackerCardLayout = cardLayout) },
                                                label = { Text(cardLayout.label, style = MaterialTheme.typography.labelSmall) }
                                            )
                                        }
                                    }
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(0.dp)
                                ) {
                                    val trackerItems = listOf(
                                        Triple("Day #", config.showDayCounterStamp) {
                                            config = config.copy(showDayCounterStamp = !config.showDayCounterStamp)
                                        },
                                        Triple("Week #", config.showWeekCounterStamp) {
                                            config = config.copy(showWeekCounterStamp = !config.showWeekCounterStamp)
                                        },
                                        Triple("Month #", config.showMonthCounterStamp) {
                                            config = config.copy(showMonthCounterStamp = !config.showMonthCounterStamp)
                                        },
                                        Triple("Elapsed", config.showElapsedStamp) {
                                            config = config.copy(showElapsedStamp = !config.showElapsedStamp)
                                        },
                                        Triple("Date", config.showDateStamp) {
                                            config = config.copy(showDateStamp = !config.showDateStamp)
                                        },
                                        Triple("Time", config.showTimeStamp) {
                                            config = config.copy(showTimeStamp = !config.showTimeStamp)
                                        },
                                        Triple("Photo #", config.showPhotoCounterStamp) {
                                            config = config.copy(showPhotoCounterStamp = !config.showPhotoCounterStamp)
                                        },
                                        Triple("Progress", config.showProgressStamp) {
                                            config = config.copy(showProgressStamp = !config.showProgressStamp)
                                        }
                                    )
                                    trackerItems.forEach { (label, active, onToggle) ->
                                        FilterChip(
                                            selected = active,
                                            onClick = onToggle,
                                            leadingIcon = if (active) {
                                                { Icon(Icons.Outlined.Check, null, Modifier.size(15.dp)) }
                                            } else null,
                                            label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                        )
                                    }
                                }
                            }

                            // Export Quality
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "Quality",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(end = 4.dp)
                                )
                                FilterChip(
                                    selected = config.highQuality,
                                    onClick = { config = config.copy(highQuality = true) },
                                    label = { Text("1080p HD") }
                                )
                                FilterChip(
                                    selected = !config.highQuality,
                                    onClick = { config = config.copy(highQuality = false) },
                                    label = { Text("720p Fast") }
                                )
                            }
                        }
                    }
                }
            }
            if (!controlsExpanded) {
                Spacer(Modifier.height(6.dp))
            }
        }

        // Export Progress Overlay
        exportProgress?.let { progress ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier
                        .fillMaxWidth(0.8f)
                        .padding(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            "Rendering Timelapse",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "${(progress * 100f).roundToInt()}% · H.264 MP4",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(16.dp))
                        LinearProgressIndicator(
                            progress = { progress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(CircleShape)
                        )
                    }
                }
            }
        }
    }
}
