package com.facelapse.app;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
import androidx.camera.core.UseCaseGroup;
import androidx.camera.core.ViewPort;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Manages the camera capture workflow: guided viewfinder, batch drafting, ranking, close-winner
 * choices, alignment review, duplicate-date conflict protection, saving, and optional gallery copy.
 */
final class CameraBatchController {
    private static final String BATCH_SHOT_HISTORY = "batchShotHistory";

    private record BatchSave(ProjectStore.Snapshot snapshot, boolean galleryRequested, boolean gallerySaved) {}

    private final MainActivity host;
    private final ProjectSession.BatchState state;
    private final Handler main = new Handler(Looper.getMainLooper());

    private boolean shooting;
    private ProcessCameraProvider cameraProvider;
    private ImageCapture camera;
    private ImageButton shutter;
    private Button finish;
    private Button switchLensButton;
    private TextView photoCount;
    private ImageView batchThumb;
    private View shutterFlash;

    CameraBatchController(MainActivity host, ProjectSession.BatchState state) {
        this.host = host;
        this.state = state;
    }

    void startBatch() {
        clearBatch();
        host.setNotice(null);
        state.day = host.today();
        if (host.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            host.requestCameraPermission();
        } else {
            showCamera(null);
        }
    }

    void onCameraPermissionResult(boolean allowed) {
        if (allowed) {
            showCamera(null);
            return;
        }
        if (!host.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            new AlertDialog.Builder(host)
                    .setTitle("Camera access is off")
                    .setMessage("Allow camera access in Settings to shoot daily batches. You can still import photos anytime.")
                    .setNegativeButton("Not now", null)
                    .setPositiveButton("Open Settings", (d, w) -> {
                        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", host.getPackageName(), null));
                        host.startActivity(intent);
                    }).show();
        } else {
            host.message("Allow camera access to take a batch. You can still import photos.");
        }
    }

    void unbindCamera() {
        if (cameraProvider != null) {
            cameraProvider.unbindAll();
            camera = null;
        }
    }

