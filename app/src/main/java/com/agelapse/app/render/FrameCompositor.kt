package com.agelapse.app.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.agelapse.app.alignment.BaseplateScorer
import com.agelapse.app.alignment.ProcrustesAligner
import com.agelapse.app.model.EdgeFillStyle
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.PhotoEntry
import com.agelapse.app.model.RenderConfig
import com.agelapse.app.model.TrackerCardLayout
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-precision aligned frame compositor supporting:
 * - Feathered ambient bokeh blur (melts rotated edges seamlessly into backdrop)
 * - Smart auto-fill zoom (zero borders)
 * - Classic blur card & Studio Dark / Light mattes
 * - Per-frame exposure & gentle white-balance stabilization ("Match Lighting")
 * - Clean proportional date / day-counter stamp pill
 * - Smooth crossfade blending between adjacent frames
 */
object FrameCompositor {

    private val dateFormatterCache = ConcurrentHashMap<Locale, DateTimeFormatter>()
    private val timeFormatterCache = ConcurrentHashMap<Locale, DateTimeFormatter>()
    private val boldSansTypeface: Typeface by lazy {
        Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private fun dateFormatter(locale: Locale): DateTimeFormatter =
        dateFormatterCache.getOrPut(locale) { DateTimeFormatter.ofPattern("MMM d, yyyy", locale) }

    private fun timeFormatter(locale: Locale): DateTimeFormatter =
        timeFormatterCache.getOrPut(locale) { DateTimeFormatter.ofPattern("h:mm a", locale) }

    /**
     * Reusable per-renderer draw objects to eliminate per-frame allocations at 60-120 fps.
     * Not thread-safe: hold one instance per UI canvas or export thread.
     */
    class DrawScratch {
        val fgTransform = Matrix()
        val bgTransform = Matrix()
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        val blendPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = boldSansTypeface
            letterSpacing = 0.02f
        }
        val stampBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, 10, 14, 13)
        }
        val stampBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255)
            style = Paint.Style.STROKE
        }
        val stampDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(58, 255, 255, 255)
        }
        val rectF = RectF()

        private var cachedFeatherW = -1
        private var cachedFeatherH = -1
        internal var featherTop: LinearGradient? = null
        internal var featherBottom: LinearGradient? = null
        internal var featherLeft: LinearGradient? = null
        internal var featherRight: LinearGradient? = null
        internal var featherSize = 0f

        internal fun ensureFeatherShaders(srcW: Int, srcH: Int) {
            if (cachedFeatherW == srcW && cachedFeatherH == srcH && featherTop != null) return
            val w = srcW.toFloat()
            val h = srcH.toFloat()
            val f = (min(w, h) * 0.075f).coerceAtLeast(8f)
            featherSize = f
            featherTop = LinearGradient(0f, 0f, 0f, f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
            featherBottom = LinearGradient(0f, h - f, 0f, h, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            featherLeft = LinearGradient(0f, 0f, f, 0f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
            featherRight = LinearGradient(w - f, 0f, w, 0f, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            cachedFeatherW = srcW
            cachedFeatherH = srcH
        }
    }

    data class LightingReference(
        val targetLuma: Float,
        val targetR: Float,
        val targetG: Float,
        val targetB: Float,
        val targetSpread: Float = 0f
    )

    internal data class LightingMatrixParams(
        val rScale: Float,
        val gScale: Float,
        val bScale: Float,
        val offset: Float
    )

    private fun computeReferenceFromStats(stats: List<LightingStats>): LightingReference {
        if (stats.isEmpty()) return LightingReference(0.5f, 0.5f, 0.5f, 0.5f, 0f)
        val spreads = stats.map { it.lumaSpread }.filter { it > 0.01f }
        val targetSpread = if (spreads.isNotEmpty()) {
            median(spreads).coerceIn(0.06f, 0.36f)
        } else {
            0f
        }
        return LightingReference(
            targetLuma = median(stats.map { it.meanLuma }).coerceIn(0.28f, 0.72f),
            targetR = median(stats.map { it.meanR }).coerceIn(0.25f, 0.75f),
            targetG = median(stats.map { it.meanG }).coerceIn(0.25f, 0.75f),
            targetB = median(stats.map { it.meanB }).coerceIn(0.25f, 0.75f),
            targetSpread = targetSpread
        )
    }

    fun computeLightingReference(photos: List<PhotoEntry>): LightingReference {
        if (photos.isEmpty()) return LightingReference(0.5f, 0.5f, 0.5f, 0.5f, 0f)
        return computeReferenceFromStats(photos.map { it.activeLighting })
    }

    /**
     * Computes a per-photo lighting reference by blending the global project median with a
     * local neighbor median window (plain timeline edges, no circular loop wrapping).
     * Using a local median resists single-frame outliers and prevents excluding one photo
     * from shifting its neighbors.
     */
    fun computePerPhotoLightingReferences(
        photos: List<PhotoEntry>,
        windowRadius: Int = 4,
        localWeight: Float = 0.55f,
        lightingOverride: Map<String, LightingStats> = emptyMap()
    ): Map<String, LightingReference> {
        if (photos.isEmpty()) return emptyMap()
        val stats = photos.map { lightingOverride[it.id] ?: it.activeLighting }
        val globalRef = computeReferenceFromStats(stats)
        val w = localWeight.coerceIn(0f, 1f)
        val radius = windowRadius.coerceAtLeast(0)
        val out = LinkedHashMap<String, LightingReference>(photos.size)

        for (i in photos.indices) {
            val ref = if (radius == 0 || w <= 0.001f || photos.size <= 3) {
                globalRef
            } else {
                val start = max(0, i - radius)
                val end = min(photos.lastIndex, i + radius)
                val localRef = computeReferenceFromStats(stats.subList(start, end + 1))
                val blendedSpread = when {
                    globalRef.targetSpread > 0.01f && localRef.targetSpread > 0.01f ->
                        ((1f - w) * globalRef.targetSpread + w * localRef.targetSpread).coerceIn(0.06f, 0.36f)
                    localRef.targetSpread > 0.01f -> localRef.targetSpread
                    else -> globalRef.targetSpread
                }
                LightingReference(
                    targetLuma = ((1f - w) * globalRef.targetLuma + w * localRef.targetLuma).coerceIn(0.28f, 0.72f),
                    targetR = ((1f - w) * globalRef.targetR + w * localRef.targetR).coerceIn(0.25f, 0.75f),
                    targetG = ((1f - w) * globalRef.targetG + w * localRef.targetG).coerceIn(0.25f, 0.75f),
                    targetB = ((1f - w) * globalRef.targetB + w * localRef.targetB).coerceIn(0.25f, 0.75f),
                    targetSpread = blendedSpread
                )
            }
            out[photos[i].id] = ref
        }
        return out
    }

    /**
     * Renders a single aligned frame into a new [Bitmap] of size [outWidth] x [outHeight].
     */
    fun renderFrame(
        src: Bitmap,
        alignment: FaceAlignment,
        lighting: LightingStats,
        lightingRef: LightingReference?,
        config: RenderConfig,
        outWidth: Int,
        outHeight: Int,
        dateLabel: String? = null,
        drawAlignmentGuides: Boolean = false
    ): Bitmap {
        val out = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        drawFrameToCanvas(
            canvas = canvas,
            src = src,
            alignment = alignment,
            lighting = lighting,
            lightingRef = lightingRef,
            config = config,
            outWidth = outWidth,
            outHeight = outHeight,
            dateLabel = dateLabel,
            drawAlignmentGuides = drawAlignmentGuides
        )
        return out
    }

    fun drawFrameToCanvas(
        canvas: Canvas,
        src: Bitmap,
        alignment: FaceAlignment,
        lighting: LightingStats,
        lightingRef: LightingReference?,
        config: RenderConfig,
        outWidth: Int,
        outHeight: Int,
        dateLabel: String? = null,
        drawAlignmentGuides: Boolean = false
    ) {
        val colorFilter = if (config.matchLighting && lightingRef != null) {
            buildLightingFilter(lighting, lightingRef, config.lightingStrength)
        } else null

        val params = ProcrustesAligner.computeRenderTransform(
            alignment = alignment,
            outputWidth = outWidth,
            outputHeight = outHeight,
            faceSizeFraction = config.faceSize,
            eyeVerticalAnchor = config.eyeVerticalAnchor,
            srcWidth = src.width,
            srcHeight = src.height,
            autoFillFrame = config.edgeFillStyle == EdgeFillStyle.AUTO_FILL,
            offsetXFraction = config.offsetX,
            offsetYFraction = config.offsetY
        )

        val transform = Matrix().apply {
            postTranslate(-params.pivotSrcX, -params.pivotSrcY)
            postRotate(params.rotationDeg)
            postScale(params.scale, params.scale)
            postTranslate(params.targetX, params.targetY)
        }

        // 1. Background fill: larger gently blurred version matching foreground brightness
        when (config.edgeFillStyle) {
            EdgeFillStyle.LARGE_BLUR, EdgeFillStyle.FEATHERED_BLUR -> {
                drawBlurredBackdrop(canvas, src, outWidth, outHeight, colorFilter, zoomFactor = 1.38f)
            }
            EdgeFillStyle.STUDIO_DARK, EdgeFillStyle.AUTO_FILL -> {
                canvas.drawColor(Color.rgb(10, 13, 12))
            }
            EdgeFillStyle.STUDIO_LIGHT -> {
                canvas.drawColor(Color.rgb(245, 247, 246))
            }
        }

        // 2. Aligned foreground photo (no black border or stroke)
        val fgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            this.colorFilter = colorFilter
        }

        if (config.edgeFillStyle == EdgeFillStyle.FEATHERED_BLUR) {
            drawFeatheredAlignedPhoto(canvas, src, transform, fgPaint, outWidth, outHeight)
        } else {
            canvas.drawBitmap(src, transform, fgPaint)
        }

        // 3. Optional alignment verification guides (used in Inspector preview)
        if (drawAlignmentGuides) {
            drawGuideOverlay(
                canvas = canvas,
                outWidth = outWidth,
                outHeight = outHeight,
                faceSize = config.faceSize,
                eyeVerticalAnchor = config.eyeVerticalAnchor,
                offsetX = config.offsetX,
                offsetY = config.offsetY
            )
        }

        // 4. Optional date / day stamp pill
        if (!dateLabel.isNullOrBlank() && config.hasAnyStamp) {
            drawDateStamp(canvas, outWidth, outHeight, dateLabel)
        }
    }

    /**
     * Computes normalized (frameIndex, weight) blend layers for seamless looping and continuous
     * blendStrength from 0.0 (crisp cut) -> 1.0 (full continuous crossfade) -> 1.5 (multi-frame dreamy).
     * Weights sum to 1.0 and wrap seamlessly around [frameCount] when [wrapLoop] is true.
     */
    fun computeBlendWeights(
        exactPos: Float,
        frameCount: Int,
        blendStrength: Float,
        wrapLoop: Boolean = true
    ): List<Pair<Int, Float>> {
        if (frameCount <= 0) return emptyList()
        if (frameCount == 1) return listOf(0 to 1f)

        val clampedStrength = blendStrength.coerceIn(0f, 1.5f)
        val wrappedPos = ((exactPos % frameCount) + frameCount) % frameCount
        val idxA = floor(wrappedPos).toInt().coerceIn(0, frameCount - 1)
        val frac = (wrappedPos - idxA).coerceIn(0f, 1f)

        if (clampedStrength <= 0.01f) {
            return listOf(idxA to 1f)
        }

        if (clampedStrength <= 1.0f) {
            val nextIdx = if (idxA + 1 < frameCount) idxA + 1 else if (wrapLoop) 0 else idxA
            if (nextIdx == idxA) return listOf(idxA to 1f)
            val startFade = 1f - clampedStrength
            if (frac <= startFade) return listOf(idxA to 1f)
            val alphaB = ((frac - startFade) / clampedStrength).coerceIn(0f, 1f)
            return if (alphaB <= 0.005f) listOf(idxA to 1f)
            else if (alphaB >= 0.995f) listOf(nextIdx to 1f)
            else listOf(idxA to (1f - alphaB), nextIdx to alphaB)
        }

        // Strong multi-frame temporal Gaussian blend (1.0 .. 1.5) across up to 5 neighboring frames!
        val extra = clampedStrength - 1.0f // 0..0.5
        val sigma = 0.48f + extra * 1.25f  // 0.48 .. 1.105 frames
        val radius = if (extra > 0.2f) 2 else 1
        val raw = ArrayList<Pair<Int, Float>>(radius * 2 + 2)
        var sumW = 0f
        for (offset in -radius..(radius + 1)) {
            val candidatePos = idxA + offset
            val targetIdx = if (wrapLoop) {
                ((candidatePos % frameCount) + frameCount) % frameCount
            } else {
                candidatePos.coerceIn(0, frameCount - 1)
            }
            val dist = wrappedPos - candidatePos.toFloat()
            val w = exp((-0.5f * (dist / sigma) * (dist / sigma)).toDouble()).toFloat()
            if (w > 0.02f) {
                raw.add(targetIdx to w)
                sumW += w
            }
        }
        if (sumW <= 1e-6f) return listOf(idxA to 1f)
        // Merge duplicate indices (when frameCount is small, e.g. 2-3 photos) and normalize to 1.0
        val merged = LinkedHashMap<Int, Float>()
        for ((idx, w) in raw) {
            merged[idx] = (merged[idx] ?: 0f) + (w / sumW)
        }
        return merged.entries.map { it.key to it.value }.sortedByDescending { it.second }
    }

    /**
     * Integrates [computeBlendWeights] across a video frame's shutter interval [startPos, startPos + span)
     * so blending never aliases away when photo FPS approaches or equals output video FPS
     * (for example 30 fps Smooth, 30 fps Subtle, or 60 fps Smooth).
     * When [blendStrength] is Off (<= 0.01f), returns the crisp point sample at [startPos].
     */
    fun computeIntegratedBlendWeights(
        startPos: Float,
        span: Float,
        frameCount: Int,
        blendStrength: Float,
        wrapLoop: Boolean = true
    ): List<Pair<Int, Float>> {
        if (frameCount <= 0) return emptyList()
        if (frameCount == 1) return listOf(0 to 1f)
        val clampedStrength = blendStrength.coerceIn(0f, 1.5f)
        if (clampedStrength <= 0.01f || span <= 1e-4f) {
            return computeBlendWeights(startPos, frameCount, clampedStrength, wrapLoop)
        }

        val samples = 8
        val merged = LinkedHashMap<Int, Float>()
        var totalW = 0f
        for (s in 0 until samples) {
            val frac = (s + 0.5f) / samples.toFloat()
            val pos = startPos + span * frac
            val wList = computeBlendWeights(pos, frameCount, clampedStrength, wrapLoop)
            for ((idx, w) in wList) {
                merged[idx] = (merged[idx] ?: 0f) + w
                totalW += w
            }
        }
        if (totalW <= 1e-6f) {
            return computeBlendWeights(startPos, frameCount, clampedStrength, wrapLoop)
        }
        val filtered = merged.entries
            .map { it.key to (it.value / totalW) }
            .filter { it.second > 0.004f }
            .sortedByDescending { it.second }
        if (filtered.isEmpty()) {
            return computeBlendWeights(startPos, frameCount, clampedStrength, wrapLoop)
        }
        val normSum = filtered.sumOf { it.second.toDouble() }.toFloat().coerceAtLeast(1e-6f)
        return filtered.map { it.first to (it.second / normSum) }
    }

    /**
     * Composites multiple pre-rendered frames using exact weighted alpha blending (weights sum to 1.0).
     */
    fun drawWeightedFrames(
        canvas: Canvas,
        layers: List<Pair<Bitmap, Float>>,
        scratch: DrawScratch? = null
    ) {
        if (layers.isEmpty()) return
        var accumWeight = 0f
        val paint = scratch?.blendPaint ?: Paint(Paint.FILTER_BITMAP_FLAG)
        for ((i, pair) in layers.withIndex()) {
            val (bmp, w) = pair
            if (bmp.isRecycled || w <= 0.004f) continue
            accumWeight += w
            val alpha = if (i == 0) 255 else ((w / accumWeight) * 255f).roundToInt().coerceIn(0, 255)
            paint.alpha = alpha
            canvas.drawBitmap(bmp, 0f, 0f, paint)
        }
        paint.alpha = 255
    }

    /**
     * Composites a crossfade between two pre-rendered aligned bitmaps onto [canvas].
     */
    fun drawCrossfade(
        canvas: Canvas,
        frameA: Bitmap,
        frameB: Bitmap,
        alphaB: Float
    ) {
        val basePaint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(frameA, 0f, 0f, basePaint)
        val a = alphaB.coerceIn(0f, 1f)
        if (a > 0.004f) {
            val blendPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (a * 255f).roundToInt().coerceIn(0, 255)
            }
            canvas.drawBitmap(frameB, 0f, 0f, blendPaint)
        }
    }

    fun formatProjectDate(
        photoMillis: Long,
        dayStartHour: Int = 4,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault()
    ): String {
        val localDate = BaseplateScorer.projectLocalDate(photoMillis, dayStartHour, zoneId)
        return localDate.format(dateFormatter(locale))
    }

    /**
     * Formats enabled modular tracker cards in display order, honoring [dayStartHour]
     * so late-night photos taken before the cutoff stay on the previous project day.
     */
    fun formatStamps(
        config: RenderConfig,
        photoMillis: Long,
        firstPhotoMillis: Long,
        dayStartHour: Int = 4,
        zoneId: ZoneId = ZoneId.systemDefault(),
        locale: Locale = Locale.getDefault(),
        photoIndex: Int = 0,
        totalPhotos: Int = 1
    ): List<String> {
        if (!config.hasAnyStamp) return emptyList()
        val photoDay = BaseplateScorer.projectLocalDate(photoMillis, dayStartHour, zoneId)
        val firstDay = BaseplateScorer.projectLocalDate(firstPhotoMillis, dayStartHour, zoneId)
        val elapsedDays = ChronoUnit.DAYS.between(firstDay, photoDay).coerceAtLeast(0L)
        val safeTotal = totalPhotos.coerceAtLeast(1)
        val safeIdx = photoIndex.coerceIn(0, safeTotal - 1)

        val result = ArrayList<String>(8)
        if (config.showDayCounterStamp) {
            result.add("Day ${elapsedDays + 1L}")
        }
        if (config.showWeekCounterStamp) {
            result.add("Week ${(elapsedDays / 7L) + 1L}")
        }
        if (config.showMonthCounterStamp) {
            val elapsedMonths = ChronoUnit.MONTHS.between(firstDay, photoDay).coerceAtLeast(0L)
            result.add("Month ${elapsedMonths + 1L}")
        }
        if (config.showElapsedStamp) {
            result.add(formatElapsedDuration(firstDay, photoDay))
        }
        if (config.showDateStamp) {
            result.add(photoDay.format(dateFormatter(locale)))
        }
        if (config.showTimeStamp) {
            val zonedTime = Instant.ofEpochMilli(photoMillis).atZone(zoneId)
            result.add(zonedTime.format(timeFormatter(locale)))
        }
        if (config.showPhotoCounterStamp) {
            result.add("Photo ${safeIdx + 1}/$safeTotal")
        }
        if (config.showProgressStamp) {
            val pct = (((safeIdx + 1).toFloat() / safeTotal.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
            result.add("$pct%")
        }
        return result
    }

    internal fun formatElapsedDuration(firstDay: LocalDate, photoDay: LocalDate): String {
        if (!photoDay.isAfter(firstDay)) return "0d"
        val period = Period.between(firstDay, photoDay)
        return when {
            period.years > 0 -> if (period.months > 0) "${period.years}y ${period.months}m" else "${period.years}y"
            period.months > 0 -> if (period.days > 0) "${period.months}m ${period.days}d" else "${period.months}m"
            period.days >= 7 -> {
                val weeks = period.days / 7
                val remDays = period.days % 7
                if (remDays > 0) "${weeks}w ${remDays}d" else "${weeks}w"
            }
            else -> "${period.days}d"
        }
    }

    private fun drawFeatheredAlignedPhoto(
        canvas: Canvas,
        src: Bitmap,
        transform: Matrix,
        fgPaint: Paint,
        outWidth: Int,
        outHeight: Int,
        scratch: DrawScratch? = null
    ) {
        val saveCount = canvas.saveLayer(0f, 0f, outWidth.toFloat(), outHeight.toFloat(), null)
        canvas.save()
        canvas.concat(transform)
        canvas.drawBitmap(src, 0f, 0f, fgPaint)

        // Apply soft alpha feathering inward from all 4 source edges so rotated corners blend into blur
        val w = src.width.toFloat()
        val h = src.height.toFloat()
        val feather: Float
        val maskPaint: Paint
        val topShader: LinearGradient
        val bottomShader: LinearGradient
        val leftShader: LinearGradient
        val rightShader: LinearGradient
        if (scratch != null) {
            scratch.ensureFeatherShaders(src.width, src.height)
            feather = scratch.featherSize
            maskPaint = scratch.maskPaint
            topShader = scratch.featherTop!!
            bottomShader = scratch.featherBottom!!
            leftShader = scratch.featherLeft!!
            rightShader = scratch.featherRight!!
        } else {
            feather = (min(w, h) * 0.075f).coerceAtLeast(8f)
            maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            }
            topShader = LinearGradient(0f, 0f, 0f, feather, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
            bottomShader = LinearGradient(0f, h - feather, 0f, h, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            leftShader = LinearGradient(0f, 0f, feather, 0f, Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP)
            rightShader = LinearGradient(w - feather, 0f, w, 0f, Color.BLACK, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }

        // Top edge
        maskPaint.shader = topShader
        canvas.drawRect(0f, 0f, w, feather, maskPaint)
        // Bottom edge
        maskPaint.shader = bottomShader
        canvas.drawRect(0f, h - feather, w, h, maskPaint)
        // Left edge
        maskPaint.shader = leftShader
        canvas.drawRect(0f, 0f, feather, h, maskPaint)
        // Right edge
        maskPaint.shader = rightShader
        canvas.drawRect(w - feather, 0f, w, h, maskPaint)
        maskPaint.shader = null

        canvas.restore()
        canvas.restoreToCount(saveCount)
    }

    /**
     * Generates a pre-blurred backdrop bitmap preserving the source photo's EXACT aspect ratio
     * (never squished or stretched!), un-darkened to match foreground brightness.
     */
    fun createBlurredBackdropBitmap(src: Bitmap): Bitmap {
        val shortEdge = min(src.width, src.height).coerceAtLeast(1)
        val scaleDown = (224f / shortEdge.toFloat()).coerceAtMost(1f)
        val smallW = max(32, (src.width * scaleDown).roundToInt())
        val smallH = max(32, (src.height * scaleDown).roundToInt())
        val small = Bitmap.createBitmap(smallW, smallH, Bitmap.Config.ARGB_8888)
        val sc = Canvas(small)
        sc.drawBitmap(src, null, RectF(0f, 0f, smallW.toFloat(), smallH.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))

        // Gentle 2-pass blur in a single pixel-array round-trip
        boxBlurMultiPass(small, intArrayOf(4, 2))
        return small
    }

    private fun drawBackdropCover(
        canvas: Canvas,
        blurred: Bitmap,
        outWidth: Int,
        outHeight: Int,
        colorFilter: ColorMatrixColorFilter?,
        zoomFactor: Float = 1.32f,
        scratch: DrawScratch? = null
    ) {
        // Uniform CENTER_CROP scale (identical sx and sy) guarantees ZERO stretching on any aspect ratio!
        val scale = max(
            outWidth.toFloat() / blurred.width.coerceAtLeast(1),
            outHeight.toFloat() / blurred.height.coerceAtLeast(1)
        ) * zoomFactor
        val m = (scratch?.bgTransform ?: Matrix()).apply {
            reset()
            postTranslate(-blurred.width * 0.5f, -blurred.height * 0.5f)
            postScale(scale, scale)
            postTranslate(outWidth * 0.5f, outHeight * 0.5f)
        }
        val bgPaint = (scratch?.bgPaint ?: Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)).apply {
            this.colorFilter = colorFilter
        }
        canvas.drawBitmap(blurred, m, bgPaint)
    }

    private fun drawBlurredBackdrop(
        canvas: Canvas,
        src: Bitmap,
        outWidth: Int,
        outHeight: Int,
        colorFilter: ColorMatrixColorFilter?,
        zoomFactor: Float = 1.32f,
        scratch: DrawScratch? = null
    ) {
        val small = createBlurredBackdropBitmap(src)
        try {
            drawBackdropCover(canvas, small, outWidth, outHeight, colorFilter, zoomFactor, scratch)
        } finally {
            small.recycle()
        }
    }

    /**
     * Fast live-canvas draw using pre-decoded source + natural-aspect pre-blurred backdrop
     * (reusable scratch buffers, zero aspect distortion on any ratio!).
     */
    fun drawLiveFrameFast(
        canvas: Canvas,
        src: Bitmap,
        preBlurredBackdrop: Bitmap?,
        alignment: FaceAlignment,
        lighting: LightingStats,
        lightingRef: LightingReference?,
        config: RenderConfig,
        outWidth: Int,
        outHeight: Int,
        dateLabel: String? = null,
        scratch: DrawScratch? = null
    ) {
        val colorFilter = if (config.matchLighting && lightingRef != null) {
            buildLightingFilter(lighting, lightingRef, config.lightingStrength)
        } else null

        val params = ProcrustesAligner.computeRenderTransform(
            alignment = alignment,
            outputWidth = outWidth,
            outputHeight = outHeight,
            faceSizeFraction = config.faceSize,
            eyeVerticalAnchor = config.eyeVerticalAnchor,
            srcWidth = src.width,
            srcHeight = src.height,
            autoFillFrame = config.edgeFillStyle == EdgeFillStyle.AUTO_FILL,
            offsetXFraction = config.offsetX,
            offsetYFraction = config.offsetY
        )

        val transform = (scratch?.fgTransform ?: Matrix()).apply {
            reset()
            postTranslate(-params.pivotSrcX, -params.pivotSrcY)
            postRotate(params.rotationDeg)
            postScale(params.scale, params.scale)
            postTranslate(params.targetX, params.targetY)
        }

        when (config.edgeFillStyle) {
            EdgeFillStyle.LARGE_BLUR, EdgeFillStyle.FEATHERED_BLUR -> {
                if (preBlurredBackdrop != null && !preBlurredBackdrop.isRecycled) {
                    drawBackdropCover(canvas, preBlurredBackdrop, outWidth, outHeight, colorFilter, zoomFactor = 1.32f, scratch = scratch)
                } else {
                    drawBlurredBackdrop(canvas, src, outWidth, outHeight, colorFilter, zoomFactor = 1.32f, scratch = scratch)
                }
            }
            EdgeFillStyle.STUDIO_DARK, EdgeFillStyle.AUTO_FILL -> {
                canvas.drawColor(Color.rgb(10, 13, 12))
            }
            EdgeFillStyle.STUDIO_LIGHT -> {
                canvas.drawColor(Color.rgb(245, 247, 246))
            }
        }

        val fgPaint = (scratch?.fgPaint ?: Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)).apply {
            this.colorFilter = colorFilter
        }
        if (config.edgeFillStyle == EdgeFillStyle.FEATHERED_BLUR) {
            drawFeatheredAlignedPhoto(canvas, src, transform, fgPaint, outWidth, outHeight, scratch)
        } else {
            canvas.drawBitmap(src, transform, fgPaint)
        }

        if (!dateLabel.isNullOrBlank() && config.hasAnyStamp) {
            drawDateStamp(canvas, outWidth, outHeight, dateLabel)
        }
    }

    private fun boxBlurMultiPass(bitmap: Bitmap, radii: IntArray) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 3 || h < 3) return
        val src = IntArray(w * h)
        val tmp = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)

        for (radius in radii) {
            if (radius < 1) continue
            val div = radius * 2 + 1
            // Horizontal pass
            for (y in 0 until h) {
                var rSum = 0
                var gSum = 0
                var bSum = 0
                val rowOff = y * w
                for (k in -radius..radius) {
                    val p = src[rowOff + k.coerceIn(0, w - 1)]
                    rSum += (p ushr 16) and 0xFF
                    gSum += (p ushr 8) and 0xFF
                    bSum += p and 0xFF
                }
                for (x in 0 until w) {
                    tmp[rowOff + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                    val rem = src[rowOff + (x - radius).coerceIn(0, w - 1)]
                    val add = src[rowOff + (x + radius + 1).coerceIn(0, w - 1)]
                    rSum += ((add ushr 16) and 0xFF) - ((rem ushr 16) and 0xFF)
                    gSum += ((add ushr 8) and 0xFF) - ((rem ushr 8) and 0xFF)
                    bSum += (add and 0xFF) - (rem and 0xFF)
                }
            }
            // Vertical pass
            for (x in 0 until w) {
                var rSum = 0
                var gSum = 0
                var bSum = 0
                for (k in -radius..radius) {
                    val p = tmp[k.coerceIn(0, h - 1) * w + x]
                    rSum += (p ushr 16) and 0xFF
                    gSum += (p ushr 8) and 0xFF
                    bSum += p and 0xFF
                }
                for (y in 0 until h) {
                    src[y * w + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
                    val rem = tmp[(y - radius).coerceIn(0, h - 1) * w + x]
                    val add = tmp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    rSum += ((add ushr 16) and 0xFF) - ((rem ushr 16) and 0xFF)
                    gSum += ((add ushr 8) and 0xFF) - ((rem ushr 8) and 0xFF)
                    bSum += (add and 0xFF) - (rem and 0xFF)
                }
            }
        }
        bitmap.setPixels(src, 0, w, 0, 0, w, h)
    }

    internal fun computeLightingTransform(
        frame: LightingStats,
        ref: LightingReference,
        strength: Float
    ): LightingMatrixParams? {
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0.01f) return null
        if (frame.meanLuma < 0.04f || ref.targetLuma < 0.04f) return null

        // Exposure pull scales smoothly from 0% (Off) to 100% (Full) toward target
        val rawExposure = ref.targetLuma / frame.meanLuma.coerceAtLeast(0.08f)
        val minExp = 1f - 0.35f * s
        val maxExp = 1f + 0.48f * s
        val exposure = (1f + s * (rawExposure - 1f)).coerceIn(minExp, maxExp)

        // White-balance chromaticity pull scales smoothly alongside exposure matching
        val wbPull = 0.60f * s
        val minGain = 1f - 0.40f * s
        val maxGain = 1f + 0.52f * s
        val rRatio = (ref.targetR / frame.meanR.coerceAtLeast(0.08f)) / rawExposure
        val gRatio = (ref.targetG / frame.meanG.coerceAtLeast(0.08f)) / rawExposure
        val bRatio = (ref.targetB / frame.meanB.coerceAtLeast(0.08f)) / rawExposure

        val rExpGain = (exposure * (1f + wbPull * (rRatio - 1f))).coerceIn(minGain, maxGain)
        val gExpGain = (exposure * (1f + wbPull * (gRatio - 1f))).coerceIn(minGain, maxGain)
        val bExpGain = (exposure * (1f + wbPull * (bRatio - 1f))).coerceIn(minGain, maxGain)

        val rTargetMid = rExpGain * frame.meanR
        val gTargetMid = gExpGain * frame.meanG
        val bTargetMid = bExpGain * frame.meanB

        // Midtone-pivoted contrast matching when both frame and target have valid spread
        var contrast = 1f
        if (frame.lumaSpread > 0.02f && ref.targetSpread > 0.02f) {
            val spreadAfterExposure = (exposure * frame.lumaSpread).coerceAtLeast(0.03f)
            val rawContrast = ref.targetSpread / spreadAfterExposure
            val contrastPull = 0.45f * s
            contrast = (1f + contrastPull * (rawContrast - 1f))
                .coerceIn(1f - 0.18f * s, 1f + 0.22f * s)
        }

        // Neutral scalar offset keeps dark shadows color-neutral while pivoting contrast
        // around the target face midtone and protecting dark channels from flattening.
        val targetMidLuma = exposure * frame.meanLuma
        val minTargetMid = min(rTargetMid, min(gTargetMid, bTargetMid))
        val maxPosOffset = min(0.07f * s, 0.45f * minTargetMid)
        val offset = ((1f - contrast) * targetMidLuma).coerceIn(-0.08f * s, maxPosOffset)

        val rScale = ((rTargetMid - offset) / frame.meanR.coerceAtLeast(0.08f)).coerceIn(minGain, maxGain)
        val gScale = ((gTargetMid - offset) / frame.meanG.coerceAtLeast(0.08f)).coerceIn(minGain, maxGain)
        val bScale = ((bTargetMid - offset) / frame.meanB.coerceAtLeast(0.08f)).coerceIn(minGain, maxGain)

        if (abs(rScale - 1f) < 0.01f &&
            abs(gScale - 1f) < 0.01f &&
            abs(bScale - 1f) < 0.01f &&
            abs(offset) < 0.004f
        ) {
            return null
        }
        return LightingMatrixParams(
            rScale = rScale,
            gScale = gScale,
            bScale = bScale,
            offset = offset
        )
    }

    internal fun computeLightingGains(
        frame: LightingStats,
        ref: LightingReference,
        strength: Float
    ): FloatArray? {
        val t = computeLightingTransform(frame, ref, strength) ?: return null
        return floatArrayOf(t.rScale, t.gScale, t.bScale)
    }

    private fun buildLightingFilter(
        frame: LightingStats,
        ref: LightingReference,
        strength: Float
    ): ColorMatrixColorFilter? {
        val t = computeLightingTransform(frame, ref, strength) ?: return null
        val off255 = t.offset * 255f
        val cm = ColorMatrix(
            floatArrayOf(
                t.rScale, 0f, 0f, 0f, off255,
                0f, t.gScale, 0f, 0f, off255,
                0f, 0f, t.bScale, 0f, off255,
                0f, 0f, 0f, 1f, 0f
            )
        )
        return ColorMatrixColorFilter(cm)
    }

    private fun drawGuideOverlay(
        canvas: Canvas,
        outWidth: Int,
        outHeight: Int,
        faceSize: Float,
        eyeVerticalAnchor: Float,
        offsetX: Float = 0f,
        offsetY: Float = 0f
    ) {
        val eyeY = outHeight * (eyeVerticalAnchor + offsetY).coerceIn(0.18f, 0.78f)
        val cx = outWidth * (0.5f + offsetX.coerceIn(-0.30f, 0.30f))
        val halfSpan = min(outWidth, outHeight) * faceSize * 0.5f

        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 45, 212, 160)
            strokeWidth = max(1.5f, outWidth * 0.0025f)
            style = Paint.Style.STROKE
        }
        canvas.drawLine(0f, eyeY, outWidth.toFloat(), eyeY, linePaint)
        canvas.drawLine(cx, 0f, cx, outHeight.toFloat(), linePaint)

        val dotRadius = max(5f, outWidth * 0.012f)
        canvas.drawCircle(cx - halfSpan, eyeY, dotRadius, linePaint)
        canvas.drawCircle(cx + halfSpan, eyeY, dotRadius, linePaint)
    }

    fun drawDateStamp(
        canvas: Canvas,
        outWidth: Int,
        outHeight: Int,
        label: String
    ) {
        drawStamps(canvas, outWidth, outHeight, listOf(label))
    }

    internal fun computeMergedStampRows(
        itemWidths: List<Float>,
        maxContentWidth: Float,
        itemGap: Float
    ): List<List<Int>> {
        if (itemWidths.isEmpty()) return emptyList()
        val rows = ArrayList<MutableList<Int>>()
        var currentRow = ArrayList<Int>()
        var currentWidth = 0f
        for (i in itemWidths.indices) {
            val w = itemWidths[i].coerceAtLeast(0f)
            if (currentRow.isEmpty()) {
                currentRow.add(i)
                currentWidth = w
            } else if (currentWidth + itemGap + w <= maxContentWidth) {
                currentRow.add(i)
                currentWidth += itemGap + w
            } else {
                rows.add(currentRow)
                currentRow = ArrayList<Int>().apply { add(i) }
                currentWidth = w
            }
        }
        if (currentRow.isNotEmpty()) {
            rows.add(currentRow)
        }
        return rows
    }

    /**
     * Draws one or more modular tracker cards anchored at the bottom-left corner.
     * In [TrackerCardLayout.STACKED], each active card is rendered as its own pill stacked upward.
     * In [TrackerCardLayout.MERGED], all active cards are rendered inside one continuous card
     * with hairline dividers, wrapping cleanly onto rows if needed on narrow aspect ratios.
     */
    fun drawStamps(
        canvas: Canvas,
        outWidth: Int,
        outHeight: Int,
        stamps: List<String>,
        layout: TrackerCardLayout = TrackerCardLayout.STACKED,
        scratch: DrawScratch? = null
    ) {
        val visible = stamps.filter { it.isNotBlank() }
        if (visible.isEmpty()) return

        val minDim = min(outWidth, outHeight).toFloat()
        val textSize = (minDim * 0.032f).coerceIn(14f, 44f)
        val padH = textSize * 0.75f
        val padV = textSize * 0.42f
        val margin = minDim * 0.045f
        val stackGap = textSize * 0.30f

        val textPaint = (scratch?.textPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = boldSansTypeface
            letterSpacing = 0.02f
        }).apply {
            this.textSize = textSize
        }
        val bgPaint = scratch?.stampBgPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(150, 10, 14, 13)
        }
        val borderPaint = (scratch?.stampBorderPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(55, 255, 255, 255)
            style = Paint.Style.STROKE
        }).apply {
            strokeWidth = max(1f, minDim * 0.002f)
        }

        val fm = textPaint.fontMetrics
        val textHeight = fm.descent - fm.ascent
        val pillH = textHeight + padV * 2f

        if (layout == TrackerCardLayout.MERGED && visible.size >= 2) {
            val mergedPadH = textSize * 0.65f
            val itemGap = textSize * 0.85f
            val maxCardWidth = (outWidth - margin * 2f).coerceAtLeast(textSize * 6f)
            val maxContentWidth = (maxCardWidth - mergedPadH * 2f).coerceAtLeast(textSize * 4f)
            val itemWidths = visible.map { textPaint.measureText(it) }
            val rows = computeMergedStampRows(itemWidths, maxContentWidth, itemGap)

            val widestRow = rows.maxOf { row ->
                row.sumOf { itemWidths[it].toDouble() }.toFloat() + itemGap * (row.size - 1).coerceAtLeast(0)
            }
            val cardW = (widestRow + mergedPadH * 2f).coerceAtMost(maxCardWidth)
            val cardH = pillH * rows.size
            val left = margin
            val bottom = outHeight - margin
            val top = bottom - cardH
            val rect = (scratch?.rectF ?: RectF()).apply { set(left, top, left + cardW, bottom) }
            val cornerRadius = if (rows.size == 1) cardH * 0.5f else min(pillH * 0.42f, textSize * 0.85f)

            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, bgPaint)
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

            val dividerPaint = (scratch?.stampDividerPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(58, 255, 255, 255)
            }).apply {
                strokeWidth = max(1f, minDim * 0.0018f)
            }

            rows.forEachIndexed { rowIdx, row ->
                val rowTop = top + rowIdx * pillH
                if (rowIdx > 0) {
                    canvas.drawLine(
                        left + mergedPadH * 0.55f,
                        rowTop,
                        left + cardW - mergedPadH * 0.55f,
                        rowTop,
                        dividerPaint
                    )
                }
                val baselineY = rowTop + padV - fm.ascent
                var cursorX = left + mergedPadH
                row.forEachIndexed { colIdx, itemIdx ->
                    if (colIdx > 0) {
                        val divX = cursorX - itemGap * 0.5f
                        canvas.drawLine(
                            divX,
                            rowTop + padV * 0.7f,
                            divX,
                            rowTop + pillH - padV * 0.7f,
                            dividerPaint
                        )
                    }
                    canvas.drawText(visible[itemIdx], cursorX, baselineY, textPaint)
                    cursorX += itemWidths[itemIdx] + itemGap
                }
            }
            return
        }

        val rect = scratch?.rectF ?: RectF()
        var bottomY = outHeight - margin
        for (label in visible.asReversed()) {
            val textWidth = textPaint.measureText(label)
            val pillW = textWidth + padH * 2f
            val left = margin
            val top = bottomY - pillH
            rect.set(left, top, left + pillW, bottomY)

            canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, bgPaint)
            canvas.drawRoundRect(rect, pillH * 0.5f, pillH * 0.5f, borderPaint)
            canvas.drawText(label, left + padH, top + padV - fm.ascent, textPaint)

            bottomY = top - stackGap
        }
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0.5f
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) * 0.5f else sorted[mid]
    }
}
