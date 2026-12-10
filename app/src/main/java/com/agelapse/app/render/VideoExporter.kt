package com.agelapse.app.render

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.agelapse.app.alignment.HybridFaceAnalyzer
import com.agelapse.app.data.AgelapseRepository
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.ExportedVideo
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.Project
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Hardware/software-compatible H.264 MP4 exporter with smooth crossfade interpolation,
 * boomerang support, lighting match, and zero watermark.
 */
object VideoExporter {

    private const val VIDEO_MIME = MediaFormat.MIMETYPE_VIDEO_AVC
    private const val MAX_PHOTO_FPS = 60

    internal fun resolveOutputFps(photoFps: Float, blendStrength: Float): Int =
        if (photoFps > 30f || (blendStrength > 0.01f && photoFps > 12f)) 60 else 30

    internal fun computeExportFrameWeights(
        videoFrameIndex: Int,
        outputFps: Int,
        photoFps: Float,
        frameCount: Int,
        blendStrength: Float,
        wrapLoop: Boolean
    ): List<Pair<Int, Float>> {
        val timeSec = videoFrameIndex.toDouble() / outputFps.toDouble()
        val exactPhotoPos = (timeSec * photoFps.toDouble()).toFloat()
        val photoStep = (photoFps.toDouble() / outputFps.toDouble()).toFloat()
        return FrameCompositor.computeIntegratedBlendWeights(
            startPos = exactPhotoPos,
            span = photoStep,
            frameCount = frameCount,
            blendStrength = blendStrength,
            wrapLoop = wrapLoop
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun exportProjectVideo(
        repository: AgelapseRepository,
        project: Project,
        onProgress: (Float) -> Unit
    ): ExportedVideo = withContext(Dispatchers.Default) {
        val basePhotos = project.activePhotos
        require(basePhotos.isNotEmpty()) { "Add at least one photo with a detected face before exporting." }

        val config = project.renderConfig
        val sequence: List<PhotoEntry> = if (config.boomerang && basePhotos.size > 2) {
            basePhotos + basePhotos.subList(1, basePhotos.size - 1).reversed()
        } else {
            basePhotos
        }

        val (rawW, rawH) = config.aspectRatio.exportDimensions(config.highQuality)
        // Multiple of 8 preserves exact 1080x1080 and 1080x1920 HD dimensions across H.264 encoders
        val width = (rawW / 8) * 8
        val height = (rawH / 8) * 8

        val exportId = UUID.randomUUID().toString()
        val videoFileName = "agelapse_${exportId.take(8)}.mp4"
        val thumbFileName = "agelapse_${exportId.take(8)}_thumb.jpg"
        val videoFile = repository.exportVideoFile(videoFileName)
        val thumbFile = repository.exportThumbFile(thumbFileName)
        videoFile.parentFile?.mkdirs()

        val lightingOverrides = LinkedHashMap<String, LightingStats>()
        if (config.matchLighting) {
            for (photo in basePhotos) {
                coroutineContext.ensureActive()
                val align = photo.activeAlignment ?: continue
                if (!photo.activeLighting.sampledV2) {
                    val srcFile = repository.photoFile(project.id, photo.fileName)
                    val small = ImageUtils.decodeSampledBitmap(srcFile, 640) ?: continue
                    try {
                        val sx = small.width.toFloat() / photo.width.coerceAtLeast(1)
                        val sy = small.height.toFloat() / photo.height.coerceAtLeast(1)
                        val scaledAlign = align.copy(
                            leftEyeX = align.leftEyeX * sx,
                            leftEyeY = align.leftEyeY * sy,
                            rightEyeX = align.rightEyeX * sx,
                            rightEyeY = align.rightEyeY * sy,
                            eyeCenterX = align.eyeCenterX * sx,
                            eyeCenterY = align.eyeCenterY * sy,
                            effectiveEyeDist = align.effectiveEyeDist * ((sx + sy) * 0.5f)
                        )
                        val sampled = HybridFaceAnalyzer.sampleFaceLightingFromBitmap(small, scaledAlign)
                        if (sampled.sampledV2) {
                            lightingOverrides[photo.id] = sampled
                        }
                    } finally {
                        small.recycle()
                    }
                }
            }
            if (lightingOverrides.isNotEmpty()) {
                repository.updatePhotoLightingStats(project.id, lightingOverrides)
            }
        }
        val lightingRefs = FrameCompositor.computePerPhotoLightingReferences(
            photos = basePhotos,
            lightingOverride = lightingOverrides
        )
        val firstPhotoMillis = basePhotos.minOf { it.capturedAtMillis }
        val photoIndexById = basePhotos.withIndex().associate { (i, p) -> p.id to i }
        val dayStartHour = repository.settings.value.dayStartHour

        // Duration in seconds: ensure at least 1.0s for very short sequences
        val photoFps = config.fps.coerceIn(1, MAX_PHOTO_FPS).toFloat()
        val blendStrength = config.blendStrength.coerceIn(0f, 1.5f)
        val outputFps = resolveOutputFps(photoFps, blendStrength)
        val totalDurationSec = max(1.0, sequence.size.toDouble() / photoFps.toDouble())
        val totalVideoFrames = max(outputFps, ceil(totalDurationSec * outputFps).toInt())

        val bitRate = when {
            outputFps >= 60 && config.highQuality -> 16_000_000
            outputFps >= 60 -> 9_000_000
            config.highQuality -> 10_000_000
            else -> 5_500_000
        }
        val format = MediaFormat.createVideoFormat(VIDEO_MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, outputFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val codec = MediaCodec.createEncoderByType(VIDEO_MIME)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var trackIndex = -1

        // Small 8-slot LRU cache keeps multi-frame temporal blending fast with bounded RAM
        val frameCache = object : LinkedHashMap<Int, Bitmap>(10, 0.75f, true) {}
        val inFlightRenders = HashMap<Int, Deferred<Bitmap>>()
        val renderDispatcher = Dispatchers.Default.limitedParallelism(2)
        val drawScratch = FrameCompositor.DrawScratch()
        val stampsCache = HashMap<String, List<String>>()
        var savedThumb = false

        fun renderSequenceBitmapUncached(clamped: Int): Bitmap {
            val photo = sequence[clamped]
            val alignment = photo.activeAlignment!!
            val srcFile = repository.photoFile(project.id, photo.fileName)
            val srcBmp = ImageUtils.decodeSampledBitmap(srcFile, max(width, height) * 2)
                ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            return try {
                FrameCompositor.renderFrame(
                    src = srcBmp,
                    alignment = alignment,
                    lighting = lightingOverrides[photo.id] ?: photo.activeLighting,
                    lightingRef = lightingRefs[photo.id],
                    config = config,
                    outWidth = width,
                    outHeight = height,
                    dateLabel = null
                )
            } finally {
                srcBmp.recycle()
            }
        }

        suspend fun getOrAwaitSequenceIndex(idx: Int, protectedIndices: Set<Int>): Bitmap {
            val clamped = ((idx % sequence.size) + sequence.size) % sequence.size
            frameCache[clamped]?.let { if (!it.isRecycled) return it }

            val deferred = inFlightRenders.remove(clamped)
            val rendered = deferred?.await() ?: renderSequenceBitmapUncached(clamped)

            if (!savedThumb) {
                savedThumb = true
                FileOutputStream(thumbFile).use { fos ->
                    rendered.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                }
            }

            frameCache[clamped] = rendered
            if (frameCache.size > 8) {
                val it = frameCache.entries.iterator()
                while (it.hasNext() && frameCache.size > 8) {
                    val entry = it.next()
                    if (entry.key !in protectedIndices) {
                        entry.value.recycle()
                        it.remove()
                    }
                }
            }
            return rendered
        }

        val bufferInfo = MediaCodec.BufferInfo()
        var outputFrameIndex = 0L

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) {
                codec.signalEndOfInputStream()
            }
            while (true) {
                val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream) break
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (!muxerStarted) {
                            muxer = MediaMuxer(videoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                            trackIndex = muxer!!.addTrack(codec.outputFormat)
                            muxer!!.start()
                            muxerStarted = true
                        }
                    }
                    outIndex >= 0 -> {
                        val encodedData = codec.getOutputBuffer(outIndex)
                        if (encodedData != null && bufferInfo.size > 0 && muxerStarted) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                bufferInfo.presentationTimeUs = (outputFrameIndex * 1_000_000L) / outputFps
                                outputFrameIndex++
                                muxer!!.writeSampleData(trackIndex, encodedData, bufferInfo)
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            break
                        }
                    }
                }
            }
        }

        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = codec.createInputSurface()
            codec.start()

            val wrapLoop = !config.boomerang
            val allFrameWeights = Array(totalVideoFrames) { vFrame ->
                computeExportFrameWeights(
                    videoFrameIndex = vFrame,
                    outputFps = outputFps,
                    photoFps = photoFps,
                    frameCount = sequence.size,
                    blendStrength = blendStrength,
                    wrapLoop = wrapLoop
                )
            }

            coroutineScope {
                fun scheduleLookahead(fromVideoFrame: Int) {
                    if (inFlightRenders.size >= 3) return
                    val maxScan = (fromVideoFrame + 16).coerceAtMost(totalVideoFrames - 1)
                    for (vf in fromVideoFrame..maxScan) {
                        for ((rawIdx, _) in allFrameWeights[vf]) {
                            val clamped = ((rawIdx % sequence.size) + sequence.size) % sequence.size
                            if (frameCache[clamped]?.isRecycled == false) continue
                            if (clamped in inFlightRenders) continue
                            inFlightRenders[clamped] = async(renderDispatcher) {
                                renderSequenceBitmapUncached(clamped)
                            }
                            if (inFlightRenders.size >= 3) return
                        }
                    }
                }

                scheduleLookahead(0)

                for (vFrame in 0 until totalVideoFrames) {
                    coroutineContext.ensureActive()

                    val weights = allFrameWeights[vFrame]
                    val protectedIndices = HashSet<Int>(weights.size * 2)
                    for ((rawIdx, _) in weights) {
                        protectedIndices.add(((rawIdx % sequence.size) + sequence.size) % sequence.size)
                    }

                    val layers = ArrayList<Pair<Bitmap, Float>>(weights.size)
                    for ((idx, w) in weights) {
                        layers.add(getOrAwaitSequenceIndex(idx, protectedIndices) to w)
                    }

                    // Keep background workers decoding + compositing upcoming frames while MediaCodec encodes
                    if (vFrame + 1 < totalVideoFrames) {
                        scheduleLookahead(vFrame + 1)
                    }

                    val primaryPhoto = weights.firstOrNull()?.first?.let { sequence.getOrNull(it) }
                    val topStamps = if (primaryPhoto != null && config.hasAnyStamp) {
                        stampsCache.getOrPut(primaryPhoto.id) {
                            FrameCompositor.formatStamps(
                                config = config,
                                photoMillis = primaryPhoto.capturedAtMillis,
                                firstPhotoMillis = firstPhotoMillis,
                                dayStartHour = dayStartHour,
                                photoIndex = photoIndexById[primaryPhoto.id] ?: 0,
                                totalPhotos = basePhotos.size
                            )
                        }
                    } else {
                        emptyList()
                    }
                    val canvas = inputSurface.lockCanvas(null)
                    try {
                        FrameCompositor.drawWeightedFrames(canvas, layers, drawScratch)
                        if (topStamps.isNotEmpty()) {
                            FrameCompositor.drawStamps(canvas, width, height, topStamps, config.trackerCardLayout, drawScratch)
                        }
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas)
                    }

                    drainEncoder(endOfStream = false)
                    onProgress(((vFrame + 1).toFloat() / totalVideoFrames.toFloat()).coerceIn(0f, 0.98f))
                }
            }

            drainEncoder(endOfStream = true)
            inputSurface.release()
            onProgress(1f)
        } catch (t: Throwable) {
            videoFile.delete()
            thumbFile.delete()
            throw t
        } finally {
            for (deferred in inFlightRenders.values) {
                if (deferred.isCompleted && !deferred.isCancelled) {
                    runCatching {
                        val bmp = deferred.getCompleted()
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                } else {
                    deferred.cancel()
                }
            }
            inFlightRenders.clear()
            frameCache.values.forEach { if (!it.isRecycled) it.recycle() }
            frameCache.clear()
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching {
                if (muxerStarted) muxer?.stop()
                muxer?.release()
            }
        }

        val exported = ExportedVideo(
            id = exportId,
            projectId = project.id,
            projectName = project.name,
            fileName = videoFileName,
            thumbFileName = thumbFileName,
            durationMs = (totalDurationSec * 1000.0).roundToInt().toLong(),
            frameCount = sequence.size,
            fps = config.fps,
            width = width,
            height = height,
            fileSizeBytes = videoFile.length()
        )
        repository.addExportedVideo(exported)
        exported
    }

    /**
     * Copies an exported MP4 to the system Gallery under Movies/Agelapse using scoped MediaStore.
     */
    suspend fun saveToGallery(context: Context, videoFile: File, projectName: String): Uri? =
        withContext(Dispatchers.IO) {
            val safeName = projectName.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifEmpty { "Agelapse" }
            val displayName = "${safeName}_${System.currentTimeMillis()}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Agelapse")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(videoFile).use { input -> input.copyTo(out) }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri
            } catch (_: Throwable) {
                resolver.delete(uri, null, null)
                null
            }
        }
}
