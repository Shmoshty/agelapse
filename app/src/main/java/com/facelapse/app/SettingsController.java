package com.facelapse.app;

import android.app.AlertDialog;
import android.app.TimePickerDialog;
import android.content.Context;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.text.format.DateFormat;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/** Manages Baseplate selection, Project day start, Gallery export preference, and Project backup/restore. */
final class SettingsController {
    private final MainActivity host;
    private final ProjectSession.BaseplateState state;

    SettingsController(MainActivity host, ProjectSession.BaseplateState state) {
        this.host = host;
        this.state = state;
    }

    void returnFromBaseplate() {
        String target = state.returnScreen;
        if ("timeline".equals(target)) host.showTimeline();
        else if ("editor".equals(target)) host.showEditor();
        else host.showSettings();
    }

    void clearBaseplate() {
        File staging = state.stage;
        state.stage = null;
        state.previewFrame = null;
        state.overridePose = null;
        state.previewCandidate = null;
        if (staging != null) host.session().releaseStage(staging);
    }

    boolean hasActiveBaseplatePreview() {
        return state.previewFrame != null || state.previewCandidate != null;
    }

    void resumeBaseplatePreview() {
        if (hasActiveBaseplatePreview()) {
            previewBaseplate(state.previewFrame, state.overridePose, state.previewCandidate, state.returnScreen);
        } else {
            host.showSettings();
        }
    }

