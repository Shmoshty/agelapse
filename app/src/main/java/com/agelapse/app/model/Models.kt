package com.agelapse.app.model

import java.util.UUID

enum class AspectRatioPreset(
    val label: String,
    val widthRatio: Int,
    val heightRatio: Int,
    val hdWidth: Int,
    val hdHeight: Int,
    val fastWidth: Int,
    val fastHeight: Int
) {
    SQUARE("1:1", 1, 1, 1080, 1080, 720, 720),
    PORTRAIT_3_4("3:4", 3, 4, 816, 1088, 600, 800),
    PORTRAIT_4_5("4:5", 4, 5, 1080, 1352, 720, 904),
    STORY_9_16("9:16", 9, 16, 1080, 1920, 720, 1280),
    LANDSCAPE_16_9("16:9", 16, 9, 1920, 1080, 1280, 720);

    val aspectFloat: Float get() = widthRatio.toFloat() / heightRatio.toFloat()

    fun exportDimensions(highQuality: Boolean): Pair<Int, Int> =
        if (highQuality) hdWidth to hdHeight else fastWidth to fastHeight
}

enum class EdgeFillStyle(val label: String) {
    LARGE_BLUR("Blurred"),
    FEATHERED_BLUR("Soft Blur"),
    AUTO_FILL("Fill"),
    STUDIO_DARK("Dark"),
    STUDIO_LIGHT("Light")
}

enum class BlendPreset(val label: String, val strength: Float) {
    OFF("Off", 0f),
    SUBTLE("Subtle", 0.30f),
    SMOOTH("Smooth", 0.75f),
    LIQUID("Liquid", 1.00f),
    DREAMY("Dreamy", 1.50f)
}

enum class LightingPreset(val label: String, val strength: Float) {
    OFF("Off", 0f),
    SUBTLE("Subtle", 0.30f),
    BALANCED("Balanced", 0.60f),
    STRONG("Strong", 0.85f),
    FULL("Full", 1.00f)
}

enum class DateStampStyle(val label: String) {
    OFF("Off"),
    DATE("Date"),
    DAY_COUNTER("Day #")
}

enum class TrackerCardLayout(val label: String) {
    STACKED("Stacked"),
    MERGED("Merged")
}

enum class ThemeMode(val label: String) {
    DARK("Dark"),
    LIGHT("Light"),
    SYSTEM("System")
}

enum class SortOrder(val label: String) {
    CHRONOLOGICAL("Oldest first"),
    REVERSE_CHRONOLOGICAL("Newest first")
}

enum class CameraAspectRatio(
    val label: String,
    val widthRatio: Int,
    val heightRatio: Int
) {
    RATIO_3_4("3:4", 3, 4),
    RATIO_9_16("9:16", 9, 16),
    FULL("Full", 9, 20);

    val portraitAspectFloat: Float get() = widthRatio.toFloat() / heightRatio.toFloat()
}

enum class CameraFlashMode(val label: String) {
    OFF("Off"),
    AUTO("Auto"),
    ON("On")
}

data class Point2F(
    val x: Float,
    val y: Float
)

data class Point3F(
    val x: Float,
    val y: Float,
    val z: Float
)

data class FaceBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(1f)
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
    val centerX: Float get() = (left + right) * 0.5f
    val centerY: Float get() = (top + bottom) * 0.5f
}

/**
 * Per-face illumination stats measured inside the forehead and cheek skin mask for
 * exposure, midtone contrast, and white-balance stabilization across frames.
 */
data class LightingStats(
    val meanLuma: Float = 0.5f,
    val meanR: Float = 0.5f,
    val meanG: Float = 0.5f,
    val meanB: Float = 0.5f,
    val lumaSpread: Float = 0f,
    val sampledV2: Boolean = false
)

/**
 * Rigid similarity alignment target in original image pixel coordinates.
 */
data class FaceAlignment(
    val leftEyeX: Float,
    val leftEyeY: Float,
    val rightEyeX: Float,
    val rightEyeY: Float,
    val eyeCenterX: Float,
    val eyeCenterY: Float,
    val effectiveEyeDist: Float,
    val rollDeg: Float,
    val yawDeg: Float = 0f,
    val pitchDeg: Float = 0f,
    val used3DMesh: Boolean = false,
    val isManual: Boolean = false,
    val refinedToBaseplate: Boolean = false,
    val qualityScore: Float = 1f
) {
    companion object {
        fun fromTwoEyes(
            leftEyeX: Float,
            leftEyeY: Float,
            rightEyeX: Float,
            rightEyeY: Float,
            isManual: Boolean = true
        ): FaceAlignment {
            val dx = rightEyeX - leftEyeX
            val dy = rightEyeY - leftEyeY
            val dist = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(4f)
            val roll = Math.toDegrees(kotlin.math.atan2(dy.toDouble(), dx.toDouble())).toFloat()
            return FaceAlignment(
                leftEyeX = leftEyeX,
                leftEyeY = leftEyeY,
                rightEyeX = rightEyeX,
                rightEyeY = rightEyeY,
                eyeCenterX = (leftEyeX + rightEyeX) * 0.5f,
                eyeCenterY = (leftEyeY + rightEyeY) * 0.5f,
                effectiveEyeDist = dist,
                rollDeg = roll,
                yawDeg = 0f,
                pitchDeg = 0f,
                used3DMesh = false,
                isManual = isManual,
                qualityScore = 1f
            )
        }
    }
}

