package com.agelapse.app.alignment

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.agelapse.app.model.DetectedFace
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.model.FaceBox
import com.agelapse.app.model.FaceMetrics
import com.agelapse.app.model.LightingStats
import com.agelapse.app.model.Point2F
import com.agelapse.app.model.Point3F
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceContour
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.facemesh.FaceMeshDetection
import com.google.mlkit.vision.facemesh.FaceMeshDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Two-Stage On-Device Hybrid Face Analyzer:
 *   Stage 1: ML Kit Face Detection (ACCURATE, all landmarks, contours, Euler angles, eye open probs)
 *            Finds ALL faces cleanly (babies, small/distant faces, rotated heads, group photos).
 *   Stage 2: Upright-cropped 468-Point 3D Attention Face Mesh (per detected face)
 *            Straightens each face crop by Stage 1 roll, runs 468-point 3D mesh, and projects all
 *            468 3D points back into original image space for sub-pixel Procrustes + yaw-compensated alignment.
 */
class HybridFaceAnalyzer {

    private val faceDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setContourMode(FaceDetectorOptions.CONTOUR_MODE_ALL)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
            .setMinFaceSize(0.06f)
            .build()
        FaceDetection.getClient(options)
    }

    private fun createFreshMeshDetector() =
        FaceMeshDetection.getClient(
            FaceMeshDetectorOptions.Builder()
                .setUseCase(FaceMeshDetectorOptions.FACE_MESH)
                .build()
        )

    private val fastScanDetector by lazy {
        val options = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.14f)
            .build()
        FaceDetection.getClient(options)
    }

    /**
     * Lightweight Stage-1 scan (~20ms) used to spot selfie candidates in the device camera roll
     * without running the heavier 468-point 3D mesh on non-selfie photos.
     */
    suspend fun isLikelySubjectSelfie(
        bitmap: Bitmap,
        referenceDescriptors: List<FloatArray>
    ): Boolean = withContext(Dispatchers.Default) {
        val faces = try {
            fastScanDetector.process(InputImage.fromBitmap(bitmap, 0)).await()
        } catch (_: Throwable) {
            return@withContext false
        }
        if (faces.isEmpty()) return@withContext false

        val minDim = min(bitmap.width, bitmap.height).coerceAtLeast(1).toFloat()
        for (mlFace in faces) {
            val rect = mlFace.boundingBox
            val boxW = rect.width().toFloat()
            val boxH = rect.height().toFloat()
            // Require a prominent, reasonably frontal portrait face (skip distant background faces)
            if (max(boxW, boxH) / minDim < 0.16f) continue
            if (kotlin.math.abs(mlFace.headEulerAngleY) > 36f) continue
            if (kotlin.math.abs(mlFace.headEulerAngleX) > 36f) continue

            if (referenceDescriptors.isEmpty()) return@withContext true

            val box = FaceBox(
                left = rect.left.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                top = rect.top.toFloat().coerceIn(0f, bitmap.height.toFloat()),
                right = rect.right.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                bottom = rect.bottom.toFloat().coerceIn(0f, bitmap.height.toFloat())
            )
            val alignment = buildStage1FallbackAlignment(mlFace, mlFace.headEulerAngleY, mlFace.headEulerAngleX)
                ?: continue
            val desc = extractFaceDescriptor(bitmap, alignment, box)
            val bestSim = referenceDescriptors
                .filter { it.isNotEmpty() }
                .maxOfOrNull { ref -> ProcrustesAligner.cosineSimilarity(desc, ref) }
                ?: 1f
            if (bestSim >= 0.34f) return@withContext true
        }
        false
    }

    /**
     * Analyzes all faces in an upright-oriented bitmap and returns detected faces with
     * 3D-mesh Procrustes alignments, lighting stats, and subject matching descriptors.
     *
     * Every detected face is isolated into its own upright crop with all other detected
     * faces masked out before Stage-2 468-point 3D mesh (and isolated Stage-1 contours/pose
     * on multi-face frames), so extra people in the photo never degrade alignment quality.
     */
    suspend fun analyze(bitmap: Bitmap): List<DetectedFace> = withContext(Dispatchers.Default) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        val rawStage1Faces = try {
            faceDetector.process(inputImage).await()
        } catch (_: Throwable) {
            emptyList()
        }

        if (rawStage1Faces.isEmpty()) {
            // Last-chance direct mesh pass in case a tight close-up selfie was missed by Stage 1
            return@withContext directMeshPass(bitmap)
        }

        val rawBoxes = rawStage1Faces.map { mlFace ->
            val rect = mlFace.boundingBox
            FaceBox(
                left = rect.left.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                top = rect.top.toFloat().coerceIn(0f, bitmap.height.toFloat()),
                right = rect.right.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                bottom = rect.bottom.toFloat().coerceIn(0f, bitmap.height.toFloat())
            )
        }
        val keepIndices = deduplicateFaceBoxIndices(rawBoxes)
        val stage1Faces = keepIndices.map { rawStage1Faces[it] }
        val allBoxes = keepIndices.map { rawBoxes[it] }

        val results = ArrayList<DetectedFace>(stage1Faces.size)
        stage1Faces.forEachIndexed { idx, mlFace ->
            val box = allBoxes[idx]
            val otherBoxes = filterOtherFaceBoxes(box, allBoxes)

            val stage1LeftEye = mlFace.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { Point2F(it.x, it.y) }
            val stage1RightEye = mlFace.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { Point2F(it.x, it.y) }
            val straightenDeg = computeStraightenRotationDeg(stage1LeftEye, stage1RightEye, mlFace.headEulerAngleZ)

            var leftOpen = mlFace.leftEyeOpenProbability ?: 1f
            var rightOpen = mlFace.rightEyeOpenProbability ?: 1f
            var smiling = mlFace.smilingProbability ?: 0.2f
            var yaw = mlFace.headEulerAngleY
            var pitch = mlFace.headEulerAngleX

            // Stage 2: Isolated upright crop (other faces masked out) -> isolated single-face attributes + 468-pt 3D mesh
            val stage2 = runIsolatedFaceAlignment(
                fullBitmap = bitmap,
                box = box,
                otherBoxes = otherBoxes,
                straightenDeg = straightenDeg,
                fallbackFace = mlFace,
                initialYawDeg = yaw,
                initialPitchDeg = pitch,
                initialLeftEyeOpenProb = leftOpen,
                initialRightEyeOpenProb = rightOpen,
                initialSmilingProb = smiling
            )

            leftOpen = stage2.leftEyeOpenProb
            rightOpen = stage2.rightEyeOpenProb
            smiling = stage2.smilingProb
            yaw = stage2.yawDeg
            pitch = stage2.pitchDeg

            val alignment = stage2.alignment ?: buildStage1FallbackAlignment(mlFace, yaw, pitch)
            if (alignment != null) {
                val lighting = sampleFaceLighting(bitmap, alignment)
                val descriptor = extractFaceDescriptor(bitmap, alignment, box)
                val sharpness = measureFaceSharpness(bitmap, alignment)
                val metrics = extractFaceMetrics(
                    alignment = alignment,
                    meshPoints = stage2.meshPoints,
                    faceSharpness = sharpness
                )
                results.add(
                    DetectedFace(
                        index = idx,
                        box = box,
                        alignment = alignment,
                        lighting = lighting,
                        descriptor = descriptor,
                        leftEyeOpenProb = leftOpen,
                        rightEyeOpenProb = rightOpen,
                        smilingProb = smiling,
                        sharpnessScore = sharpness,
                        rawAlignment = alignment,
                        metrics = metrics
                    )
                )
            }
        }
        results
    }

    private suspend fun directMeshPass(bitmap: Bitmap): List<DetectedFace> {
        val detector = createFreshMeshDetector()
        val meshes = try {
            detector.process(InputImage.fromBitmap(bitmap, 0)).await()
        } catch (_: Throwable) {
            emptyList()
        } finally {
            runCatching { detector.close() }
        }
        return meshes.mapIndexedNotNull { idx, mesh ->
            val pts = mesh.allPoints.map { Point3F(it.position.x, it.position.y, it.position.z) }
            val alignment = ProcrustesAligner.alignFromMesh468(pts) ?: return@mapIndexedNotNull null
            val b = mesh.boundingBox
            val box = FaceBox(
                left = b.left.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                top = b.top.toFloat().coerceIn(0f, bitmap.height.toFloat()),
                right = b.right.toFloat().coerceIn(0f, bitmap.width.toFloat()),
                bottom = b.bottom.toFloat().coerceIn(0f, bitmap.height.toFloat())
            )
            val sharpness = measureFaceSharpness(bitmap, alignment)
            val metrics = extractFaceMetrics(
                alignment = alignment,
                meshPoints = pts,
                faceSharpness = sharpness
            )
            DetectedFace(
                index = idx,
                box = box,
                alignment = alignment,
                lighting = sampleFaceLighting(bitmap, alignment),
                descriptor = extractFaceDescriptor(bitmap, alignment, box),
                sharpnessScore = sharpness,
                rawAlignment = alignment,
                metrics = metrics
            )
        }
    }

    private data class IsolatedCrop(
        val bitmap: Bitmap,
        val inverse: Matrix,
        val scaleToCrop: Float,
        val targetCropBox: FaceBox
    )

    private data class IsolatedStage2Result(
        val alignment: FaceAlignment?,
        val meshPoints: List<Point3F>?,
        val yawDeg: Float,
        val pitchDeg: Float,
        val leftEyeOpenProb: Float,
        val rightEyeOpenProb: Float,
        val smilingProb: Float
    )

    private fun renderIsolatedFaceCrop(
        fullBitmap: Bitmap,
        box: FaceBox,
        otherBoxes: List<FaceBox>,
        straightenDeg: Float,
        paddingFactor: Float,
        cropSize: Int = 384
    ): IsolatedCrop? {
        val faceSpan = max(box.width, box.height).coerceAtLeast(32f)
        val paddedSpan = faceSpan * paddingFactor
        val scaleToCrop = cropSize / paddedSpan

        // Transform full image -> upright crop centered at face box center
        val forward = Matrix().apply {
            postTranslate(-box.centerX, -box.centerY)
            postRotate(straightenDeg)
            postScale(scaleToCrop, scaleToCrop)
            postTranslate(cropSize * 0.5f, cropSize * 0.5f)
        }
        val inverse = Matrix()
        if (!forward.invert(inverse)) return null

        val cropCenter = cropSize * 0.5f
        val halfW = box.width * 0.5f * scaleToCrop
        val halfH = box.height * 0.5f * scaleToCrop
        val targetCropBox = FaceBox(
            left = cropCenter - halfW,
            top = cropCenter - halfH,
            right = cropCenter + halfW,
            bottom = cropCenter + halfH
        )

        val crop = Bitmap.createBitmap(cropSize, cropSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(crop)
        canvas.drawColor(Color.BLACK)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(fullBitmap, forward, paint)

        // Mask out all OTHER detected faces so ML Kit detectors only see the target face,
        // while clipping out the target face's own box so cheek-to-cheek neighbors never erase it.
        if (otherBoxes.isNotEmpty()) {
            val maskPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            val protectRect = RectF(
                targetCropBox.left,
                targetCropBox.top,
                targetCropBox.right,
                targetCropBox.bottom
            )
            canvas.save()
            canvas.clipOutRect(protectRect)
            val corners = FloatArray(8)
            val mapped = FloatArray(8)
            val path = Path()
            for (other in otherBoxes) {
                val padX = other.width * 0.12f
                val padY = other.height * 0.12f
                val l = other.left - padX
                val t = other.top - padY
                val r = other.right + padX
                val b = other.bottom + padY
                corners[0] = l; corners[1] = t
                corners[2] = r; corners[3] = t
                corners[4] = r; corners[5] = b
                corners[6] = l; corners[7] = b
                forward.mapPoints(mapped, corners)
                path.reset()
                path.moveTo(mapped[0], mapped[1])
                path.lineTo(mapped[2], mapped[3])
                path.lineTo(mapped[4], mapped[5])
                path.lineTo(mapped[6], mapped[7])
                path.close()
                canvas.drawPath(path, maskPaint)
            }
            canvas.restore()
        }

        return IsolatedCrop(
            bitmap = crop,
            inverse = inverse,
            scaleToCrop = scaleToCrop,
            targetCropBox = targetCropBox
        )
    }

    private suspend fun runIsolatedFaceAlignment(
        fullBitmap: Bitmap,
        box: FaceBox,
        otherBoxes: List<FaceBox>,
        straightenDeg: Float,
        fallbackFace: Face,
        initialYawDeg: Float,
        initialPitchDeg: Float,
        initialLeftEyeOpenProb: Float,
        initialRightEyeOpenProb: Float,
        initialSmilingProb: Float
    ): IsolatedStage2Result {
        var yaw = initialYawDeg
        var pitch = initialPitchDeg
        var leftOpen = initialLeftEyeOpenProb
        var rightOpen = initialRightEyeOpenProb
        var smiling = initialSmilingProb
        var isolatedFallbackAlignment: FaceAlignment? = null

        val paddingAttempts = floatArrayOf(1.85f, 1.48f, 2.25f)
        for ((attemptIdx, paddingFactor) in paddingAttempts.withIndex()) {
            val isolated = renderIsolatedFaceCrop(
                fullBitmap = fullBitmap,
                box = box,
                otherBoxes = otherBoxes,
                straightenDeg = straightenDeg,
                paddingFactor = paddingFactor
            ) ?: continue

            try {
                // On multi-face frames, run Stage 1 once on the isolated crop so secondary faces get
                // full CONTOUR_MODE_ALL eye contours and clean pose/eye-open scores (ML Kit only
                // computes contours for the single most prominent face on full multi-face images).
                if (attemptIdx == 0 && otherBoxes.isNotEmpty()) {
                    val cropFaces = try {
                        faceDetector.process(InputImage.fromBitmap(isolated.bitmap, 0)).await()
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    if (cropFaces.isNotEmpty()) {
                        val cropFaceBoxes = cropFaces.map { f ->
                            val r = f.boundingBox
                            FaceBox(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
                        }
                        val matchIdx = selectTargetMeshIndex(cropFaceBoxes, isolated.targetCropBox)
                        if (matchIdx >= 0) {
                            val soloFace = cropFaces[matchIdx]
                            yaw = soloFace.headEulerAngleY
                            pitch = soloFace.headEulerAngleX
                            leftOpen = soloFace.leftEyeOpenProbability ?: leftOpen
                            rightOpen = soloFace.rightEyeOpenProbability ?: rightOpen
                            smiling = soloFace.smilingProbability ?: smiling
                            isolatedFallbackAlignment = buildMappedCropStage1Fallback(
                                cropFace = soloFace,
                                inverse = isolated.inverse,
                                yawDeg = yaw,
                                pitchDeg = pitch
                            )?.takeIf { isAlignmentConsistentWithBox(it, box) }
                        }
                    }
                }

                val detector = createFreshMeshDetector()
                val meshes = try {
                    detector.process(InputImage.fromBitmap(isolated.bitmap, 0)).await()
                } catch (_: Throwable) {
                    emptyList()
                } finally {
                    runCatching { detector.close() }
                }

                if (meshes.isNotEmpty()) {
                    val meshBoxes = meshes.map { m ->
                        val r = m.boundingBox
                        FaceBox(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(), r.bottom.toFloat())
                    }
                    val bestIdx = selectTargetMeshIndex(meshBoxes, isolated.targetCropBox)
                    if (bestIdx >= 0) {
                        val rawPts = meshes[bestIdx].allPoints
                        if (rawPts.size >= 468) {
                            // Map all 468 3D points back into original full-image coordinates!
                            val xyIn = FloatArray(rawPts.size * 2)
                            for (i in rawPts.indices) {
                                xyIn[i * 2] = rawPts[i].position.x
                                xyIn[i * 2 + 1] = rawPts[i].position.y
                            }
                            val xyOut = FloatArray(rawPts.size * 2)
                            isolated.inverse.mapPoints(xyOut, xyIn)

                            val invScaleZ = 1f / isolated.scaleToCrop
                            val mapped3D = ArrayList<Point3F>(rawPts.size)
                            for (i in rawPts.indices) {
                                mapped3D.add(
                                    Point3F(
                                        x = xyOut[i * 2],
                                        y = xyOut[i * 2 + 1],
                                        z = rawPts[i].position.z * invScaleZ
                                    )
                                )
                            }

                            val candidate = ProcrustesAligner.alignFromMesh468(
                                meshPoints = mapped3D,
                                yawDeg = yaw,
                                pitchDeg = pitch,
                                leftEyeOpenProb = leftOpen,
                                rightEyeOpenProb = rightOpen
                            )
                            if (candidate != null && isAlignmentConsistentWithBox(candidate, box)) {
                                return IsolatedStage2Result(
                                    alignment = candidate,
                                    meshPoints = mapped3D,
                                    yawDeg = yaw,
                                    pitchDeg = pitch,
                                    leftEyeOpenProb = leftOpen,
                                    rightEyeOpenProb = rightOpen,
                                    smilingProb = smiling
                                )
                            }
                        }
                    }
                }
            } finally {
                isolated.bitmap.recycle()
            }
        }

        val fallback = isolatedFallbackAlignment ?: buildStage1FallbackAlignment(fallbackFace, yaw, pitch)
        return IsolatedStage2Result(
            alignment = fallback,
            meshPoints = null,
            yawDeg = yaw,
            pitchDeg = pitch,
            leftEyeOpenProb = leftOpen,
            rightEyeOpenProb = rightOpen,
            smilingProb = smiling
        )
    }

    private fun buildMappedCropStage1Fallback(
        cropFace: Face,
        inverse: Matrix,
        yawDeg: Float,
        pitchDeg: Float
    ): FaceAlignment? {
        val viewerLeftCrop = contourCentroid(cropFace.getContour(FaceContour.RIGHT_EYE)?.points)
            ?: cropFace.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { Point2F(it.x, it.y) }
            ?: return null
        val viewerRightCrop = contourCentroid(cropFace.getContour(FaceContour.LEFT_EYE)?.points)
            ?: cropFace.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { Point2F(it.x, it.y) }
            ?: return null

        fun mapPt(p: Point2F): Point2F {
            val arr = floatArrayOf(p.x, p.y)
            inverse.mapPoints(arr)
            return Point2F(arr[0], arr[1])
        }

        val mappedLeft = mapPt(viewerLeftCrop)
        val mappedRight = mapPt(viewerRightCrop)
        val (lEye, rEye) = if (mappedLeft.x <= mappedRight.x) {
            mappedLeft to mappedRight
        } else {
            mappedRight to mappedLeft
        }
        val noseBase = cropFace.getLandmark(FaceLandmark.NOSE_BASE)?.position?.let { mapPt(Point2F(it.x, it.y)) }
        val noseBridgeTop = cropFace.getContour(FaceContour.NOSE_BRIDGE)?.points?.firstOrNull()?.let {
            mapPt(Point2F(it.x, it.y))
        }

        return ProcrustesAligner.alignFromLandmarksFallback(
            leftEye = lEye,
            rightEye = rEye,
            noseBase = noseBase,
            noseBridgeTop = noseBridgeTop,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg
        )
    }

    private fun buildStage1FallbackAlignment(
        face: Face,
        yawDeg: Float,
        pitchDeg: Float
    ): FaceAlignment? {
        // In ML Kit, RIGHT_EYE is the subject's right eye (viewer's LEFT in upright photo)
        val viewerLeft = contourCentroid(face.getContour(FaceContour.RIGHT_EYE)?.points)
            ?: face.getLandmark(FaceLandmark.RIGHT_EYE)?.position?.let { Point2F(it.x, it.y) }
        val viewerRight = contourCentroid(face.getContour(FaceContour.LEFT_EYE)?.points)
            ?: face.getLandmark(FaceLandmark.LEFT_EYE)?.position?.let { Point2F(it.x, it.y) }

        if (viewerLeft == null || viewerRight == null) {
            // Estimate eyes from bounding box only if landmarks missing
            val b = face.boundingBox
            val lx = b.left + b.width() * 0.34f
            val rx = b.left + b.width() * 0.66f
            val ey = b.top + b.height() * 0.38f
            return ProcrustesAligner.alignFromLandmarksFallback(
                leftEye = Point2F(lx, ey),
                rightEye = Point2F(rx, ey),
                yawDeg = yawDeg,
                pitchDeg = pitchDeg
            )
        }

        // Ensure viewerLeft is actually left of viewerRight along the horizontal axis
        val (lEye, rEye) = if (viewerLeft.x <= viewerRight.x) {
            viewerLeft to viewerRight
        } else {
            viewerRight to viewerLeft
        }
        val noseBase = face.getLandmark(FaceLandmark.NOSE_BASE)?.position?.let { Point2F(it.x, it.y) }
        val noseBridgePts = face.getContour(FaceContour.NOSE_BRIDGE)?.points
        val noseBridgeTop = noseBridgePts?.firstOrNull()?.let { Point2F(it.x, it.y) }

        return ProcrustesAligner.alignFromLandmarksFallback(
            leftEye = lEye,
            rightEye = rEye,
            noseBase = noseBase,
            noseBridgeTop = noseBridgeTop,
            yawDeg = yawDeg,
            pitchDeg = pitchDeg
        )
    }

    private fun contourCentroid(points: List<android.graphics.PointF>?): Point2F? {
        if (points.isNullOrEmpty()) return null
        var sx = 0f
        var sy = 0f
        for (p in points) {
            sx += p.x
            sy += p.y
        }
        return Point2F(sx / points.size, sy / points.size)
    }

    /**
     * Samples robust skin-region luminance, RGB chromaticity, and contrast spread from the
     * aligned forehead, cheek, and upper nasal bridge zones (excluding eyes, brows, mouth,
     * and out-of-bounds pixels).
     */
    fun sampleFaceLighting(bitmap: Bitmap, alignment: FaceAlignment): LightingStats =
        sampleFaceLightingFromBitmap(bitmap, alignment)

    /**
     * Computes a compact 56-dim L2-normalized appearance + structural descriptor of the aligned face
     * for automatic multi-face subject matching (e.g., picking Baby Luka out of parent+baby photos).
     */
    private fun extractFaceDescriptor(
        bitmap: Bitmap,
        alignment: FaceAlignment,
        box: FaceBox
    ): FloatArray {
        val grid = 6 // 6x6 = 36 luminance structure values + 18 coarse color values + 2 geometry ratios
        val patchSize = 24
        val patch = renderAlignedFacePatch(bitmap, alignment, patchSize, 0.34f)
        try {
            val out = FloatArray(56)
            val cellW = patchSize / grid
            val pixels = IntArray(patchSize * patchSize)
            patch.getPixels(pixels, 0, patchSize, 0, 0, patchSize, patchSize)

            // 1. Zero-mean normalized 6x6 luminance structure grid (invariant to overall brightness!)
            var meanL = 0f
            for (gy in 0 until grid) {
                for (gx in 0 until grid) {
                    var sum = 0f
                    var cnt = 0
                    for (dy in 0 until cellW) {
                        for (dx in 0 until cellW) {
                            val c = pixels[(gy * cellW + dy) * patchSize + (gx * cellW + dx)]
                            val l = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)) / 255f
                            sum += l
                            cnt++
                        }
                    }
                    val v = sum / cnt.coerceAtLeast(1)
                    out[gy * grid + gx] = v
                    meanL += v
                }
            }
            meanL /= 36f
            var stdL = 0f
            for (i in 0 until 36) {
                out[i] -= meanL
                stdL += out[i] * out[i]
            }
            stdL = sqrt((stdL / 36f).toDouble()).toFloat().coerceAtLeast(0.05f)
            for (i in 0 until 36) out[i] /= stdL

            // 2. Coarse 3x2 chromaticity (skin/hair tone signature) -> 18 dims
            val regions = 6
            var idx = 36
            for (ry in 0 until 2) {
                for (rx in 0 until 3) {
                    var rs = 0f
                    var gs = 0f
                    var bs = 0f
                    var cnt = 0
                    val y0 = ry * (patchSize / 2)
                    val x0 = rx * (patchSize / 3)
                    for (y in y0 until min(patchSize, y0 + patchSize / 2)) {
                        for (x in x0 until min(patchSize, x0 + patchSize / 3)) {
                            val c = pixels[y * patchSize + x]
                            val r = Color.red(c) / 255f
                            val g = Color.green(c) / 255f
                            val b = Color.blue(c) / 255f
                            val sum = (r + g + b).coerceAtLeast(0.05f)
                            rs += r / sum
                            gs += g / sum
                            bs += b / sum
                            cnt++
                        }
                    }
                    val d = cnt.coerceAtLeast(1).toFloat()
                    out[idx++] = (rs / d - 0.333f) * 2.2f
                    out[idx++] = (gs / d - 0.333f) * 2.2f
                    out[idx++] = (bs / d - 0.333f) * 2.2f
                }
            }
            // 3. Facial geometry proportions (eye distance / box width & aspect ratio)
            out[54] = (alignment.effectiveEyeDist / box.width.coerceAtLeast(1f))
            out[55] = (box.width / box.height.coerceAtLeast(1f))

            // L2 normalize
            var norm = 0.0
            for (v in out) norm += (v * v).toDouble()
            val invNorm = if (norm > 1e-9) (1.0 / sqrt(norm)).toFloat() else 1f
            for (i in out.indices) out[i] *= invNorm
            return out
        } finally {
            patch.recycle()
        }
    }

    /**
     * Extracts pure rigid bony face-structure metrics (eye corners, eye sockets, nose, cheekbones,
     * 3D rigid pose, dead-blink EAR, and contrast-normalized inner-face focus).
     */
    private fun extractFaceMetrics(
        alignment: FaceAlignment,
        meshPoints: List<Point3F>?,
        faceSharpness: Float
    ): FaceMetrics {
        if (meshPoints == null || meshPoints.size < 468) {
            return FaceMetrics(
                has3DMesh = false,
                faceSharpness = faceSharpness
            )
        }
        return FaceMetricsExtractor.extractFromMesh468(
            meshPoints = meshPoints,
            alignment = alignment,
            faceSharpness = faceSharpness
        )
    }

    /**
     * Measures contrast-normalized, lighting-invariant optical focus sharpness strictly inside
     * the inner face oval (eyes, brows, nose bridge; zero background/hair/body pixels).
     */
    private fun measureFaceSharpness(bitmap: Bitmap, alignment: FaceAlignment): Float {
        val size = FaceMetricsExtractor.SHARPNESS_PATCH_SIZE
        val patch = renderAlignedFacePatch(bitmap, alignment, size, FaceMetricsExtractor.SHARPNESS_EYE_FRACTION)
        try {
            val pixels = IntArray(size * size)
            patch.getPixels(pixels, 0, size, 0, 0, size, size)
            val luma = FloatArray(size * size) { i ->
                val c = pixels[i]
                0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)
            }
            return FaceMetricsExtractor.computeInnerFaceSharpnessFromGray(
                gray = luma,
                size = size,
                eyeFraction = FaceMetricsExtractor.SHARPNESS_EYE_FRACTION,
                eyeYFraction = FaceMetricsExtractor.SHARPNESS_EYE_Y
            )
        } finally {
            patch.recycle()
        }
    }

    private fun renderAlignedFacePatch(
        src: Bitmap,
        alignment: FaceAlignment,
        size: Int,
        eyeFraction: Float
    ): Bitmap = renderAlignedFacePatchBitmap(src, alignment, size, eyeFraction, fillTransparent = false)

    fun close() {
        runCatching { faceDetector.close() }
    }

    companion object {
        internal const val LIGHTING_PATCH_SIZE = 48
        internal const val LIGHTING_EYE_FRACTION = 0.36f
        internal const val LIGHTING_EYE_Y = 0.42f

        internal fun renderAlignedFacePatchBitmap(
            src: Bitmap,
            alignment: FaceAlignment,
            size: Int,
            eyeFraction: Float,
            fillTransparent: Boolean
        ): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val params = ProcrustesAligner.computeRenderTransform(
                alignment = alignment,
                outputWidth = size,
                outputHeight = size,
                faceSizeFraction = eyeFraction,
                eyeVerticalAnchor = LIGHTING_EYE_Y,
                srcWidth = src.width,
                srcHeight = src.height,
                autoFillFrame = false
            )
            val m = Matrix().apply {
                postTranslate(-params.pivotSrcX, -params.pivotSrcY)
                postRotate(params.rotationDeg)
                postScale(params.scale, params.scale)
                postTranslate(params.targetX, params.targetY)
            }
            val canvas = Canvas(out)
            if (fillTransparent) {
                canvas.drawColor(Color.TRANSPARENT)
            } else {
                canvas.drawColor(Color.rgb(128, 128, 128))
            }
            canvas.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
            return out
        }

        fun sampleFaceLightingFromBitmap(bitmap: Bitmap, alignment: FaceAlignment): LightingStats {
            val size = LIGHTING_PATCH_SIZE
            val patch = renderAlignedFacePatchBitmap(
                src = bitmap,
                alignment = alignment,
                size = size,
                eyeFraction = LIGHTING_EYE_FRACTION,
                fillTransparent = true
            )
            return try {
                val pixels = IntArray(size * size)
                patch.getPixels(pixels, 0, size, 0, 0, size, size)
                sampleFaceLightingFromPixels(
                    pixels = pixels,
                    size = size,
                    eyeFraction = LIGHTING_EYE_FRACTION,
                    eyeYFraction = LIGHTING_EYE_Y
                )
            } finally {
                patch.recycle()
            }
        }

        internal fun isSkinSamplePoint(dx: Float, dy: Float): Boolean {
            // Forehead ellipse (above eyebrows, below hairline)
            val fhX = dx / 0.56f
            val fhY = (dy + 0.43f) / 0.22f
            if (fhX * fhX + fhY * fhY <= 1f) return true

            // Left cheek ellipse (below left eye, above mouth)
            val lcX = (dx + 0.46f) / 0.26f
            val lcY = (dy - 0.44f) / 0.24f
            if (lcX * lcX + lcY * lcY <= 1f) return true

            // Right cheek ellipse (below right eye, above mouth)
            val rcX = (dx - 0.46f) / 0.26f
            val rcY = (dy - 0.44f) / 0.24f
            if (rcX * rcX + rcY * rcY <= 1f) return true

            // Upper nasal bridge between eyes and nose tip
            val nbX = dx / 0.18f
            val nbY = (dy - 0.26f) / 0.22f
            return nbX * nbX + nbY * nbY <= 1f
        }

        internal fun sampleFaceLightingFromPixels(
            pixels: IntArray,
            size: Int,
            eyeFraction: Float = LIGHTING_EYE_FRACTION,
            eyeYFraction: Float = LIGHTING_EYE_Y
        ): LightingStats {
            if (size <= 0 || pixels.size < size * size || eyeFraction <= 0.01f) {
                return LightingStats()
            }
            val maxSamples = size * size
            val lumas = FloatArray(maxSamples)
            val rs = FloatArray(maxSamples)
            val gs = FloatArray(maxSamples)
            val bs = FloatArray(maxSamples)
            var count = 0

            for (y in 0 until size) {
                val v = (y + 0.5f) / size
                val dy = (v - eyeYFraction) / eyeFraction
                val rowOff = y * size
                for (x in 0 until size) {
                    val u = (x + 0.5f) / size
                    val dx = (u - 0.5f) / eyeFraction
                    if (!isSkinSamplePoint(dx, dy)) continue

                    val c = pixels[rowOff + x]
                    val alpha = (c ushr 24) and 0xFF
                    if (alpha < 250) continue

                    val r = ((c ushr 16) and 0xFF) / 255f
                    val g = ((c ushr 8) and 0xFF) / 255f
                    val b = (c and 0xFF) / 255f
                    val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    if (luma in 0.02f..0.98f) {
                        lumas[count] = luma
                        rs[count] = r
                        gs[count] = g
                        bs[count] = b
                        count++
                    }
                }
            }
            if (count < 16) return LightingStats()

            val order = Array(count) { it }
            order.sortWith { a, b -> lumas[a].compareTo(lumas[b]) }

            // Interquartile (p25..p75) mean rejects glare hotspots and dark shadow/brow outliers
            // while keeping R, G, B and luma strictly self-consistent.
            val lo = count / 4
            val hi = max(lo + 1, (count * 3 + 3) / 4)
            var lSum = 0.0
            var rSum = 0.0
            var gSum = 0.0
            var bSum = 0.0
            for (k in lo until hi) {
                val idx = order[k]
                lSum += lumas[idx]
                rSum += rs[idx]
                gSum += gs[idx]
                bSum += bs[idx]
            }
            val iqCount = (hi - lo).coerceAtLeast(1)

            fun lumaPercentile(p: Float): Float {
                val pos = p.coerceIn(0f, 1f) * (count - 1)
                val i0 = pos.toInt().coerceIn(0, count - 1)
                val i1 = (i0 + 1).coerceAtMost(count - 1)
                val frac = pos - i0
                val v0 = lumas[order[i0]]
                val v1 = lumas[order[i1]]
                return v0 + frac * (v1 - v0)
            }

            val spread = (lumaPercentile(0.85f) - lumaPercentile(0.15f)).coerceAtLeast(0f)
            return LightingStats(
                meanLuma = (lSum / iqCount).toFloat(),
                meanR = (rSum / iqCount).toFloat(),
                meanG = (gSum / iqCount).toFloat(),
                meanB = (bSum / iqCount).toFloat(),
                lumaSpread = spread,
                sampledV2 = true
            )
        }

        internal fun boxIoU(a: FaceBox, b: FaceBox): Float {
            val interW = (min(a.right, b.right) - max(a.left, b.left)).coerceAtLeast(0f)
            val interH = (min(a.bottom, b.bottom) - max(a.top, b.top)).coerceAtLeast(0f)
            val inter = interW * interH
            if (inter <= 0f) return 0f
            val areaA = a.width * a.height
            val areaB = b.width * b.height
            val union = (areaA + areaB - inter).coerceAtLeast(1f)
            return inter / union
        }

        /**
         * Drops near-duplicate Stage-1 detections (IoU > 0.65) while preserving distinct faces
         * even when two people stand cheek-to-cheek.
         */
        internal fun deduplicateFaceBoxIndices(boxes: List<FaceBox>, iouThreshold: Float = 0.65f): List<Int> {
            if (boxes.size <= 1) return boxes.indices.toList()
            val sortedByArea = boxes.indices.sortedByDescending { i -> boxes[i].width * boxes[i].height }
            val kept = ArrayList<Int>(boxes.size)
            for (idx in sortedByArea) {
                val candidate = boxes[idx]
                val isDuplicate = kept.any { keptIdx -> boxIoU(candidate, boxes[keptIdx]) > iouThreshold }
                if (!isDuplicate) kept.add(idx)
            }
            kept.sort()
            return kept
        }

        /**
         * Returns all boxes belonging to OTHER faces (excluding [targetBox] and any near-duplicate of it).
         */
        internal fun filterOtherFaceBoxes(targetBox: FaceBox, allBoxes: List<FaceBox>): List<FaceBox> {
            return allBoxes.filter { other ->
                other !== targetBox && boxIoU(targetBox, other) <= 0.45f
            }
        }

        /**
         * Computes the clockwise Android Matrix.postRotate angle (degrees) to straighten a face crop.
         * Prefers the direct eye-line angle when both Stage-1 eyes exist; falls back to ML Kit
         * headEulerAngleZ (positive = CCW tilt in image plane, so +eulerZ CW straightens it).
         */
        internal fun computeStraightenRotationDeg(
            viewerLeftEye: Point2F?,
            viewerRightEye: Point2F?,
            eulerZDeg: Float
        ): Float {
            if (viewerLeftEye != null && viewerRightEye != null) {
                val (lEye, rEye) = if (viewerLeftEye.x <= viewerRightEye.x) {
                    viewerLeftEye to viewerRightEye
                } else {
                    viewerRightEye to viewerLeftEye
                }
                val dx = rEye.x - lEye.x
                val dy = rEye.y - lEye.y
                if (hypot(dx.toDouble(), dy.toDouble()) > 4.0) {
                    val eyeAngleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
                    return (-eyeAngleDeg).coerceIn(-60f, 60f)
                }
            }
            return eulerZDeg.coerceIn(-60f, 60f)
        }

        /**
         * Picks the candidate mesh/face box in crop space that genuinely belongs to [targetCropBox],
         * rejecting neighboring or background faces that fall outside the target face's position/size.
         */
        internal fun selectTargetMeshIndex(meshBoxes: List<FaceBox>, targetCropBox: FaceBox): Int {
            if (meshBoxes.isEmpty()) return -1
            val targetSpan = max(targetCropBox.width, targetCropBox.height).coerceAtLeast(1f)
            val targetArea = (targetCropBox.width * targetCropBox.height).coerceAtLeast(1f)

            var bestIdx = -1
            var bestScore = Float.NEGATIVE_INFINITY
            for ((i, m) in meshBoxes.withIndex()) {
                val centerDist = hypot(
                    (m.centerX - targetCropBox.centerX).toDouble(),
                    (m.centerY - targetCropBox.centerY).toDouble()
                ).toFloat()
                val normCenterDist = centerDist / targetSpan
                if (normCenterDist > 0.42f) continue

                val meshSpan = max(m.width, m.height).coerceAtLeast(1f)
                val scaleRatio = meshSpan / targetSpan
                if (scaleRatio < 0.45f || scaleRatio > 1.85f) continue

                val interW = (min(m.right, targetCropBox.right) - max(m.left, targetCropBox.left)).coerceAtLeast(0f)
                val interH = (min(m.bottom, targetCropBox.bottom) - max(m.top, targetCropBox.top)).coerceAtLeast(0f)
                val interArea = interW * interH
                val minArea = min(targetArea, (m.width * m.height).coerceAtLeast(1f))
                val overlapRatio = interArea / minArea
                if (overlapRatio < 0.25f) continue

                val score = overlapRatio - 0.85f * normCenterDist - 0.25f * abs(scaleRatio - 1f)
                if (score > bestScore) {
                    bestScore = score
                    bestIdx = i
                }
            }
            return bestIdx
        }

        /**
         * Guards against degenerate inverse-mapped alignments by confirming eyes fall inside a
         * plausible window around the Stage-1 [box].
         */
        internal fun isAlignmentConsistentWithBox(alignment: FaceAlignment, box: FaceBox): Boolean {
            val span = max(box.width, box.height).coerceAtLeast(16f)
            val pad = span * 0.45f
            if (alignment.eyeCenterX !in (box.left - pad)..(box.right + pad)) return false
            if (alignment.eyeCenterY !in (box.top - pad)..(box.bottom + pad)) return false
            if (alignment.effectiveEyeDist < span * 0.12f || alignment.effectiveEyeDist > span * 1.15f) return false
            return true
        }
    }
}