    void show(LinearLayout root) {
        clearBaseplate();
        UiKit.bar(host, root, "Settings", host::showTimeline, null, null, null);
        LinearLayout settings = UiKit.card(host);
        settings.addView(UiKit.text(host, "Baseplate", 22, UiKit.INK));
        UiKit.paddedText(host, settings, "Sets the framing for the project and guides new batches.");

        ProjectStore.Snapshot snapshot = host.snapshot();
        if (snapshot.reference() != null) {
            ImageView thumbnail = UiKit.imagePanel(host);
            thumbnail.setContentDescription("Current baseplate");
            settings.addView(thumbnail, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 130)));
            int generation = host.pageGeneration();
            host.session().loadPreviewAsync(snapshot, snapshot.reference(),
                    () -> !host.isDestroyed() && host.pageGeneration() == generation,
                    bundle -> {
                        if (bundle != null) thumbnail.setImageBitmap(bundle.preview());
                    });
        }
        if (!snapshot.frames().isEmpty()) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52));
            params.topMargin = UiKit.dp(host, 8);
            settings.addView(UiKit.button(host, "Use selected timeline photo", false, () -> {
                var current = snapshot.frames();
                ProjectStore.Frame frame = current.get(Math.min(host.selectedIndex(), current.size() - 1));
                host.openFrameBaseplate(frame, "settings");
            }), params);
        }
        LinearLayout.LayoutParams importParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52));
        importParams.topMargin = UiKit.dp(host, 8);
        settings.addView(UiKit.button(host, "Import baseplate", true, host::launchBaseplatePicker), importParams);
        if (snapshot.framed()) {
            LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52));
            resetParams.topMargin = UiKit.dp(host, 8);
            ProjectStore targetStore = host.store();
            settings.addView(UiKit.button(host, "Reset to default framing", false, () ->
                    host.updateProject("Restoring default framing", targetStore::clearBaseplateFraming, live -> {
                        live.session().evictPreviews();
                        live.session().warmMissingPreviewsAsync(live.snapshot(), live.selectedIndex());
                        live.showSettings();
                    })), resetParams);
        }

        UiKit.paddedText(host, settings, "Project day");
        LocalTime start = LocalTime.of(snapshot.dayStart() / 60, snapshot.dayStart() % 60);
        String startLabel = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(start);
        settings.addView(UiKit.button(host, "Day starts at " + startLabel, false, this::pickDayStart),
                new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52)));
        UiKit.paddedText(host, settings, "Applies to new imports and camera batches. Use Move to date for a saved photo.");

        UiKit.paddedText(host, settings, "Camera gallery copy");
        Button galleryToggle = UiKit.button(host, galleryToggleLabel(), false, () -> {});
        galleryToggle.setOnClickListener(v -> {
            host.setCopyCapturesToGallery(!host.copyCapturesToGallery());
            galleryToggle.setText(galleryToggleLabel());
        });
        settings.addView(galleryToggle, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52)));
        UiKit.paddedText(host, settings, "Copies each saved camera shot to Pictures/Facelapse.");

        UiKit.paddedText(host, settings, "Project backup");
        TextView backupInfo = UiKit.text(host,
                "Export all original photos, dates, face choices, and settings to a local ZIP archive.",
                15, UiKit.MUTED);
        backupInfo.setPadding(0, UiKit.dp(host, 4), 0, UiKit.dp(host, 4));
        settings.addView(backupInfo);
        if (!snapshot.frames().isEmpty() || snapshot.reference() != null) {
            int generation = host.pageGeneration();
            host.session().decodePool().execute(() -> {
                long bytes = host.store().projectSizeBytes();
                String sizeText = host.getString(R.string.backup_project_size, ProjectBackup.formatSize(bytes));
                host.runOnUiThread(() -> {
                    if (!host.isDestroyed() && host.pageGeneration() == generation) {
                        backupInfo.setText(sizeText);
                    }
                });
            });
            LinearLayout.LayoutParams backupParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52));
            backupParams.topMargin = UiKit.dp(host, 6);
            settings.addView(UiKit.button(host, "Back up project (ZIP)", false,
                    () -> host.launchBackupExport("Facelapse-backup-" + LocalDate.now() + ".zip")), backupParams);
        }
        LinearLayout.LayoutParams restoreParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 52));
        restoreParams.topMargin = UiKit.dp(host, 8);
        settings.addView(UiKit.button(host, "Restore from backup", false, this::confirmRestore), restoreParams);

        List<File> quarantined = snapshot.quarantinedOriginals();
        if (!quarantined.isEmpty()) {
            UiKit.paddedText(host, settings, "Recovered originals");
            UiKit.paddedText(host, settings, quarantined.size()
                    + (quarantined.size() == 1 ? " photo was preserved during recovery."
                    : " photos were preserved during recovery."));
            LinearLayout qActions = UiKit.line(host);
            UiKit.addAction(host, qActions, "Re-import", () -> host.importController().scanLocalFiles(quarantined));
            UiKit.addAction(host, qActions, "Discard", () -> new AlertDialog.Builder(host)
                    .setTitle("Discard recovered photos?")
                    .setMessage("Permanently remove the " + quarantined.size() + " preserved original(s) from recovery storage?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Discard", (d, w) -> {
                        ProjectStore targetStore = host.store();
                        host.updateProject("Clearing recovered photos",
                                targetStore::discardQuarantinedOriginals, MainActivity::showSettings);
                    }).show());
            settings.addView(qActions);
        }

        ScrollView scroll = new ScrollView(host);
        scroll.addView(settings);
        root.addView(scroll);
    }

    private String galleryToggleLabel() {
        return host.copyCapturesToGallery()
                ? "Copy captured photos to gallery · On"
                : "Copy captured photos to gallery · Off";
    }

    private void pickDayStart() {
        int minutes = host.snapshot().dayStart();
        ProjectStore targetStore = host.store();
        new TimePickerDialog(host, (view, hour, minute) ->
                host.updateProject("Saving day start", () -> targetStore.setDayStart(hour * 60 + minute),
                        MainActivity::showSettings), minutes / 60, minutes % 60,
                DateFormat.is24HourFormat(host)).show();
    }

    private void confirmRestore() {
        if (host.snapshot() == null || host.snapshot().frames().isEmpty()) {
            host.launchBackupRestore();
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle("Restore from backup?")
                .setMessage("Restoring a backup replaces the current timeline in Facelapse with the backed-up photos and settings.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose backup", (d, w) -> host.launchBackupRestore())
                .show();
    }

    void exportBackupTo(Uri destination) {
        if (destination == null) return;
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        ProjectStore targetStore = host.store();
        TimelinePresentation presentation = host.presentation();
        int total = host.snapshot().frames().size();
        host.runForegroundCancellable("Backing up project", "Writing ZIP archive…", cancelled -> {
            boolean ok = false;
            try (OutputStream out = appContext.getContentResolver().openOutputStream(destination, "wt")) {
                if (out == null) throw new IOException("Couldn’t open the selected backup location.");
                ProjectBackup.exportBackup(targetStore, presentation, out,
                        count -> session.updateProgress("Backed up " + count + " of " + Math.max(count, total) + " photos…"),
                        cancelled);
                ok = true;
            } finally {
                if (!ok) {
                    try {
                        DocumentsContract.deleteDocument(appContext.getContentResolver(), destination);
                    } catch (Exception ignored) {}
                }
            }
            return total;
        }, (live, count) -> {
            live.setNotice("Project backup saved");
            live.showSettings();
            live.message("Saved a backup ZIP with " + count + (count == 1 ? " photo" : " photos") + " and project settings.");
        }, (live, error) -> {
            live.showSettings();
            if (!(error instanceof CancellationException)) live.showError(error);
        });
    }

    void restoreBackupFrom(Uri source) {
        if (source == null) return;
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        ProjectStore existingStore = host.store();
        boolean recoveryMode = host.snapshot() == null;
        host.runForegroundCancellable("Restoring backup", "Validating and extracting backup…", cancelled -> {
            ProjectStore targetStore = existingStore != null
                    ? existingStore : session.createUnpublishedRecoveryStore();
            File stage = targetStore.newRestoreStageDir();
            session.registerStage(stage);
            try (InputStream in = appContext.getContentResolver().openInputStream(source)) {
                if (in == null) throw new IOException("Couldn’t open the backup file.");
                ProjectBackup.RestoreResult restored = ProjectBackup.restoreBackup(in, stage, targetStore,
                        128L * 1024 * 1024,
                        () -> allocatableBytes(appContext, stage),
                        session::updateProgress,
                        count -> {}, cancelled);
                if (existingStore == null) {
                    session.adoptRecoveredStore(targetStore, restored.snapshot());
                } else {
                    session.publishSnapshot(restored.snapshot());
                }
                return restored;
            } finally {
                session.releaseStage(stage);
            }
        }, MainActivity::onBackupRestored, (live, error) -> {
            if (recoveryMode) live.showTimeline();
            else live.showSettings();
            if (!(error instanceof CancellationException)) live.showError(error);
        });
    }

    private static long allocatableBytes(Context appContext, File path) {
        try {
            android.os.storage.StorageManager sm = appContext.getSystemService(android.os.storage.StorageManager.class);
            if (sm != null) return sm.getAllocatableBytes(sm.getUuidForPath(path));
        } catch (IOException | RuntimeException ignored) {}
        return ProjectBackup.usableSpace(path);
    }

    void loadBaseplate(Uri uri) {
        clearBaseplate();
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        state.stage = new File(appContext.getCacheDir(), "baseplate-" + UUID.randomUUID());
        File stage = state.stage;
        session.registerStage(stage);
        int dayStart = host.snapshot().dayStart();
        host.runCancellable("Opening baseplate", "Checking the photo…", cancelled -> {
            var scan = ProjectStore.scan(appContext, List.of(uri), stage, dayStart,
                    count -> {}, cancelled);
            if (scan.ready().isEmpty()) throw new IOException("Couldn’t read the baseplate photo.");
            return scan.ready().get(0);
        }, (live, candidate) -> live.settingsController().previewBaseplate(null, candidate, "settings"),
                (live, error) -> {
                    live.settingsController().clearBaseplate();
                    live.showSettings();
                    if (!(error instanceof CancellationException)) live.showError(error);
                });
    }

    void previewBaseplate(ProjectStore.Frame frame, ProjectStore.Candidate candidate, String returnScreen) {
        previewBaseplate(frame, null, candidate, returnScreen);
    }

    void previewBaseplate(ProjectStore.Frame frame, PhotoEngine.Pose overridePose,
                          ProjectStore.Candidate candidate, String returnScreen) {
        state.previewFrame = frame;
        state.overridePose = overridePose;
        state.previewCandidate = candidate;
        state.returnScreen = returnScreen != null ? returnScreen : "settings";
        PhotoEngine.Pose pose = frame == null
                ? candidate.pose()
                : (overridePose != null ? overridePose : frame.pose());
        ProjectStore.Snapshot snapshot = host.snapshot();
        File source = frame == null ? candidate.file() : snapshot.originalFile(frame);
        LinearLayout root = host.openPage("baseplate");
        UiKit.bar(host, root, "Preview baseplate", this::returnFromBaseplate, null, null, null);
        if (pose != null) {
            String qualityCue = PhotoEngine.score(null, pose, null, pose).cue();
            if (qualityCue != null) {
                TextView warn = UiKit.text(host, "Note: " + qualityCue + " Choosing a sharp, eyes-open frontal shot works best as a baseplate.",
                        13, UiKit.ACCENT);
                warn.setPadding(0, 0, 0, UiKit.dp(host, 8));
                root.addView(warn);
            }
        }
        LinearLayout samples = UiKit.line(host);
        addAlignmentSample(samples, "Baseplate", source, pose, pose);
        if (pose == null && candidate != null) {
            root.addView(samples, new LinearLayout.LayoutParams(-1, 0, 1));
            offerBaseplateFace(root, candidate);
            return;
        }
        List<ProjectStore.Frame> available = snapshot.frames();
        if (!available.isEmpty()) {
            ProjectStore.Frame first = available.get(0);
            addAlignmentSample(samples, "First frame", snapshot.originalFile(first), first.pose(), pose);
            if (available.size() > 1) {
                ProjectStore.Frame latest = available.get(available.size() - 1);
                addAlignmentSample(samples, "Last frame", snapshot.originalFile(latest), latest.pose(), pose);
            }
        }
        root.addView(samples, new LinearLayout.LayoutParams(-1, 0, 1));
        ProjectSession session = host.session();
        ProjectStore targetStore = host.store();
        int totalFrames = available.size();
        String activeReturn = state.returnScreen;
        UiKit.addButton(host, root, "Apply baseplate", true, () -> host.runCancellable(
                "Applying baseplate", "Aligning the timeline…", cancelled -> {
                    Consumer<Integer> progress = count ->
                            session.updateProgress("Aligned " + count + " of " + totalFrames + " photos…");
                    if (frame == null) targetStore.setReference(candidate, progress, cancelled);
                    else if (overridePose != null) targetStore.setReferenceWithPose(frame, overridePose, progress, cancelled);
                    else targetStore.setReference(frame, progress, cancelled);
                    ProjectStore.Snapshot updated = targetStore.snapshot();
                    session.publishSnapshot(updated);
                    return updated;
                }, (live, updated) -> {
                    live.settingsController().clearBaseplate();
                    live.onBaseplateApplied(updated);
                }, (live, error) -> {
                    live.settingsController().previewBaseplate(frame, overridePose, candidate, activeReturn);
                    if (!(error instanceof CancellationException)) live.showError(error);
                }), 12);
        if (candidate != null) offerBaseplateFace(root, candidate);
    }

    private void offerBaseplateFace(LinearLayout root, ProjectStore.Candidate candidate) {
        String activeReturn = state.returnScreen;
        UiKit.addButton(host, root, candidate.pose() == null ? "Choose face" : "Change face",
                candidate.pose() == null,
                () -> host.chooseFace(candidate.file(), null, true,
                        live -> live.settingsController().previewBaseplate(null, candidate, activeReturn),
                        (live, selectedPose) -> live.settingsController().previewBaseplate(null,
                                candidate.withPose(selectedPose), activeReturn)), 8);
    }

    private void addAlignmentSample(LinearLayout row, String label, File file, PhotoEngine.Pose photo,
                                    PhotoEngine.Pose target) {
        LinearLayout cell = UiKit.column(host);
        cell.setPadding(UiKit.dp(host, 3), 0, UiKit.dp(host, 3), 0);
        cell.addView(UiKit.text(host, label, 13, UiKit.MUTED));
        ImageView preview = UiKit.imagePanel(host);
        preview.setContentDescription(label);
        cell.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        row.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        host.showRendered(preview, file, photo, target);
    }
}