/**
 * Pure rigid bony face-structure metrics for batch selection.
 *
 * Stores 22 eye-corner-anchored, roll-free, 3D-scale-normalized bony landmarks
 * (eye corners, bony orbital rims/eye sockets, glabella, nasal bridge, nose tip,
 * nostrils, and upper cheekbones), pure 3D rigid pose & nose-depth perspective,
 * plus minimal hard-defect guards (dead-shut blink and contrast-normalized inner-face blur).
 *
 * Deliberately excludes expression (eyelids, eyebrows, gaze, smile, mouth),
 * lower-face shape (chin/jaw), 2D roll, lighting, background, and body/clothing.
 */
data class FaceMetrics(
    val has3DMesh: Boolean = false,
    // 22 rigid bony cranial/midface canonical (x, y) pairs (length 44 when has3DMesh = true)
    val bonyLandmarks: FloatArray = FloatArray(0),
    // Pure 3D rigid bony yaw, pitch, and nose-depth perspective
    val meshYawDeg: Float = 0f,
    val meshPitchDeg: Float = 0f,
    val noseDepthRatio: Float = 0.35f,
    // Geometric eye aspect ratio used ONLY for dead-shut blink safety floor (not expression matching)
    val leftEyeAspectRatio: Float = 0.28f,
    val rightEyeAspectRatio: Float = 0.28f,
    // Contrast-normalized optical focus strictly inside inner-face ellipse
    val faceSharpness: Float = 0.75f
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is FaceMetrics) return false
        return has3DMesh == other.has3DMesh &&
            bonyLandmarks.contentEquals(other.bonyLandmarks) &&
            meshYawDeg == other.meshYawDeg &&
            meshPitchDeg == other.meshPitchDeg &&
            noseDepthRatio == other.noseDepthRatio &&
            leftEyeAspectRatio == other.leftEyeAspectRatio &&
            rightEyeAspectRatio == other.rightEyeAspectRatio &&
            faceSharpness == other.faceSharpness
    }

    override fun hashCode(): Int {
        var result = has3DMesh.hashCode()
        result = 31 * result + bonyLandmarks.contentHashCode()
        result = 31 * result + meshYawDeg.hashCode()
        result = 31 * result + meshPitchDeg.hashCode()
        result = 31 * result + noseDepthRatio.hashCode()
        result = 31 * result + leftEyeAspectRatio.hashCode()
        result = 31 * result + rightEyeAspectRatio.hashCode()
        result = 31 * result + faceSharpness.hashCode()
        return result
    }
}

data class DetectedFace(
    val index: Int,
    val box: FaceBox,
    val alignment: FaceAlignment,
    val lighting: LightingStats = LightingStats(),
    val descriptor: FloatArray = FloatArray(0),
    val leftEyeOpenProb: Float = 1f,
    val rightEyeOpenProb: Float = 1f,
    val smilingProb: Float = 0.2f,
    val sharpnessScore: Float = 0.8f,
    val rawAlignment: FaceAlignment? = null,
    val metrics: FaceMetrics? = null
) {
    /**
     * Original unrefined landmark/3D-mesh alignment prior to baseplate sub-pixel lock,
     * so switching baseplate or face selection always refines cleanly from the raw baseline.
     */
    val unrefinedAlignment: FaceAlignment
        get() = rawAlignment ?: alignment

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DetectedFace) return false
        return index == other.index &&
            box == other.box &&
            alignment == other.alignment &&
            rawAlignment == other.rawAlignment &&
            lighting == other.lighting &&
            leftEyeOpenProb == other.leftEyeOpenProb &&
            rightEyeOpenProb == other.rightEyeOpenProb &&
            smilingProb == other.smilingProb &&
            sharpnessScore == other.sharpnessScore &&
            metrics == other.metrics &&
            descriptor.contentEquals(other.descriptor)
    }

    override fun hashCode(): Int {
        var result = index
        result = 31 * result + box.hashCode()
        result = 31 * result + alignment.hashCode()
        result = 31 * result + (rawAlignment?.hashCode() ?: 0)
        result = 31 * result + lighting.hashCode()
        result = 31 * result + (metrics?.hashCode() ?: 0)
        result = 31 * result + descriptor.contentHashCode()
        return result
    }
}