    void showCamera(String cue) {
        state.lastCue = cue;
        if (state.day == null) state.day = host.today();
        LinearLayout root = host.openPage("camera");
        String cameraTitle = state.day.equals(host.today())
                ? "Today’s batch" : "Batch · " + UiKit.dayLabel(state.day);
        UiKit.bar(host, root, cameraTitle, this::leaveCamera, null, null, null);

        FrameLayout stage = new FrameLayout(host);
        // Keep the viewfinder 3:4 in both portrait and landscape so eye targets and captured ViewPort crop agree 1:1.
        CameraGuideView.AspectFrameLayout viewfinder = new CameraGuideView.AspectFrameLayout(host, 3f / 4f);
        viewfinder.setBackground(UiKit.background(host, UiKit.PANEL, 24, UiKit.BORDER));
        viewfinder.setClipToOutline(true);

        PreviewView preview = new PreviewView(host);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        viewfinder.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        CameraGuideView guide = new CameraGuideView(host, host.snapshot().alignment());
        viewfinder.addView(guide, new FrameLayout.LayoutParams(-1, -1));

        shutterFlash = new View(host);
        shutterFlash.setBackgroundColor(Color.WHITE);
        shutterFlash.setAlpha(0f);
        shutterFlash.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        viewfinder.addView(shutterFlash, new FrameLayout.LayoutParams(-1, -1));

        if (host.snapshot().reference() != null) {
            int generation = host.pageGeneration();
            host.session().loadPreviewAsync(host.snapshot(), host.snapshot().reference(),
                    () -> !host.isDestroyed() && host.pageGeneration() == generation,
                    bundle -> {
                        if (bundle != null) guide.setReferenceBitmap(bundle.preview());
                    });
            Button overlay = UiKit.button(host, host.getString(R.string.hide_reference), false, () -> {});
            overlay.setOnClickListener(view -> {
                guide.setShowReference(!guide.isShowingReference());
                overlay.setText(host.getString(guide.isShowingReference()
                        ? R.string.hide_reference : R.string.show_reference));
            });
            FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(-2, UiKit.dp(host, 40),
                    Gravity.TOP | Gravity.END);
            overlayParams.setMargins(0, UiKit.dp(host, 12), UiKit.dp(host, 12), 0);
            viewfinder.addView(overlay, overlayParams);
        }
        switchLensButton = UiKit.button(host, state.useBackCamera ? "Front" : "Back", false, () -> {
            if (shooting) return;
            state.useBackCamera = !state.useBackCamera;
            switchLensButton.setText(state.useBackCamera ? "Front" : "Back");
            bindCamera(preview, guide);
        });
        switchLensButton.setContentDescription("Switch camera");
        switchLensButton.setVisibility(View.GONE);
        FrameLayout.LayoutParams lensParams = new FrameLayout.LayoutParams(-2, UiKit.dp(host, 40),
                Gravity.TOP | Gravity.START);
        lensParams.setMargins(UiKit.dp(host, 12), UiKit.dp(host, 12), 0, 0);
        viewfinder.addView(switchLensButton, lensParams);

        stage.addView(viewfinder, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        TextView hint = UiKit.text(host,
                cue == null ? "Match your eyes to the guide and look straight ahead." : cue,
                15, cue == null ? UiKit.MUTED : UiKit.ACCENT);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, UiKit.dp(host, 10), 0, 0);

        LinearLayout controls = UiKit.line(host);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        batchThumb = new ImageView(host);
        batchThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        batchThumb.setBackground(UiKit.background(host, UiKit.PANEL, 12, UiKit.BORDER));
        batchThumb.setClipToOutline(true);
        batchThumb.setContentDescription("Review shots");
        batchThumb.setOnClickListener(view -> chooseBatchWinner(true));
        updateBatchThumb();
        controls.addView(batchThumb, new LinearLayout.LayoutParams(UiKit.dp(host, 52), UiKit.dp(host, 52)));

        LinearLayout captureColumn = UiKit.column(host);
        captureColumn.setGravity(Gravity.CENTER);
        shutter = UiKit.iconButton(host, R.drawable.ic_shutter, "Take selfie", true, 40, this::takeShot);
        shutter.setEnabled(false);
        captureColumn.addView(shutter, new LinearLayout.LayoutParams(UiKit.dp(host, 68), UiKit.dp(host, 68)));
        photoCount = UiKit.text(host, shotCountWithSuggestion(), 13, UiKit.MUTED);
        photoCount.setGravity(Gravity.CENTER);
        photoCount.setPadding(0, UiKit.dp(host, 4), 0, 0);
        photoCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        captureColumn.addView(photoCount);
        controls.addView(captureColumn, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(new View(host), new LinearLayout.LayoutParams(UiKit.dp(host, 52), 1));
        LinearLayout.LayoutParams captureParams = new LinearLayout.LayoutParams(-1, -2);
        captureParams.topMargin = UiKit.dp(host, 10);

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(stage, new LinearLayout.LayoutParams(0, -1, 1.3f));
            LinearLayout sidebar = UiKit.column(host);
            sidebar.setGravity(Gravity.CENTER_VERTICAL);
            sidebar.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            sidebar.addView(hint);
            sidebar.addView(controls, captureParams);
            finish = UiKit.addButton(host, sidebar, "Finish batch", true, () -> chooseBatchWinner(false), 12);
            split.addView(sidebar, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(hint);
            root.addView(controls, captureParams);
            finish = UiKit.addButton(host, root, "Finish batch", true, () -> chooseBatchWinner(false), 10);
        }
        finish.setEnabled(!state.files.isEmpty());
        preview.post(() -> bindCamera(preview, guide));
    }

    private void bindCamera(PreviewView view, CameraGuideView guide) {
        int generation = host.pageGeneration();
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(host);
        future.addListener(() -> {
            if (host.pageGeneration() != generation || host.isDestroyed()) return;
            try {
                cameraProvider = future.get();
                cameraProvider.unbindAll();
                ResolutionSelector ratioSelector = new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .build();
                Preview preview = new Preview.Builder().setResolutionSelector(ratioSelector).build();
                preview.setSurfaceProvider(view.getSurfaceProvider());
                int rotation = view.getDisplay() != null ? view.getDisplay().getRotation() : Surface.ROTATION_0;
                camera = new ImageCapture.Builder()
                        .setTargetRotation(rotation)
                        .setResolutionSelector(ratioSelector)
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build();
                boolean hasFront = cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA);
                boolean hasBack = cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA);
                if (switchLensButton != null) {
                    switchLensButton.setVisibility(hasFront && hasBack ? View.VISIBLE : View.GONE);
                }
                boolean useFront = hasFront && (!state.useBackCamera || !hasBack);
                state.useBackCamera = !useFront;
                if (switchLensButton != null) {
                    switchLensButton.setText(useFront ? "Back" : "Front");
                }
                CameraSelector selector = useFront
                        ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
                guide.setMirrored(useFront);
                ViewPort viewPort = view.getViewPort();
                if (viewPort != null) {
                    UseCaseGroup group = new UseCaseGroup.Builder()
                            .addUseCase(preview)
                            .addUseCase(camera)
                            .setViewPort(viewPort)
                            .build();
                    cameraProvider.bindToLifecycle(host, selector, group);
                } else {
                    cameraProvider.bindToLifecycle(host, selector, preview, camera);
                }
                shutter.setEnabled(true);
            } catch (Exception error) {
                camera = null;
                host.message("No camera is available on this device. You can still import photos.");
            }
        }, ContextCompat.getMainExecutor(host));
    }

    private void takeShot() {
        if (camera == null || shooting) return;
        shooting = true;
        shutter.setEnabled(false);
        finish.setEnabled(false);
        if (shutterFlash != null) {
            shutterFlash.setAlpha(0.55f);
            shutterFlash.animate().alpha(0f).setDuration(140).start();
        }
        File file = host.store().newDraft(state.day);
        int generation = host.pageGeneration();
        ImageCapture.Metadata metadata = new ImageCapture.Metadata();
        ImageCapture.OutputFileOptions output = new ImageCapture.OutputFileOptions.Builder(file)
                .setMetadata(metadata).build();
        camera.takePicture(output, ContextCompat.getMainExecutor(host), new ImageCapture.OnImageSavedCallback() {
            @Override public void onImageSaved(ImageCapture.OutputFileResults result) {
                if (host.pageGeneration() != generation || host.isDestroyed()) {
                    file.delete();
                    return;
                }
                shooting = false;
                state.files.add(file);
                photoCount.setText(shotCountWithSuggestion());
                updateBatchThumb();
                shutter.setEnabled(true);
                finish.setEnabled(true);
            }

            @Override public void onError(ImageCaptureException error) {
                file.delete();
                if (host.pageGeneration() != generation || host.isDestroyed()) return;
                shooting = false;
                shutter.setEnabled(camera != null);
                finish.setEnabled(!state.files.isEmpty());
                host.message("Couldn’t take that photo. Try again.");
            }
        });
    }

    private String shotCount() {
        int size = state.files.size();
        return size + (size == 1 ? " photo" : " photos");
    }

    private String shotCountWithSuggestion() {
        String history = host.getPreferences(Context.MODE_PRIVATE).getString(BATCH_SHOT_HISTORY, "[]");
        return host.getString(R.string.batch_shot_suggestion, state.files.size(), BatchShotAdvice.suggest(history));
    }

    private void updateBatchThumb() {
        List<File> files = state.files;
        batchThumb.setEnabled(!files.isEmpty());
        if (files.isEmpty()) {
            batchThumb.setImageDrawable(null);
            return;
        }
        File latest = files.get(files.size() - 1);
        int generation = host.pageGeneration();
        host.session().decodePool().execute(() -> {
            Bitmap thumb = null;
            try {
                thumb = PhotoEngine.decode(latest, 160);
            } catch (IOException ignored) {}
            Bitmap result = thumb;
            main.post(() -> {
                if (!host.isDestroyed() && host.pageGeneration() == generation) {
                    batchThumb.setImageBitmap(result);
                } else if (result != null) {
                    result.recycle();
                }
            });
        });
    }

    void leaveCamera() {
        if (shooting) return;
        if (state.files.isEmpty()) {
            host.showTimeline();
            return;
        }
        new AlertDialog.Builder(host).setTitle("Leave this batch?")
                .setNegativeButton("Keep shooting", null)
                .setPositiveButton("Discard batch", (dialog, which) -> {
                    clearBatch();
                    host.showTimeline();
                }).show();
    }

    private void chooseBatchWinner(boolean review) {
        if (state.files.isEmpty() || shooting) return;
        List<File> submitted = List.copyOf(state.files);
        PhotoEngine.Pose reference = host.snapshot().reference() == null ? null : host.snapshot().reference().pose();
        PhotoEngine.Pose target = host.snapshot().alignment();
        Context appContext = host.getApplicationContext();
        host.runCancellable("Picking today’s photo", "Checking " + shotCount() + "…", cancelled -> {
            List<PhotoEngine.Choice> ranked = new ArrayList<>();
            try (PhotoEngine.Detector detector = PhotoEngine.detector(appContext)) {
                for (File file : submitted) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("Cancelled");
                    PhotoEngine.Detection detection;
                    try {
                        detection = PhotoEngine.detect(file, detector);
                    } catch (IOException | RuntimeException unreadableShot) {
                        continue;
                    }
                    ranked.add(PhotoEngine.score(file, detection.baselinePose(), reference, target, detection.fallback()));
                }
            }
            ranked.sort(PhotoEngine.bestFirst(PhotoEngine.Choice::score));
            if (ranked.isEmpty()) throw new IOException("Couldn’t read the photos in this batch.");
            return ranked;
        }, (live, ranked) -> live.cameraController().onBatchRanked(ranked, review),
                (live, error) -> {
                    live.cameraController().showCamera(null);
                    if (!(error instanceof CancellationException)) live.showError(error);
                });
    }

    private void onBatchRanked(List<PhotoEngine.Choice> ranked, boolean review) {
        state.choices = ranked;
        PhotoEngine.Choice best = ranked.get(0);
        state.confirmWinner = ranked.size() > 1
                && (PhotoEngine.needsWinnerConfirmation(best, ranked.get(1)) || best.needsBaseplateUpgrade());
        if (review) showChoices(null);
        else if (best.cue() == null && !state.confirmWinner) reviewBatchChoice(best);
        else showChoices(best.cue());
    }

    void reviewBatchChoice(PhotoEngine.Choice choice) {
        state.reviewingChoice = choice;
        LocalDate day = state.day != null ? state.day : host.today();
        LinearLayout page = host.openPage("batchAlignment");
        new AlignmentReviewController(host,
                List.of(new AlignmentReviewController.Candidate(choice.file(), choice.pose(), day)),
                () -> showChoices(null), "Choose another shot", "Save to timeline",
                () -> saveOrConfirmCapture(choice, day), null, null, null).show(page, 0);
    }

    private void saveOrConfirmCapture(PhotoEngine.Choice choice, LocalDate day) {
        ProjectStore.Frame existing = host.existingFrame(day);
        if (existing != null) {
            showCaptureConflict(choice, day, existing);
        } else {
            saveChoice(choice, day);
        }
    }

    void showCaptureConflict(PhotoEngine.Choice choice, LocalDate day, ProjectStore.Frame existing) {
        state.reviewingChoice = choice;
        state.conflictDay = day;
        LinearLayout root = host.openPage("captureConflict");
        UiKit.bar(host, root, "Replace saved photo?", () -> reviewBatchChoice(choice), null, null, null);
        root.addView(UiKit.text(host,
                "There’s already a saved photo for " + UiKit.dayLabel(day)
                        + ". Keep it, save this shot to another date, or replace it (undoable).",
                15, UiKit.MUTED));

        LinearLayout compareLabels = UiKit.line(host);
        compareLabels.setPadding(0, UiKit.dp(host, 10), 0, UiKit.dp(host, 6));
        compareLabels.addView(UiKit.text(host, "Saved photo", 13, UiKit.MUTED),
                new LinearLayout.LayoutParams(0, -2, 1));
        compareLabels.addView(UiKit.text(host, "New capture", 13, UiKit.MUTED),
                new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(compareLabels);

        LinearLayout previewRow = UiKit.line(host);
        previewRow.setBaselineAligned(false);
        ImageView currentView = UiKit.imagePanel(host);
        currentView.setContentDescription("Existing photo for " + UiKit.dayLabel(day));
        int generation = host.pageGeneration();
        host.session().loadPreviewAsync(host.snapshot(), existing,
                () -> !host.isDestroyed() && host.pageGeneration() == generation,
                bundle -> {
                    if (bundle != null) currentView.setImageBitmap(bundle.preview());
                });
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1);
        left.rightMargin = UiKit.dp(host, 6);
        previewRow.addView(currentView, left);

        ImageView candidateView = UiKit.imagePanel(host);
        host.showRendered(candidateView, choice.file(), choice.pose());
        candidateView.setContentDescription("Captured photo for " + UiKit.dayLabel(day));
        previewRow.addView(candidateView, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(previewRow, new LinearLayout.LayoutParams(-1, 0, 1));

        // Safe default: keep the existing saved photo (confirm before discarding captured drafts).
        UiKit.addButton(host, root, "Keep existing photo", true, () -> new AlertDialog.Builder(host)
                .setTitle("Discard captured shots?")
                .setMessage("Keep your saved photo for " + UiKit.dayLabel(day)
                        + " and discard the shots from this batch?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Discard batch", (d, w) -> {
                    clearBatch();
                    host.showTimeline();
                }).show(), 12);
        UiKit.addButton(host, root, "Save to another date", false, () -> host.pickDate(day, chosenDate ->
                saveOrConfirmCapture(choice, chosenDate)), 8);
        UiKit.addButton(host, root, "Replace photo", false, () -> saveChoice(choice, day), 8);
    }

    private void saveChoice(PhotoEngine.Choice choice, LocalDate day) {
        List<File> submitted = List.copyOf(state.files);
        boolean copyToGallery = host.copyCapturesToGallery();
        Context appContext = host.getApplicationContext();
        SharedPreferences prefs = host.getPreferences(Context.MODE_PRIVATE);
        ProjectSession session = host.session();
        ProjectStore targetStore = host.store();
        host.run("Saving photo", "Aligning the selected shot…", () -> {
            ProjectStore.Candidate candidate = ProjectStore.candidate(choice.file(), "Captured photo", day, choice.pose());
            targetStore.save(List.of(new ProjectStore.Selection(candidate, day)), count -> {});
            if (choice.pose() != null) {
                int pickedShot = submitted.indexOf(choice.file()) + 1;
                String history = prefs.getString(BATCH_SHOT_HISTORY, "[]");
                prefs.edit().putString(BATCH_SHOT_HISTORY, BatchShotAdvice.record(history, pickedShot)).apply();
            }
            ProjectStore.discardDrafts(submitted);
            ProjectStore.Snapshot updated = targetStore.snapshot();
            session.publishSnapshot(updated);
            ProjectStore.Frame winner = updated.frames().stream()
                    .filter(frame -> frame.day().equals(day)).findFirst().orElseThrow();
            if (!copyToGallery) {
                return new BatchSave(updated, false, false);
            }
            session.updateProgress("Saving the original to your gallery…");
            try {
                GalleryExport.save(appContext.getContentResolver(), updated.originalFile(winner), winner);
                return new BatchSave(updated, true, true);
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("Facelapse", "Couldn’t save the winning photo to the gallery", error);
                return new BatchSave(updated, true, false);
            }
        }, (live, saved) -> live.cameraController().onBatchSaved(saved, day),
                (live, error) -> {
                    live.cameraController().showChoices("Couldn’t save the photo. You can try again.");
                    live.showError(error);
                });
    }

    private void onBatchSaved(BatchSave saved, LocalDate day) {
        host.applyUpdatedSnapshot(saved.snapshot());
        state.files.clear();
        state.choices = List.of();
        state.confirmWinner = false;
        state.reviewingChoice = null;
        state.conflictDay = null;
        host.selectDay(day);
        showSaved(saved.galleryRequested(), saved.gallerySaved());
    }

    void showSaved(boolean galleryRequested, boolean gallerySaved) {
        state.savedGalleryRequested = galleryRequested;
        state.savedGallerySaved = gallerySaved;
        LinearLayout root = host.openPage("saved");
        List<ProjectStore.Frame> current = host.snapshot().frames();
        if (current.isEmpty()) {
            host.showTimeline();
            return;
        }
        ProjectStore.Frame frame = current.get(Math.max(0, Math.min(host.selectedIndex(), current.size() - 1)));
        String heading = frame.day().equals(host.today())
                ? "Saved for today" : "Saved for " + UiKit.dayLabel(frame.day());
        UiKit.bar(host, root, heading, host::showTimeline, null, null, null);
        ImageView image = UiKit.imagePanel(host);
        image.setContentDescription("The photo saved for " + UiKit.dayLabel(frame.day()));
        int generation = host.pageGeneration();
        host.session().loadPreviewAsync(host.snapshot(), frame,
                () -> !host.isDestroyed() && host.pageGeneration() == generation,
                bundle -> {
                    if (bundle != null) image.setImageBitmap(bundle.preview());
                });
        root.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
        String galleryStatus = !galleryRequested ? "Saved privately in Facelapse"
                : gallerySaved ? "Original saved to gallery" : "Gallery copy couldn’t be saved";
        TextView label = UiKit.text(host, UiKit.dayLabel(frame.day()) + " · " + galleryStatus, 15, UiKit.MUTED);
        label.setPadding(UiKit.dp(host, 2), UiKit.dp(host, 10), 0, 0);
        root.addView(label);
        UiKit.addButton(host, root, "View timeline", true, host::showTimeline, 14);
        if (!host.snapshot().framed() && frame.pose() != null) {
            TextView baseplateNote = UiKit.text(host,
                    "A baseplate locks eye alignment for future batches and imports. You can change it anytime in Settings.",
                    13, UiKit.MUTED);
            baseplateNote.setPadding(UiKit.dp(host, 2), UiKit.dp(host, 8), 0, 0);
            root.addView(baseplateNote);
            UiKit.addButton(host, root, "Use as framing baseplate", false,
                    () -> host.openFrameBaseplate(frame, "timeline"), 8);
        }
        if (!galleryRequested) {
            UiKit.addButton(host, root, "Save copy to gallery", false, () -> retryGallerySave(frame), 8);
        } else if (!gallerySaved) {
            UiKit.addButton(host, root, "Retry gallery save", false, () -> retryGallerySave(frame), 8);
        }
    }

    private void retryGallerySave(ProjectStore.Frame frame) {
        Context appContext = host.getApplicationContext();
        File original = host.snapshot().originalFile(frame);
        host.run("Saving to gallery", "Copying the full-resolution photo…", () ->
                        GalleryExport.save(appContext.getContentResolver(), original, frame),
                (live, result) -> live.cameraController().showSaved(true, true),
                (live, error) -> {
                    live.cameraController().showSaved(true, false);
                    live.showError(error);
                });
    }

    void showChoices(String cue) {
        state.lastCue = cue;
        LinearLayout root = host.openPage("choices");
        boolean noBaseplate = host.snapshot().reference() == null;
        String heading = noBaseplate ? "Choose your first photo"
                : state.confirmWinner ? "Confirm today’s photo"
                : cue == null ? "Choose a photo" : "Try another shot";
        UiKit.bar(host, root, heading, () -> showCamera(cue), null, null, null);
        String prompt = noBaseplate && cue == null
                ? "Your first eligible photo guides photo ranking. Apply a baseplate in Settings to lock custom framing."
                : state.confirmWinner && cue == null
                ? "The top shots scored closely. Choose which photo to save."
                : cue;
        if (prompt != null) {
            TextView hint = UiKit.text(host, prompt, 17, UiKit.ACCENT);
            hint.setPadding(0, 0, 0, UiKit.dp(host, 10));
            root.addView(hint);
        }
        RecyclerView recycler = new RecyclerView(host);
        recycler.setLayoutManager(new LinearLayoutManager(host));
        List<PhotoEngine.Choice> choices = List.copyOf(state.choices);
        PhotoEngine.Pose alignment = host.snapshot().alignment();
        recycler.setAdapter(new RecyclerView.Adapter<ChoiceRowHolder>() {
            @NonNull @Override public ChoiceRowHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                LinearLayout container = UiKit.column(host);
                container.setLayoutParams(new RecyclerView.LayoutParams(-1, -2));
                LinearLayout card = UiKit.line(host);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(UiKit.dp(host, 12), UiKit.dp(host, 12), UiKit.dp(host, 12), UiKit.dp(host, 12));
                card.setBackground(UiKit.background(host, UiKit.PANEL, 18, UiKit.BORDER));
                LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
                cardParams.bottomMargin = UiKit.dp(host, 8);
                ImageView thumb = UiKit.imagePanel(host);
                card.addView(thumb, new LinearLayout.LayoutParams(UiKit.dp(host, 64), UiKit.dp(host, 84)));
                TextView title = UiKit.text(host, "", 16, UiKit.INK);
                title.setPadding(UiKit.dp(host, 14), 0, UiKit.dp(host, 10), 0);
                card.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
                Button reviewBtn = UiKit.button(host, "Review", false, () -> {});
                card.addView(reviewBtn, new LinearLayout.LayoutParams(-2, UiKit.dp(host, 44)));
                container.addView(card, cardParams);
                Button faceBtn = UiKit.button(host, "Choose face", false, () -> {});
                LinearLayout.LayoutParams faceParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 46));
                faceParams.bottomMargin = UiKit.dp(host, 10);
                container.addView(faceBtn, faceParams);
                return new ChoiceRowHolder(container, thumb, title, reviewBtn, faceBtn);
            }

            @Override public void onBindViewHolder(@NonNull ChoiceRowHolder holder, int position) {
                PhotoEngine.Choice choice = choices.get(position);
                int number = state.files.indexOf(choice.file()) + 1;
                String prefix = position == 0 && choice.cue() == null
                        ? (choice.unreferenced() ? "Recommended · " : "Best match · ") : "";
                String label = prefix + "Shot " + number + (choice.cue() != null ? " · " + choice.cue() : "");
                holder.title.setText(label);
                holder.thumb.setImageDrawable(null);
                holder.thumb.setContentDescription(label);
                host.showRendered(holder.thumb, choice.file(), choice.pose(), alignment);
                holder.reviewBtn.setOnClickListener(v -> reviewBatchChoice(choice));
                if (choice.pose() == null) {
                    holder.faceBtn.setVisibility(View.VISIBLE);
                    holder.faceBtn.setText(host.getString(R.string.choose_face_in_shot, number));
                    holder.faceBtn.setOnClickListener(v -> host.chooseFace(
                            choice.file(), host.snapshot().alignment(), false,
                            live -> live.cameraController().showChoices(cue),
                            (live, selectedPose) -> live.cameraController().onFaceChosenForChoice(choice, selectedPose)));
                } else {
                    holder.faceBtn.setVisibility(View.GONE);
                }
            }

            @Override public void onViewRecycled(@NonNull ChoiceRowHolder holder) {
                MainActivity.cancelRendered(holder.thumb);
            }

            @Override public int getItemCount() {
                return choices.size();
            }
        });
        root.addView(recycler, new LinearLayout.LayoutParams(-1, 0, 1));
        UiKit.addButton(host, root, "Keep shooting", true, () -> showCamera(cue), 10);
    }

    private static final class ChoiceRowHolder extends RecyclerView.ViewHolder {
        final ImageView thumb;
        final TextView title;
        final Button reviewBtn;
        final Button faceBtn;

        ChoiceRowHolder(View itemView, ImageView thumb, TextView title, Button reviewBtn, Button faceBtn) {
            super(itemView);
            this.thumb = thumb;
            this.title = title;
            this.reviewBtn = reviewBtn;
            this.faceBtn = faceBtn;
        }
    }

    private void onFaceChosenForChoice(PhotoEngine.Choice choice, PhotoEngine.Pose selectedPose) {
        PhotoEngine.Pose reference = host.snapshot().reference() == null
                ? null : host.snapshot().reference().pose();
        List<PhotoEngine.Choice> updated = new ArrayList<>(state.choices);
        int idx = updated.indexOf(choice);
        if (idx >= 0) {
            updated.set(idx, PhotoEngine.score(choice.file(), selectedPose, reference,
                    host.snapshot().alignment()));
            updated.sort(PhotoEngine.bestFirst(PhotoEngine.Choice::score));
            state.choices = updated;
            PhotoEngine.Choice top = updated.get(0);
            state.confirmWinner = updated.size() > 1
                    && (PhotoEngine.needsWinnerConfirmation(top, updated.get(1))
                    || top.needsBaseplateUpgrade());
        }
        showChoices(state.choices.isEmpty() ? null : state.choices.get(0).cue());
    }

    void clearBatch() {
        List<File> discarded = List.copyOf(state.files);
        state.files.clear();
        state.choices = List.of();
        state.confirmWinner = false;
        state.reviewingChoice = null;
        state.conflictDay = null;
        state.lastCue = null;
        state.useBackCamera = false;
        if (!discarded.isEmpty()) {
            host.session().decodePool().execute(() -> ProjectStore.discardDrafts(discarded));
        }
    }

    void dispose() {
        main.removeCallbacksAndMessages(null);
    }
}
