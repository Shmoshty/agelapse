package com.agelapse.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.agelapse.app.model.ThemeMode
import com.agelapse.app.ui.AppRoute
import com.agelapse.app.ui.AgelapseViewModel
import com.agelapse.app.ui.ToastMessage
import com.agelapse.app.ui.UpdateActionEvent
import com.agelapse.app.update.AppUpdater
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import com.agelapse.app.ui.screens.CompareFramesScreen
import com.agelapse.app.ui.screens.CreatedVideosScreen
import com.agelapse.app.ui.screens.GuidedCameraScreen
import com.agelapse.app.ui.screens.PhotoInspectorScreen
import com.agelapse.app.ui.screens.PhotoPreviewScreen
import com.agelapse.app.ui.screens.ProjectHomeScreen
import com.agelapse.app.ui.screens.SettingsScreen
import com.agelapse.app.ui.screens.TimelapseStudioScreen
import com.agelapse.app.ui.screens.VideoPlayerScreen
import com.agelapse.app.ui.theme.AgelapseTheme

class MainActivity : ComponentActivity() {

    private val viewModel: AgelapseViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        handleIncomingShareIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()
            val isDark = when (settings.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            LaunchedEffect(isDark) {
                if (isDark) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    )
                }
            }
            AgelapseTheme(themeMode = settings.themeMode) {
                AgelapseRoot(viewModel = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.onAppResumed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (viewModel.currentRoute.value is AppRoute.GuidedCamera &&
            (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
        ) {
            if (event?.repeatCount == 0) {
                viewModel.triggerHardwareShutter()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun handleIncomingShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (uri != null) uris.add(uri)
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) uris.addAll(list)
            }
        }
        if (uris.isNotEmpty()) {
            val targetId = viewModel.activeProject.value?.id
                ?: viewModel.projects.value.firstOrNull()?.id
            if (targetId != null) {
                viewModel.importUris(targetId, uris)
            }
        }
    }
}

@Composable
private fun AgelapseRoot(viewModel: AgelapseViewModel) {
    val context = LocalContext.current
    val route by viewModel.currentRoute.collectAsState()
    val activeToast by viewModel.activeToast.collectAsState()
    val pendingDeleteDuds by viewModel.pendingDeleteDuds.collectAsState()

    val deleteDudsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val current = viewModel.pendingDeleteDuds.value ?: return@rememberLauncherForActivityResult
        viewModel.onDeleteDudsActivityResult(
            requestId = current.id,
            approved = result.resultCode == Activity.RESULT_OK,
            fromAutoPrompt = true
        )
    }

    val installPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.onInstallPermissionSettingsReturned()
    }

    LaunchedEffect(viewModel) {
        viewModel.updateEvents.collect { event ->
            when (event) {
                is UpdateActionEvent.LaunchInstaller -> {
                    runCatching {
                        context.startActivity(AppUpdater.createInstallApkIntent(context, event.apkFile))
                    }.onFailure { err ->
                        viewModel.onUpdateInstallLaunchFailed(
                            "Could not open Android installer: ${err.message ?: "error"}"
                        )
                    }
                }
                UpdateActionEvent.RequestInstallPermission -> {
                    runCatching {
                        installPermissionLauncher.launch(AppUpdater.createUnknownSourcesSettingsIntent(context))
                    }.onFailure {
                        viewModel.onUpdateInstallLaunchFailed(
                            "Open Settings to allow Agelapse to install updates"
                        )
                    }
                }
            }
        }
    }

    // Automatically invoke Android's native 1-tap delete dialog right after a Shoot Batch or import finishes!
    LaunchedEffect(pendingDeleteDuds?.id) {
        val req = pendingDeleteDuds ?: return@LaunchedEffect
        if (req.autoPrompted || req.uris.isEmpty()) return@LaunchedEffect
        viewModel.markDeleteDudsPrompted(req.id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val pi = MediaStore.createDeleteRequest(context.contentResolver, req.uris)
                deleteDudsLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            }.onFailure { err ->
                viewModel.finishDeleteDuds(
                    deletedCount = 0,
                    errorMessage = "Could not delete rejected shots: ${err.message ?: "permission required"}"
                )
            }
        }
    }

    BackHandler(enabled = route != AppRoute.Home) {
        viewModel.navigateBack()
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when (val r = route) {
                is AppRoute.Home -> ProjectHomeScreen(viewModel = viewModel)
                is AppRoute.PhotoInspector -> PhotoInspectorScreen(
                    viewModel = viewModel,
                    projectId = r.projectId,
                    initialPhotoId = r.photoId
                )
                is AppRoute.PhotoPreview -> PhotoPreviewScreen(
                    viewModel = viewModel,
                    projectId = r.projectId,
                    photoIds = r.photoIds
                )
                is AppRoute.CompareFrames -> CompareFramesScreen(
                    viewModel = viewModel,
                    projectId = r.projectId,
                    initialLeftPhotoId = r.initialLeftPhotoId,
                    initialRightPhotoId = r.initialRightPhotoId
                )
                is AppRoute.TimelapseStudio -> TimelapseStudioScreen(
                    viewModel = viewModel,
                    projectId = r.projectId
                )
                is AppRoute.GuidedCamera -> GuidedCameraScreen(
                    viewModel = viewModel,
                    projectId = r.projectId
                )
                is AppRoute.VideoPlayer -> VideoPlayerScreen(
                    viewModel = viewModel,
                    videoId = r.videoId
                )
                is AppRoute.CreatedVideos -> CreatedVideosScreen(viewModel = viewModel)
                is AppRoute.Settings -> SettingsScreen(viewModel = viewModel)
            }

            FloatingDismissibleToast(
                toast = activeToast,
                onDismiss = { viewModel.dismissToast() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 58.dp, start = 16.dp, end = 16.dp)
            )
        }
    }
}

