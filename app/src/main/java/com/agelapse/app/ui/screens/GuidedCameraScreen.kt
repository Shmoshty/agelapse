package com.agelapse.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Matrix as AndroidMatrix
import android.graphics.Paint as AndroidPaint
import android.util.Rational
import android.util.Size
import android.view.Surface as AndroidSurface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Brightness6
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FlashAuto
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.Flip
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Timer10
import androidx.compose.material.icons.outlined.Timer3
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.agelapse.app.alignment.BatchAdvisor
import com.agelapse.app.alignment.ProcrustesAligner
import com.agelapse.app.data.ImageUtils
import com.agelapse.app.model.CameraAspectRatio
import com.agelapse.app.model.CameraFlashMode
import com.agelapse.app.model.FaceAlignment
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.components.FileThumbnail
import com.agelapse.app.ui.theme.EmeraldPrimaryDark
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun GuidedCameraScreen(
    viewModel: AgelapseViewModel,
    projectId: String
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val projects by viewModel.projects.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val project = projects.find { it.id == projectId }

    val recommendedCount = remember(settings.batchWinHistory) {
        BatchAdvisor.recommendBatchSize(settings.batchWinHistory)
    }

    var hasPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> hasPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasPermission) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    // Remembered native camera settings
    var useFrontCamera by remember { mutableStateOf(settings.cameraUseFront) }
    var aspectRatio by remember { mutableStateOf(settings.cameraAspectRatio) }
    var flashMode by remember { mutableStateOf(settings.cameraFlashMode) }
    var mirrorFrontPhoto by remember { mutableStateOf(settings.cameraMirrorFrontPhoto) }
    var preferHdr by remember { mutableStateOf(settings.cameraPreferHdr) }
    var showGhost by remember(settings.showCameraGhost) { mutableStateOf(settings.showCameraGhost) }
    var showGuide by remember(settings.showCameraGuide) { mutableStateOf(settings.showCameraGuide) }
    var ghostOpacity by remember { mutableFloatStateOf(settings.defaultGhostOpacity) }
    var ghostScale by remember { mutableFloatStateOf(settings.cameraGhostScale) }
    var viewfinderSize by remember { mutableStateOf(IntSize.Zero) }

    var timerSeconds by remember { mutableIntStateOf(0) }
    var countdown by remember { mutableIntStateOf(0) }
    var countdownJob by remember { mutableStateOf<Job?>(null) }
    var showToolsSheet by remember { mutableStateOf(false) }

    var isAlignedLive by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }
    var showShutterFlash by remember { mutableStateOf(false) }
    var isFinishingBatch by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var activeExtensionLabel by remember { mutableStateOf<String?>(null) }

    // CameraX runtime handles for zoom, focus, and exposure
    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var activeImageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var minZoomRatio by remember { mutableFloatStateOf(1f) }
    var maxZoomRatio by remember { mutableFloatStateOf(1f) }
    var currentZoomRatio by remember { mutableFloatStateOf(1f) }

    // Tap-to-focus & exposure state
    var focusTapOffset by remember { mutableStateOf<Offset?>(null) }
    var exposureRange by remember { mutableStateOf(0..0) }
    var exposureIndex by remember { mutableIntStateOf(0) }
    var showExposureControls by remember { mutableStateOf(false) }
    var focusHideJob by remember { mutableStateOf<Job?>(null) }

    // Active batch shots (temp files deleted automatically after picking best or cancelling)
    val batchFiles = remember { mutableStateListOf<File>() }
    var committedBatch by remember { mutableStateOf(false) }

    // Native Android System Camera handoff (adds shot directly into batch!)
    var pendingSystemShotFile by remember { mutableStateOf<File?>(null) }
    val systemCameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        val file = pendingSystemShotFile
        pendingSystemShotFile = null
        if (saved && file != null && file.exists() && file.length() > 0L) {
            batchFiles.add(file)
        } else {
            file?.let { runCatching { it.delete() } }
        }
    }

    fun launchSystemCamera() {
        runCatching {
            val tmpFile = File(context.cacheDir, "sys_batch_${System.currentTimeMillis()}_${batchFiles.size}.jpg")
            pendingSystemShotFile = tmpFile
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", tmpFile)
            systemCameraLauncher.launch(uri)
        }.onFailure {
            pendingSystemShotFile = null
            cameraError = "Could not open system camera"
        }
    }

    // Baseplate ghost bitmap rendered at natural selfie scale on a transparent canvas matching the exact viewfinder ratio
    val baseplate = remember(project?.photos, project?.baseplatePhotoId, project?.standaloneBaseplate) {
        project?.activeBaseplate
    }
    val effectiveGhostFaceSize = remember(baseplate?.width, baseplate?.height, baseplate?.activeAlignment, ghostScale) {
        val bp = baseplate
        val align = bp?.activeAlignment
        if (bp != null && align != null) {
            computeGhostFaceSize(bp.width, bp.height, align.effectiveEyeDist, ghostScale)
        } else {
            (0.155f * ghostScale).coerceIn(0.09f, 0.28f)
        }
    }
    val ghostOutputHeight = remember(aspectRatio, viewfinderSize) {
        if (viewfinderSize.width > 0 && viewfinderSize.height > 0) {
            (540f * viewfinderSize.height.toFloat() / viewfinderSize.width.toFloat())
                .roundToInt()
                .coerceIn(540, 1280)
        } else {
            when (aspectRatio) {
                CameraAspectRatio.RATIO_3_4 -> 720
                CameraAspectRatio.RATIO_9_16 -> 960
                CameraAspectRatio.FULL -> 1080
            }
        }
    }
    var ghostBitmap by remember(baseplate?.id) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(baseplate?.id, baseplate?.activeAlignment, effectiveGhostFaceSize, ghostOutputHeight) {
        val bp = baseplate ?: return@LaunchedEffect
        val align = bp.activeAlignment ?: return@LaunchedEffect
        val rendered = withContext(Dispatchers.Default) {
            val file = viewModel.repository.photoFile(projectId, bp.fileName)
            val src = ImageUtils.decodeSampledBitmap(file, 900) ?: return@withContext null
            try {
                val sx = src.width.toFloat() / bp.width.coerceAtLeast(1)
                val sy = src.height.toFloat() / bp.height.coerceAtLeast(1)
                renderGhostOverlayBitmap(
                    src = src,
                    alignment = align.copy(
                        leftEyeX = align.leftEyeX * sx,
                        leftEyeY = align.leftEyeY * sy,
                        rightEyeX = align.rightEyeX * sx,
                        rightEyeY = align.rightEyeY * sy,
                        eyeCenterX = align.eyeCenterX * sx,
                        eyeCenterY = align.eyeCenterY * sy,
                        effectiveEyeDist = align.effectiveEyeDist * ((sx + sy) * 0.5f)
                    ),
                    faceSize = effectiveGhostFaceSize,
                    eyeVerticalAnchor = 0.43f,
                    outWidth = 540,
                    outHeight = ghostOutputHeight
                )
            } finally {
                src.recycle()
            }
        }
        val old = ghostBitmap
        ghostBitmap = rendered
        old?.recycle()
    }

    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val liveFaceDetector = remember {
        FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .build()
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            countdownJob?.cancel()
            focusHideJob?.cancel()
            runCatching { liveFaceDetector.close() }
            analysisExecutor.shutdown()
            ghostBitmap?.recycle()
            if (!committedBatch) {
                batchFiles.forEach { runCatching { it.delete() } }
            }
        }
    }

    fun triggerShutterBlink() {
        scope.launch {
            showShutterFlash = true
            delay(85L)
            showShutterFlash = false
        }
    }

    fun performCaptureNow() {
        val capture = activeImageCapture ?: return
        if (isCapturing || isFinishingBatch) return
        isCapturing = true
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        triggerShutterBlink()

        val tmpFile = File(context.cacheDir, "batch_${System.currentTimeMillis()}_${batchFiles.size}.jpg")
        capture.flashMode = when (flashMode) {
            CameraFlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
            CameraFlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            CameraFlashMode.ON -> ImageCapture.FLASH_MODE_ON
        }
        val metadata = ImageCapture.Metadata().apply {
            isReversedHorizontal = useFrontCamera && mirrorFrontPhoto
        }
        val outputOpts = ImageCapture.OutputFileOptions.Builder(tmpFile)
            .setMetadata(metadata)
            .build()

        capture.takePicture(
            outputOpts,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    batchFiles.add(tmpFile)
                    isCapturing = false
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturing = false
                    cameraError = exception.message ?: "Capture failed"
                }
            }
        )
    }

    fun snapBatchShot() {
        if (isCapturing || isFinishingBatch) return
        if (countdown > 0) {
            countdownJob?.cancel()
            countdown = 0
            return
        }
        if (timerSeconds > 0) {
            countdownJob = scope.launch {
                for (t in timerSeconds downTo 1) {
                    countdown = t
                    delay(1000L)
                }
                countdown = 0
                performCaptureNow()
            }
        } else {
            performCaptureNow()
        }
    }

    // Hardware volume button shutter (standard Android camera ergonomics)
    LaunchedEffect(Unit) {
        viewModel.hardwareShutterEvents.collect {
            if (hasPermission && !isFinishingBatch) {
                snapBatchShot()
            }
        }
    }

    fun finishBatch() {
        if (batchFiles.isEmpty() || isFinishingBatch) return
        countdownJob?.cancel()
        countdown = 0
        isFinishingBatch = true
        committedBatch = true
        val filesCopy = batchFiles.toList()
        viewModel.commitCameraBatch(projectId, filesCopy) {
            isFinishingBatch = false
            viewModel.navigateBack()
        }
    }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    // Keep PreviewView scale type synced with aspect ratio (WYSIWYG framing!)
    LaunchedEffect(aspectRatio) {
        previewView.scaleType = when (aspectRatio) {
            CameraAspectRatio.FULL -> PreviewView.ScaleType.FILL_CENTER
            CameraAspectRatio.RATIO_3_4, CameraAspectRatio.RATIO_9_16 -> PreviewView.ScaleType.FIT_CENTER
        }
    }

    // Bind CameraX with maximum image quality, matching aspect ratio, ViewPort, and OEM HDR/Auto Extensions
    LaunchedEffect(hasPermission, useFrontCamera, aspectRatio, preferHdr, showGuide) {
        if (!hasPermission) return@LaunchedEffect
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            runCatching {
                val provider = providerFuture.get()
                val preferred = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                val fallback = if (useFrontCamera) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                val baseSelector = when {
                    provider.hasCamera(preferred) -> preferred
                    provider.hasCamera(fallback) -> fallback
                    else -> null
                }
                if (baseSelector == null) {
                    cameraError = "No camera available on this device"
                    return@runCatching
                }

                fun bindWithSelector(
                    selector: CameraSelector,
                    allowAnalysis: Boolean,
                    extLabel: String?
                ) {
                    val aspectStrategy = when (aspectRatio) {
                        CameraAspectRatio.RATIO_3_4 -> AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
                        CameraAspectRatio.RATIO_9_16, CameraAspectRatio.FULL -> AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
                    }
                    val previewResolution = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectStrategy)
                        .build()
                    val captureResolution = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(aspectStrategy)
                        .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                        .build()

                    val preview = Preview.Builder()
                        .setResolutionSelector(previewResolution)
                        .build()
                        .also { it.surfaceProvider = previewView.surfaceProvider }

                    val capture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                        .setJpegQuality(98)
                        .setResolutionSelector(captureResolution)
                        .build()

                    val analysis = if (allowAnalysis && showGuide) {
                        @Suppress("DEPRECATION")
                        ImageAnalysis.Builder()
                            .setTargetResolution(Size(480, 640))
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build().also { ia ->
                                ia.setAnalyzer(analysisExecutor) { proxy ->
                                    val mediaImage = proxy.image
                                    if (mediaImage != null) {
                                        val input = InputImage.fromMediaImage(mediaImage, proxy.imageInfo.rotationDegrees)
                                        liveFaceDetector.process(input)
                                            .addOnSuccessListener { faces ->
                                                val f = faces.firstOrNull()
                                                val targetYaw = baseplate?.activeAlignment?.yawDeg ?: 0f
                                                val targetRoll = baseplate?.activeAlignment?.rollDeg ?: 0f
                                                isAlignedLive = f != null &&
                                                    abs(f.headEulerAngleZ - targetRoll) < 10f &&
                                                    abs(f.headEulerAngleY - targetYaw) < 14f
                                            }
                                            .addOnCompleteListener { proxy.close() }
                                    } else {
                                        proxy.close()
                                    }
                                }
                            }
                    } else {
                        isAlignedLive = false
                        null
                    }

                    val groupBuilder = UseCaseGroup.Builder()
                        .addUseCase(preview)
                        .addUseCase(capture)
                    val rotation = previewView.display?.rotation ?: AndroidSurface.ROTATION_0
                    val viewPort = previewView.viewPort ?: ViewPort.Builder(
                        Rational(aspectRatio.widthRatio, aspectRatio.heightRatio),
                        rotation
                    ).setScaleType(ViewPort.FILL_CENTER).build()
                    groupBuilder.setViewPort(viewPort)
                    if (analysis != null) {
                        groupBuilder.addUseCase(analysis)
                    }

                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(lifecycleOwner, selector, groupBuilder.build())
                    boundCamera = cam
                    activeImageCapture = capture
                    activeExtensionLabel = extLabel
                    cameraError = null

                    // Sync exposure capabilities (zoomState is observed via DisposableEffect(boundCamera))
                    val expState = cam.cameraInfo.exposureState
                    if (expState.isExposureCompensationSupported) {
                        val range = expState.exposureCompensationRange
                        exposureRange = range.lower..range.upper
                        exposureIndex = expState.exposureCompensationIndex
                    } else {
                        exposureRange = 0..0
                        exposureIndex = 0
                    }
                }

                if (preferHdr) {
                    val extFuture = ExtensionsManager.getInstanceAsync(context, provider)
                    extFuture.addListener({
                        val extMgr = runCatching { extFuture.get() }.getOrNull()
                        val chosenExtMode = when {
                            extMgr != null && extMgr.isExtensionAvailable(baseSelector, ExtensionMode.AUTO) -> ExtensionMode.AUTO
                            extMgr != null && extMgr.isExtensionAvailable(baseSelector, ExtensionMode.HDR) -> ExtensionMode.HDR
                            else -> null
                        }
                        if (extMgr != null && chosenExtMode != null) {
                            val extSelector = extMgr.getExtensionEnabledCameraSelector(baseSelector, chosenExtMode)
                            val extLabel = if (chosenExtMode == ExtensionMode.HDR) "HDR" else "AUTO HDR"
                            val analysisOk = runCatching {
                                extMgr.isImageAnalysisSupported(baseSelector, chosenExtMode)
                            }.getOrDefault(false)
                            val boundExt = runCatching {
                                bindWithSelector(extSelector, allowAnalysis = analysisOk, extLabel = extLabel)
                                true
                            }.getOrElse {
                                runCatching {
                                    bindWithSelector(extSelector, allowAnalysis = false, extLabel = extLabel)
                                    true
                                }.getOrDefault(false)
                            }
                            if (!boundExt) {
                                runCatching {
                                    bindWithSelector(baseSelector, allowAnalysis = true, extLabel = null)
                                }.onFailure { cameraError = it.message ?: "Unable to start camera" }
                            }
                        } else {
                            runCatching {
                                bindWithSelector(baseSelector, allowAnalysis = true, extLabel = null)
                            }.onFailure { cameraError = it.message ?: "Unable to start camera" }
                        }
                    }, mainExecutor)
                } else {
                    bindWithSelector(baseSelector, allowAnalysis = true, extLabel = null)
                }
            }.onFailure {
                cameraError = it.message ?: "Unable to start camera"
            }
        }, mainExecutor)
    }

    // Observe zoomState cleanly without leaking observers across camera flips
    DisposableEffect(boundCamera) {
        val cam = boundCamera
        if (cam == null) {
            onDispose {}
        } else {
            val observer = androidx.lifecycle.Observer<androidx.camera.core.ZoomState> { zs ->
                minZoomRatio = zs.minZoomRatio
                maxZoomRatio = zs.maxZoomRatio
                currentZoomRatio = zs.zoomRatio
            }
            cam.cameraInfo.zoomState.observeForever(observer)
            onDispose {
                cam.cameraInfo.zoomState.removeObserver(observer)
            }
        }
    }

    // Build dynamic native Android zoom presets from sensor capabilities
    val zoomPresets = remember(minZoomRatio, maxZoomRatio) {
        buildList {
            if (minZoomRatio <= 0.85f) {
                add(minZoomRatio)
            }
            add(1.0f)
            if (maxZoomRatio >= 2.0f) {
                add(2.0f)
            } else if (maxZoomRatio >= 1.45f) {
                add(1.5f)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        if (!hasPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera permission needed", color = Color.White, style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Allow camera access to shoot selfies directly in Agelapse.",
                    color = Color.White.copy(alpha = 0.75f),
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(Modifier.height(20.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Camera Permission")
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 1. Clean Native Android Top Utility Bar (sits ABOVE the viewfinder, never blocks face)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = { viewModel.navigateBack() }) {
                        Icon(Icons.Outlined.Close, contentDescription = "Close camera", tint = Color.White)
                    }

                    // Flash mode cycle (Off -> Auto -> On)
                    IconButton(
                        onClick = {
                            val next = when (flashMode) {
                                CameraFlashMode.OFF -> CameraFlashMode.AUTO
                                CameraFlashMode.AUTO -> CameraFlashMode.ON
                                CameraFlashMode.ON -> CameraFlashMode.OFF
                            }
                            flashMode = next
                            viewModel.setCameraFlashMode(next)
                        }
                    ) {
                        val icon = when (flashMode) {
                            CameraFlashMode.OFF -> Icons.Outlined.FlashOff
                            CameraFlashMode.AUTO -> Icons.Outlined.FlashAuto
                            CameraFlashMode.ON -> Icons.Outlined.FlashOn
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = "Flash ${flashMode.label}",
                            tint = if (flashMode == CameraFlashMode.OFF) Color.White else EmeraldPrimaryDark
                        )
                    }

                    // Timer cycle (Off -> 3s -> 10s)
                    IconButton(
                        onClick = {
                            timerSeconds = when (timerSeconds) {
                                0 -> 3
                                3 -> 10
                                else -> 0
                            }
                        }
                    ) {
                        val icon = when (timerSeconds) {
                            3 -> Icons.Outlined.Timer3
                            10 -> Icons.Outlined.Timer10
                            else -> Icons.Outlined.Timer
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = "Timer",
                            tint = if (timerSeconds > 0) EmeraldPrimaryDark else Color.White
                        )
                    }

                    // Aspect Ratio Pill (3:4 -> 9:16 -> Full), matching stock Android Camera
                    Surface(
                        onClick = {
                            val next = when (aspectRatio) {
                                CameraAspectRatio.RATIO_3_4 -> CameraAspectRatio.RATIO_9_16
                                CameraAspectRatio.RATIO_9_16 -> CameraAspectRatio.FULL
                                CameraAspectRatio.FULL -> CameraAspectRatio.RATIO_3_4
                            }
                            aspectRatio = next
                            viewModel.setCameraAspectRatio(next)
                        },
                        shape = CircleShape,
                        color = Color.White.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = aspectRatio.label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp)
                        )
                    }

                    // Agelapse Overlay / Camera Options Toggle
                    IconButton(onClick = { showToolsSheet = !showToolsSheet }) {
                        Icon(
                            Icons.Outlined.Tune,
                            contentDescription = "Overlay and camera options",
                            tint = if (showToolsSheet || showGhost || showGuide) EmeraldPrimaryDark else Color.White
                        )
                    }

                    // 1-tap Handoff to Phone's Native Camera App (adds shot right into this batch!)
                    IconButton(onClick = { launchSystemCamera() }) {
                        Icon(
                            Icons.AutoMirrored.Outlined.OpenInNew,
                            contentDescription = "Open phone camera app",
                            tint = Color.White.copy(alpha = 0.85f)
                        )
                    }
                }

                // 2. Framed Viewfinder Area (WYSIWYG 3:4 / 9:16 / Full)
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    val viewfinderModifier = if (aspectRatio == CameraAspectRatio.FULL) {
                        Modifier.fillMaxSize()
                    } else {
                        val targetAspect = aspectRatio.portraitAspectFloat
                        val containerAspect = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else targetAspect
                        if (containerAspect > targetAspect) {
                            Modifier
                                .height(maxHeight)
                                .aspectRatio(targetAspect)
                        } else {
                            Modifier
                                .width(maxWidth)
                                .aspectRatio(targetAspect)
                        }
                    }

                    Box(
                        modifier = viewfinderModifier
                            .onSizeChanged { viewfinderSize = it }
                            .clip(
                                if (aspectRatio == CameraAspectRatio.FULL) RoundedCornerShape(0.dp)
                                else RoundedCornerShape(14.dp)
                            )
                            .background(Color.Black)
                            .pointerInput(boundCamera, previewView) {
                                detectTapGestures { tap ->
                                    if (showToolsSheet) {
                                        showToolsSheet = false
                                        return@detectTapGestures
                                    }
                                    val cam = boundCamera ?: return@detectTapGestures
                                    val point = previewView.meteringPointFactory.createPoint(tap.x, tap.y)
                                    val action = FocusMeteringAction.Builder(
                                        point,
                                        FocusMeteringAction.FLAG_AF or
                                            FocusMeteringAction.FLAG_AE or
                                            FocusMeteringAction.FLAG_AWB
                                    )
                                        .setAutoCancelDuration(4, TimeUnit.SECONDS)
                                        .build()
                                    cam.cameraControl.startFocusAndMetering(action)
                                    focusTapOffset = tap
                                    showExposureControls = exposureRange.first < exposureRange.last
                                    focusHideJob?.cancel()
                                    focusHideJob = scope.launch {
                                        delay(3200L)
                                        focusTapOffset = null
                                        showExposureControls = false
                                    }
                                }
                            }
                            .pointerInput(boundCamera, minZoomRatio, maxZoomRatio) {
                                detectTransformGestures { _, _, zoom, _ ->
                                    if (abs(zoom - 1f) > 0.005f) {
                                        val cam = boundCamera ?: return@detectTransformGestures
                                        val nextZoom = (currentZoomRatio * zoom).coerceIn(minZoomRatio, maxZoomRatio)
                                        currentZoomRatio = nextZoom
                                        cam.cameraControl.setZoomRatio(nextZoom)
                                    }
                                }
                            }
                    ) {
                        AndroidView(
                            factory = { previewView },
                            modifier = Modifier.fillMaxSize()
                        )

                        // Baseplate Ghost Overlay (transparent backdrop, Fit scale, mirrored on front camera)
                        if (showGhost && ghostBitmap != null && !ghostBitmap!!.isRecycled) {
                            Image(
                                bitmap = ghostBitmap!!.asImageBitmap(),
                                contentDescription = "Baseplate ghost overlay",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = if (useFrontCamera) -1f else 1f
                                    }
                                    .alpha(ghostOpacity)
                            )
                        }

                        // Subtle Alignment Oval & Eye-line Guide (locked 1:1 to ghost face size!)
                        if (showGuide) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val guideColor = if (isAlignedLive) {
                                    EmeraldPrimaryDark
                                } else {
                                    Color.White.copy(alpha = 0.55f)
                                }
                                val cx = size.width * 0.5f
                                val eyeY = size.height * 0.43f
                                val minDim = minOf(size.width, size.height)
                                val eyeDistPx = minDim * effectiveGhostFaceSize
                                val ovalW = (eyeDistPx * 2.35f).coerceIn(minDim * 0.24f, size.width * 0.72f)
                                val ovalH = ovalW * 1.34f

                                drawOval(
                                    color = guideColor,
                                    topLeft = Offset(cx - ovalW * 0.5f, eyeY - ovalH * 0.42f),
                                    size = androidx.compose.ui.geometry.Size(ovalW, ovalH),
                                    style = Stroke(width = if (isAlignedLive) 4.5f else 2.5f)
                                )
                                drawLine(
                                    color = guideColor.copy(alpha = 0.65f),
                                    start = Offset(cx - eyeDistPx * 0.85f, eyeY),
                                    end = Offset(cx + eyeDistPx * 0.85f, eyeY),
                                    strokeWidth = 2f
                                )
                                // Subtle pupil center ticks matching the exact baseplate eye centers
                                val tickH = 7f
                                drawLine(
                                    color = guideColor.copy(alpha = 0.85f),
                                    start = Offset(cx - eyeDistPx * 0.5f, eyeY - tickH),
                                    end = Offset(cx - eyeDistPx * 0.5f, eyeY + tickH),
                                    strokeWidth = 2.5f
                                )
                                drawLine(
                                    color = guideColor.copy(alpha = 0.85f),
                                    start = Offset(cx + eyeDistPx * 0.5f, eyeY - tickH),
                                    end = Offset(cx + eyeDistPx * 0.5f, eyeY + tickH),
                                    strokeWidth = 2.5f
                                )
                            }
                        }

                        // Tap-to-focus reticle
                        focusTapOffset?.let { pt ->
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                drawCircle(
                                    color = Color(0xFFFFD54F),
                                    radius = 34.dp.toPx(),
                                    center = pt,
                                    style = Stroke(width = 2.dp.toPx())
                                )
                                drawCircle(
                                    color = Color(0xFFFFD54F).copy(alpha = 0.85f),
                                    radius = 3.dp.toPx(),
                                    center = pt
                                )
                            }
                        }

                        // Subtle top-left HDR/Auto quality badge & top-right batch goal pill
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (activeExtensionLabel != null) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = Color.Black.copy(alpha = 0.45f)
                                ) {
                                    Text(
                                        text = activeExtensionLabel!!,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFFFD54F),
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            } else {
                                Spacer(Modifier.width(1.dp))
                            }

                            if (batchFiles.isNotEmpty() || (showGuide && isAlignedLive)) {
                                val reachedGoal = batchFiles.size >= recommendedCount
                                Surface(
                                    shape = CircleShape,
                                    color = when {
                                        reachedGoal -> EmeraldPrimaryDark.copy(alpha = 0.9f)
                                        isAlignedLive -> EmeraldPrimaryDark.copy(alpha = 0.82f)
                                        else -> Color.Black.copy(alpha = 0.52f)
                                    }
                                ) {
                                    Text(
                                        text = when {
                                            reachedGoal -> "${batchFiles.size} shots · Ready"
                                            batchFiles.isNotEmpty() -> "${batchFiles.size} / $recommendedCount"
                                            else -> "Aligned"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (reachedGoal || isAlignedLive) Color.Black else Color.White,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }

                        // Shutter blink animation
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showShutterFlash,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(Color.Black.copy(alpha = 0.72f))
                            )
                        }

                        // Exposure compensation slider (appears briefly on tap-to-focus)
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showExposureControls && exposureRange.first < exposureRange.last,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 52.dp, start = 28.dp, end = 28.dp)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.58f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Outlined.Brightness6,
                                        contentDescription = "Exposure",
                                        tint = Color(0xFFFFD54F),
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Slider(
                                        value = exposureIndex.toFloat(),
                                        onValueChange = { v ->
                                            val idx = v.roundToInt().coerceIn(exposureRange.first, exposureRange.last)
                                            exposureIndex = idx
                                            boundCamera?.cameraControl?.setExposureCompensationIndex(idx)
                                            focusHideJob?.cancel()
                                            focusHideJob = scope.launch {
                                                delay(3200L)
                                                focusTapOffset = null
                                                showExposureControls = false
                                            }
                                        },
                                        valueRange = exposureRange.first.toFloat()..exposureRange.last.toFloat(),
                                        modifier = Modifier.width(180.dp)
                                    )
                                }
                            }
                        }

                        // Native Android Zoom Lens Pills (bottom center of viewfinder)
                        if (zoomPresets.size > 1) {
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 12.dp),
                                shape = CircleShape,
                                color = Color.Black.copy(alpha = 0.48f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val closestIdx = zoomPresets.indices.minByOrNull {
                                        abs(zoomPresets[it] - currentZoomRatio)
                                    } ?: 0
                                    zoomPresets.forEachIndexed { idx, preset ->
                                        val isActive = idx == closestIdx
                                        val displayVal = if (isActive) currentZoomRatio else preset
                                        val label = formatZoomLabel(displayVal)
                                        Box(
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(if (isActive) Color.White.copy(alpha = 0.24f) else Color.Transparent)
                                                .clickable {
                                                    currentZoomRatio = preset
                                                    boundCamera?.cameraControl?.setZoomRatio(preset)
                                                }
                                                .padding(horizontal = 10.dp, vertical = 5.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = if (isActive) "${label}x" else label,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                                                color = if (isActive) Color(0xFFFFD54F) else Color.White
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Compact collapsible Camera & Overlay Options Sheet
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showToolsSheet,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(10.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = Color(0xFF141817).copy(alpha = 0.94f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    CameraOptionSwitchRow(
                                        icon = Icons.Outlined.Layers,
                                        label = "Baseplate ghost",
                                        checked = showGhost,
                                        onCheckedChange = {
                                            showGhost = it
                                            viewModel.setCameraGhostEnabled(it)
                                        }
                                    )
                                    if (showGhost && ghostBitmap != null) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "Opacity",
                                                color = Color.White.copy(alpha = 0.72f),
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.width(50.dp)
                                            )
                                            Slider(
                                                value = ghostOpacity,
                                                onValueChange = {
                                                    ghostOpacity = it
                                                    viewModel.setDefaultGhostOpacity(it)
                                                },
                                                valueRange = 0.1f..0.75f,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                    if (showGhost || showGuide) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "Size",
                                                color = Color.White.copy(alpha = 0.72f),
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.width(50.dp)
                                            )
                                            Slider(
                                                value = ghostScale,
                                                onValueChange = {
                                                    ghostScale = it
                                                    viewModel.setCameraGhostScale(it)
                                                },
                                                valueRange = 0.7f..1.4f,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                    CameraOptionSwitchRow(
                                        icon = Icons.Outlined.CenterFocusWeak,
                                        label = "Alignment guide",
                                        checked = showGuide,
                                        onCheckedChange = {
                                            showGuide = it
                                            viewModel.setCameraGuideEnabled(it)
                                        }
                                    )
                                    CameraOptionSwitchRow(
                                        icon = Icons.Outlined.Flip,
                                        label = "Save selfie as previewed",
                                        checked = mirrorFrontPhoto,
                                        onCheckedChange = {
                                            mirrorFrontPhoto = it
                                            viewModel.setCameraMirrorFrontPhoto(it)
                                        }
                                    )
                                    CameraOptionSwitchRow(
                                        icon = Icons.Outlined.AutoAwesome,
                                        label = "HDR / Auto quality",
                                        checked = preferHdr,
                                        onCheckedChange = {
                                            preferHdr = it
                                            viewModel.setCameraPreferHdr(it)
                                        }
                                    )
                                }
                            }
                        }

                        if (countdown > 0) {
                            Text(
                                text = "$countdown",
                                style = MaterialTheme.typography.headlineLarge,
                                color = Color.White,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        }

                        cameraError?.let { err ->
                            Surface(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(24.dp),
                                shape = RoundedCornerShape(14.dp),
                                color = Color.Black.copy(alpha = 0.85f)
                            ) {
                                Text(err, color = Color.White, modifier = Modifier.padding(16.dp))
                            }
                        }
                    }
                }

                // 3. Clean Native Android Bottom Shutter Deck (pure black, never covers viewfinder)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black)
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Compact batch strip + Pick Best action appears only after first shot
                    AnimatedVisibility(visible = batchFiles.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LazyRow(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                itemsIndexed(batchFiles) { idx, file ->
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(8.dp))
                                            .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(8.dp))
                                            .clickable {
                                                // Tap a thumbnail to remove an unwanted shot from the batch
                                                val removed = batchFiles.removeAt(idx)
                                                runCatching { removed.delete() }
                                            }
                                    ) {
                                        FileThumbnail(file = file, maxEdgePx = 128, modifier = Modifier.fillMaxSize())
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .size(16.dp)
                                                .background(Color.Black.copy(alpha = 0.65f), CircleShape),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                Icons.Outlined.Close,
                                                contentDescription = "Remove shot",
                                                tint = Color.White,
                                                modifier = Modifier.size(10.dp)
                                            )
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = { finishBatch() },
                                enabled = !isFinishingBatch,
                                shape = CircleShape,
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                            ) {
                                Icon(Icons.Outlined.Check, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (batchFiles.size == 1) "Use Photo" else "Pick Best (${batchFiles.size})",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    // Classic 3-slot Android Camera Shutter Row: [Last Shot / Quick Baseplate]  [Shutter]  [Flip Camera]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Left slot: Last shot circular thumbnail (tap to finish) or Ghost toggle when empty
                        Box(
                            modifier = Modifier.size(52.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val latestShot = batchFiles.lastOrNull()
                            if (latestShot != null) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(CircleShape)
                                        .border(2.dp, Color.White.copy(alpha = 0.8f), CircleShape)
                                        .clickable(enabled = !isFinishingBatch) { finishBatch() }
                                ) {
                                    FileThumbnail(file = latestShot, maxEdgePx = 128, modifier = Modifier.fillMaxSize())
                                    Surface(
                                        modifier = Modifier.align(Alignment.BottomEnd),
                                        shape = CircleShape,
                                        color = EmeraldPrimaryDark
                                    ) {
                                        Text(
                                            text = "${batchFiles.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.Black,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            } else {
                                Surface(
                                    onClick = {
                                        showGhost = !showGhost
                                        viewModel.setCameraGhostEnabled(showGhost)
                                    },
                                    shape = CircleShape,
                                    color = Color.White.copy(alpha = 0.14f),
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            Icons.Outlined.Layers,
                                            contentDescription = "Toggle baseplate ghost",
                                            tint = if (showGhost) EmeraldPrimaryDark else Color.White.copy(alpha = 0.65f),
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Center slot: Native Android Shutter Button (also triggered by Volume keys)
                        val innerScale by animateFloatAsState(
                            targetValue = if (isCapturing) 0.84f else 1f,
                            label = "shutterScale"
                        )
                        val ringColor = if (showGuide && isAlignedLive) EmeraldPrimaryDark else Color.White
                        Box(
                            modifier = Modifier
                                .size(76.dp)
                                .clip(CircleShape)
                                .border(4.dp, ringColor, CircleShape)
                                .padding(6.dp)
                                .scale(innerScale)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable(enabled = hasPermission && !isCapturing && !isFinishingBatch) {
                                    snapBatchShot()
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            if (isCapturing) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(26.dp),
                                    strokeWidth = 2.5.dp,
                                    color = Color.Black
                                )
                            }
                        }

                        // Right slot: Native Android Camera Flip Button
                        Surface(
                            onClick = {
                                useFrontCamera = !useFrontCamera
                                viewModel.setCameraUseFront(useFrontCamera)
                            },
                            shape = CircleShape,
                            color = Color.White.copy(alpha = 0.14f),
                            modifier = Modifier.size(48.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Outlined.Cameraswitch,
                                    contentDescription = "Switch camera",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (isFinishingBatch) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.72f)),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surface
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        CircularProgressIndicator()
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = if (batchFiles.size > 1) "Picking best match to baseplate…" else "Aligning photo to baseplate…",
                            style = MaterialTheme.typography.titleMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraOptionSwitchRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

internal fun computeGhostFaceSize(
    baseplateWidth: Int,
    baseplateHeight: Int,
    effectiveEyeDist: Float,
    userScaleMultiplier: Float = 1.0f
): Float {
    val minDim = minOf(baseplateWidth, baseplateHeight).coerceAtLeast(1).toFloat()
    val naturalFrac = (effectiveEyeDist / minDim).coerceIn(0.11f, 0.18f)
    return (naturalFrac * userScaleMultiplier).coerceIn(0.09f, 0.28f)
}

private fun renderGhostOverlayBitmap(
    src: Bitmap,
    alignment: FaceAlignment,
    faceSize: Float,
    eyeVerticalAnchor: Float,
    outWidth: Int,
    outHeight: Int
): Bitmap {
    val out = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
    val canvas = AndroidCanvas(out)
    val params = ProcrustesAligner.computeRenderTransform(
        alignment = alignment,
        outputWidth = outWidth,
        outputHeight = outHeight,
        faceSizeFraction = faceSize,
        eyeVerticalAnchor = eyeVerticalAnchor,
        srcWidth = src.width,
        srcHeight = src.height,
        autoFillFrame = false
    )
    val matrix = AndroidMatrix().apply {
        postTranslate(-params.pivotSrcX, -params.pivotSrcY)
        postRotate(params.rotationDeg)
        postScale(params.scale, params.scale)
        postTranslate(params.targetX, params.targetY)
    }
    val paint = AndroidPaint(AndroidPaint.FILTER_BITMAP_FLAG or AndroidPaint.ANTI_ALIAS_FLAG)
    canvas.drawBitmap(src, matrix, paint)
    return out
}

internal fun formatZoomLabel(ratio: Float): String {
    val rounded = (ratio * 10f).roundToInt() / 10f
    return if (abs(rounded - rounded.roundToInt()) < 0.05f) {
        "${rounded.roundToInt()}"
    } else {
        "%.1f".format(rounded)
    }
}