data class PhotoEntry(
    val id: String = UUID.randomUUID().toString(),
    val fileName: String,
    val width: Int,
    val height: Int,
    val capturedAtMillis: Long,
    val addedAtMillis: Long = System.currentTimeMillis(),
    val faces: List<DetectedFace> = emptyList(),
    val selectedFaceIndex: Int = -1,
    val manualAlignment: FaceAlignment? = null,
    val manualLighting: LightingStats? = null,
    val excluded: Boolean = false,
    val extraRotationDeg: Int = 0
) {
    val activeFace: DetectedFace?
        get() = faces.getOrNull(selectedFaceIndex)

    val activeAlignment: FaceAlignment?
        get() = manualAlignment ?: activeFace?.alignment

    val activeLighting: LightingStats
        get() = if (manualAlignment != null) {
            manualLighting ?: activeFace?.lighting ?: LightingStats()
        } else {
            activeFace?.lighting ?: LightingStats()
        }

    val hasMultipleFaces: Boolean
        get() = faces.size > 1

    val needsAttention: Boolean
        get() = !excluded && activeAlignment == null
}

data class RenderConfig(
    val fps: Int = 8,
    val faceSize: Float = 0.26f, // Zoom: inter-ocular span as fraction of min(w, h): 0.12..0.50
    val eyeVerticalAnchor: Float = 0.43f,
    val offsetX: Float = 0f, // Horizontal framing offset (-0.25..+0.25)
    val offsetY: Float = 0f, // Vertical framing offset (-0.25..+0.25)
    val aspectRatio: AspectRatioPreset = AspectRatioPreset.SQUARE,
    val edgeFillStyle: EdgeFillStyle = EdgeFillStyle.LARGE_BLUR,
    val lightingStrength: Float = LightingPreset.BALANCED.strength, // Continuous 0.0 (Off) .. 1.0 (Full)
    val blendStrength: Float = 0.30f, // Continuous 0.0 (Off) .. 1.0 (Full Crossfade) .. 1.5 (Multi-frame Dreamy)
    val showDayCounterStamp: Boolean = false,
    val showWeekCounterStamp: Boolean = false,
    val showMonthCounterStamp: Boolean = false,
    val showElapsedStamp: Boolean = false,
    val showDateStamp: Boolean = false,
    val showTimeStamp: Boolean = false,
    val showPhotoCounterStamp: Boolean = false,
    val showProgressStamp: Boolean = false,
    val trackerCardLayout: TrackerCardLayout = TrackerCardLayout.STACKED,
    val boomerang: Boolean = false,
    val highQuality: Boolean = true
) {
    val matchLighting: Boolean
        get() = lightingStrength > 0.01f

    val hasAnyStamp: Boolean
        get() = showDayCounterStamp ||
            showWeekCounterStamp ||
            showMonthCounterStamp ||
            showElapsedStamp ||
            showDateStamp ||
            showTimeStamp ||
            showPhotoCounterStamp ||
            showProgressStamp
}

data class Project(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val photos: List<PhotoEntry> = emptyList(),
    val baseplatePhotoId: String? = null,
    val standaloneBaseplate: PhotoEntry? = null,
    val sortOrder: SortOrder = SortOrder.REVERSE_CHRONOLOGICAL,
    val renderConfig: RenderConfig = RenderConfig(),
    val seenMediaStoreIds: Set<Long> = emptySet()
) {
    val chronologicalPhotos: List<PhotoEntry>
        get() = photos.sortedWith(
            compareBy<PhotoEntry> { it.capturedAtMillis }.thenBy { it.addedAtMillis }
        )

    val orderedPhotos: List<PhotoEntry>
        get() = when (sortOrder) {
            SortOrder.CHRONOLOGICAL -> chronologicalPhotos
            SortOrder.REVERSE_CHRONOLOGICAL -> photos.sortedWith(
                compareByDescending<PhotoEntry> { it.capturedAtMillis }.thenByDescending { it.addedAtMillis }
            )
        }

    /**
     * Timelapse playback and export always flow forward chronologically (oldest -> newest)
     * regardless of how the main photo grid is sorted.
     */
    val activePhotos: List<PhotoEntry>
        get() = chronologicalPhotos.filter { !it.excluded && it.activeAlignment != null }

    /**
     * Resolves the active baseplate used for camera ghost overlay, batch ranking, and reference alignment:
     * 1. Explicit standalone baseplate if imported
     * 2. Explicit timeline photo chosen as baseplate
     * 3. Automatically defaults to the earliest aligned photo in the project
     */
    val activeBaseplate: PhotoEntry?
        get() = standaloneBaseplate
            ?: baseplatePhotoId?.let { id -> photos.find { it.id == id && it.activeAlignment != null } }
            ?: chronologicalPhotos.firstOrNull { !it.excluded && it.activeAlignment != null }

    fun isBaseplatePhoto(photoId: String): Boolean {
        if (standaloneBaseplate != null) return false
        return activeBaseplate?.id == photoId
    }
}

