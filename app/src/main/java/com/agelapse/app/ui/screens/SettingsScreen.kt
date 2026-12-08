package com.agelapse.app.ui.screens

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Star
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.agelapse.app.alignment.BatchAdvisor
import com.agelapse.app.model.ThemeMode
import com.agelapse.app.ui.AgelapseViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: AgelapseViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val activeProject by viewModel.activeProject.collectAsState()

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.updateReminder(true, settings.reminderHour, settings.reminderMinute)
        }
    }

    val importBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importProjectBackup(uri)
        }
    }

    val baseplatePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val p = activeProject
        if (p != null && uri != null) {
            viewModel.importStandaloneBaseplate(p.id, uri)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { viewModel.navigateBack() }) {
                Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
            }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Baseplate & Batch Recommendations
            SettingsCard(title = "Baseplate & Photo Batches") {
                activeProject?.let { proj ->
                    val bpStatus = when {
                        proj.standaloneBaseplate != null -> "Standalone reference baseplate active"
                        proj.activeBaseplate != null -> "Using timeline photo as baseplate (tap any photo to change)"
                        else -> "Add a photo to establish your baseplate"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Star, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(10.dp))
                        Text(bpStatus, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                baseplatePickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Import Baseplate")
                        }
                        if (proj.standaloneBaseplate != null) {
                            OutlinedButton(
                                onClick = { viewModel.clearStandaloneBaseplate(proj.id) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Use Timeline")
                            }
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                }

                // Recommended Batch Size track record
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Outlined.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = BatchAdvisor.summaryLabel(settings.batchWinHistory),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Updates automatically from which shot wins each batch",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (settings.batchWinHistory.isNotEmpty()) {
                    TextButton(onClick = { viewModel.resetBatchTrackRecord() }) {
                        Icon(Icons.Outlined.RestartAlt, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reset track record")
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Smart per-day import batching toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Smart daily import batching", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Splits multi-day imports by date and keeps the best match to your baseplate per day",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.smartDailyImportBatching,
                        onCheckedChange = { viewModel.setSmartDailyImportBatching(it) }
                    )
                }

                if (settings.smartDailyImportBatching) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Day cutoff (keeps after-midnight selfies on previous day)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf(0, 2, 3, 4, 5, 6).forEach { hour ->
                            val label = if (hour == 0) "12 AM" else "$hour AM"
                            FilterChip(
                                selected = settings.dayStartHour == hour,
                                onClick = { viewModel.setDayStartHour(hour) },
                                label = { Text(label) }
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Ignorable Photo Preview Mode toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Photo preview mode", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Compare newly added photos against your baseplate right away (always skippable)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.previewAddedPhotos,
                        onCheckedChange = { viewModel.setPreviewAddedPhotos(it) }
                    )
                }
            }

            // Camera & Shoot Batch
            SettingsCard(title = "Camera & Shoot Batch") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Use phone's camera app", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Shoot Batch opens your normal Android camera app and picks the best shot when you return",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.useNativeCameraByDefault,
                        onCheckedChange = { viewModel.setUseNativeCameraByDefault(it) }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Delete rejected batch shots", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Prompts Android to delete the dud shots from your camera roll right after Shoot Batch picks the best one",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.offerTrashRejectedShots,
                        onCheckedChange = { viewModel.setOfferTrashRejectedShots(it) }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Baseplate ghost overlay", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Shows a faint overlay of your baseplate while shooting a batch",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.showCameraGhost,
                        onCheckedChange = { viewModel.setCameraGhostEnabled(it) }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Oval & eye-line guide", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Shows the face framing reticle that lights up when lined up",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.showCameraGuide,
                        onCheckedChange = { viewModel.setCameraGuideEnabled(it) }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("HDR / Auto quality", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Uses your device's native HDR and multi-frame camera pipeline when supported",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.cameraPreferHdr,
                        onCheckedChange = { viewModel.setCameraPreferHdr(it) }
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Save selfie as previewed", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Mirrors front-camera captures to match the viewfinder",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = settings.cameraMirrorFrontPhoto,
                        onCheckedChange = { viewModel.setCameraMirrorFrontPhoto(it) }
                    )
                }
            }

            // Appearance
            SettingsCard(title = "Appearance") {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    ThemeMode.entries.forEachIndexed { idx, mode ->
                        SegmentedButton(
                            selected = settings.themeMode == mode,
                            onClick = { viewModel.setThemeMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(idx, ThemeMode.entries.size),
                            label = { Text(mode.label) }
                        )
                    }
                }
            }

            // Daily Reminder
            SettingsCard(title = "Daily Reminder") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.NotificationsActive,
                        null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Selfie reminder", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (settings.reminderEnabled) "Daily at %02d:%02d".format(settings.reminderHour, settings.reminderMinute)
                            else "Off",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = settings.reminderEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                viewModel.updateReminder(enabled, settings.reminderHour, settings.reminderMinute)
                            }
                        }
                    )
                }
                if (settings.reminderEnabled) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        onClick = {
                            TimePickerDialog(
                                context,
                                { _, h, m -> viewModel.updateReminder(true, h, m) },
                                settings.reminderHour,
                                settings.reminderMinute,
                                false
                            ).show()
                        }
                    ) {
                        Icon(Icons.Outlined.Schedule, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Change reminder time")
                    }
                }
            }

            // Project Transfer & Backup
            SettingsCard(title = "Project Backup & Transfer") {
                Text(
                    "Export a project archive to transfer photos, baseplate, and alignments to another Android phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    activeProject?.let { proj ->
                        OutlinedButton(
                            onClick = {
                                viewModel.exportProjectBackup(proj.id) { file ->
                                    val uri = FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        file
                                    )
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "application/zip"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(share, "Export Project Backup"))
                                }
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Outlined.FolderZip, null, Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Export .zip")
                        }
                    }
                    OutlinedButton(
                        onClick = { importBackupLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.FileOpen, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import .zip")
                    }
                }
            }

            // Privacy & Alignment Engine
            SettingsCard(title = "Privacy & Alignment") {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(
                        Icons.Outlined.Lock,
                        null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        "100% on-device processing. Zero ads, zero watermarks, zero uploads. Uses two-stage face detection and 468-point 3D mesh Procrustes alignment with yaw stabilization.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}