@Composable
private fun FloatingDismissibleToast(
    toast: ToastMessage?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var displayed by remember { mutableStateOf<ToastMessage?>(null) }
    if (toast != null) {
        displayed = toast
    }

    LaunchedEffect(toast?.id) {
        val current = toast ?: return@LaunchedEffect
        delay(current.durationMs)
        onDismiss()
    }

    var dragX by remember(toast?.id) { mutableFloatStateOf(0f) }
    var dragY by remember(toast?.id) { mutableFloatStateOf(0f) }

    AnimatedVisibility(
        visible = toast != null,
        enter = fadeIn() + slideInVertically { -it / 2 },
        exit = fadeOut() + slideOutVertically { -it / 2 },
        modifier = modifier
    ) {
        val current = displayed ?: return@AnimatedVisibility
        val fadeProgress = (1f - (abs(dragX) / 220f).coerceIn(0f, 0.7f) - ((-dragY) / 110f).coerceIn(0f, 0.7f))
            .coerceIn(0.25f, 1f)

        Surface(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .offset { IntOffset(dragX.roundToInt(), dragY.roundToInt()) }
                .graphicsLayer { alpha = fadeProgress }
                .pointerInput(current.id) {
                    detectDragGestures(
                        onDragEnd = {
                            if (abs(dragX) > 95f || dragY < -44f) {
                                onDismiss()
                            } else {
                                dragX = 0f
                                dragY = 0f
                            }
                        },
                        onDragCancel = {
                            dragX = 0f
                            dragY = 0f
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            dragX += dragAmount.x
                            dragY = (dragY + dragAmount.y).coerceAtMost(14f)
                            if (abs(dragX) > 150f || dragY < -72f) {
                                onDismiss()
                            }
                        }
                    )
                },
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Row(
                modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = current.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (current.actionLabel != null && current.onAction != null) {
                    TextButton(
                        onClick = { current.onAction.invoke() },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = current.actionLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Dismiss notification",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