data class ExportedVideo(
    val id: String = UUID.randomUUID().toString(),
    val projectId: String,
    val projectName: String,
    val fileName: String,
    val thumbFileName: String,
    val createdAtMillis: Long = System.currentTimeMillis(),
    val durationMs: Long,
    val frameCount: Int,
    val fps: Int,
    val width: Int,
    val height: Int,
    val fileSizeBytes: Long
)

enum class ShootBatchCameraMode(val shortLabel: String, val description: String) {
    NATIVE_GALLERY(
        shortLabel = "Phone",
        description = "Opens your phone's camera app normally. Take as many shots as you want, then return to Agelapse to keep the best one. Photos save to your gallery first."
    ),
    NATIVE_PRIVATE(
        shortLabel = "Private",
        description = "Uses your phone's camera app, but saves shots only inside Agelapse so extra takes never appear in your gallery or Google Photos. You confirm after each shot."
    ),
    BUILT_IN(
        shortLabel = "Built-in",
        description = "Uses Agelapse's camera with an alignment overlay. Extra takes stay inside Agelapse and never appear in your gallery or Google Photos."
    )
}

data class AppSettings(
    val themeMode: ThemeMode = ThemeMode.DARK,
    val reminderEnabled: Boolean = false,
    val reminderHour: Int = 20,
    val reminderMinute: Int = 0,
    val defaultGhostOpacity: Float = 0.35f,
    val showCameraGhost: Boolean = true,
    val showCameraGuide: Boolean = true,
    val showAlignedThumbnails: Boolean = true,
    val smartDailyImportBatching: Boolean = true,
    val dayStartHour: Int = 4, // 0..11 (default 4:00 AM so after-midnight selfies stay on the previous day)
    val previewAddedPhotos: Boolean = true,
    val batchWinHistory: List<Int> = emptyList(),
    val cameraAspectRatio: CameraAspectRatio = CameraAspectRatio.RATIO_3_4,
    val cameraUseFront: Boolean = true,
    val cameraMirrorFrontPhoto: Boolean = false,
    val cameraFlashMode: CameraFlashMode = CameraFlashMode.OFF,
    val cameraPreferHdr: Boolean = true,
    val cameraGhostScale: Float = 1.0f,
    val useNativeCameraByDefault: Boolean = true,
    val shootBatchCameraMode: ShootBatchCameraMode = ShootBatchCameraMode.NATIVE_GALLERY,
    val autoDetectCameraRoll: Boolean = false,
    val offerTrashRejectedShots: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val lastUpdateCheckMillis: Long = 0L,
    val dismissedUpdateTag: String? = null
)

data class BatchRankedCandidate(
    val rank: Int,              // 1-based rank among close matches (1 = algorithm's top pick)
    val originalShotNumber: Int,// 1-based capture/import order in the batch
    val scorePercent: Int,      // 1..100 structural match percentage
    val entry: PhotoEntry,
    val filePath: String,       // Absolute path to saved project photo (#1) or staged cache file (#2..#K)
    val sourceUri: String? = null
)

data class BatchCandidateGroup(
    val projectId: String,
    val savedPhotoId: String,               // Current PhotoEntry.id stored in the project
    val candidates: List<BatchRankedCandidate>, // Close matches in descending ranked order
    val selectedRankIndex: Int = 0,         // 0-based index into candidates currently saved in project
    val stagingDirPath: String? = null,     // Cache dir holding runner-up JPEGs until preview exits
    val allSessionSourceUris: List<String> = emptyList()
)

data class BatchImportSummary(
    val addedCount: Int,
    val totalInputCount: Int,
    val dayGroupCount: Int,
    val mergedCount: Int,
    val failedCount: Int = 0,
    val undatedKeptCount: Int = 0,
    val addedPhotoIds: List<String> = emptyList(),
    val rejectedSourceUris: List<String> = emptyList(),
    val candidateGroups: List<BatchCandidateGroup> = emptyList()
)

data class CameraBatchResult(
    val winner: PhotoEntry?,
    val winningShotNumber: Int, // 1-based shot index in batch
    val totalShots: Int,
    val matchScorePercent: Int,
    val discardedCount: Int,
    val rejectedSourceUris: List<String> = emptyList(),
    val candidateGroup: BatchCandidateGroup? = null
)
