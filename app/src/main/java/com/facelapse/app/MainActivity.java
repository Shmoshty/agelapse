package com.facelapse.app;

import android.Manifest;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.activity.ComponentActivity;
import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class MainActivity extends ComponentActivity {
    private static final String BATCH_SHOT_HISTORY = "batchShotHistory";
    private static final String PREF_GALLERY_COPY = "copyCapturesToGallery";

    @FunctionalInterface
    interface CancellableTask<T> {
        T run(BooleanSupplier cancelled) throws Exception;
    }

    @FunctionalInterface
    interface ProjectEdit {
        void apply() throws Exception;
    }

    private record BatchSave(ProjectStore.Snapshot snapshot, boolean galleryRequested, boolean gallerySaved) {}
    private record FaceOption(PhotoEngine.Pose pose, Bitmap thumbnail) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger renderTokenCounter = new AtomicInteger();

    private ProjectSession session;
    private ProjectStore store;
    private ProjectStore.Snapshot snapshot;
    private ExportController exportController;
    private SettingsController settingsController;
    private ImportController importController;
    private TimelineEditorController editorController;

    private LinearLayout root;
    private String screen = "";
    private int pageGeneration;
    private boolean busy;
    private TextView progressText;
    private Button cancelJobButton;

    private boolean shooting;
    private ProcessCameraProvider cameraProvider;
    private ImageCapture camera;
    private ImageButton shutter;
    private Button finish;
    private TextView photoCount;
    private ImageView batchThumb;
    private View shutterFlash;

    private List<ProjectStore.Frame> frames = List.of();
    private int selected = -1;
    private int frameLoadToken;
    private boolean playing;
    private int playbackStartFrame;
    private long playbackStartTime;
    private TimelinePresentation presentation = TimelinePresentation.DEFAULT;
    private boolean customizeOpen;
    private boolean showFramingGrid;
    private View customization;
    private TimelinePreview timelinePhoto;
    private TextView timelineDate;
    private TextView timelineCounter;
    private SeekBar scrub;
    private Button playButton;
    private String notice;
    private boolean checkedRecoveredDrafts;

    private List<Uri> pendingImport = List.of();
    private Uri pendingVideoDestination;
    private Uri pendingBaseplate;
    private Uri pendingBackupExport;
    private Uri pendingBackupRestore;

    private final ActivityResultLauncher<String[]> baseplatePicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                if (snapshot == null) pendingBaseplate = uri;
                else settingsController.loadBaseplate(uri);
            });

    private final ActivityResultLauncher<String> backupExporter = registerForActivityResult(
            new ActivityResultContracts.CreateDocument("application/zip"), uri -> {
                if (uri == null) return;
                if (snapshot == null) pendingBackupExport = uri;
                else settingsController.exportBackupTo(uri);
            });

    private final ActivityResultLauncher<String[]> backupRestorer = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                if (store == null && screen.equals("busy")) pendingBackupRestore = uri;
                else settingsController.restoreBackupFrom(uri);
            });

    private final ActivityResultLauncher<String> cameraPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), allowed -> {
                if (allowed) showCamera(null);
                else message("Allow camera access to take a batch. You can still import photos.");
            });

    private final ActivityResultLauncher<Intent> documentPicker =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
                Intent data = result.getData();
                LinkedHashSet<Uri> selectedUris = new LinkedHashSet<>();
                if (data.getClipData() != null) {
                    for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                        selectedUris.add(data.getClipData().getItemAt(i).getUri());
                    }
                } else if (data.getData() != null) selectedUris.add(data.getData());
                if (selectedUris.isEmpty()) return;
                if (snapshot == null) pendingImport = List.copyOf(selectedUris);
                else importController.scan(List.copyOf(selectedUris));
            });

    private final ActivityResultLauncher<String> videoDestination =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("video/mp4"), uri -> {
                if (uri == null) {
                    exportController.onDestinationChosen(null);
                } else if (snapshot == null) {
                    pendingVideoDestination = uri;
                } else {
                    exportController.onDestinationChosen(uri);
                }
            });

    private final Runnable playback = new Runnable() {
        @Override public void run() {
            if (!playing || !screen.equals("timeline")) return;
            long elapsed = SystemClock.uptimeMillis() - playbackStartTime;
            long advance = elapsed * presentation.speed() / 1000;
            int position = (int) ((playbackStartFrame + advance) % frames.size());
            if (position != selected) selectFrame(position);
            scheduleNextFrame(advance);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        session = ProjectSession.get(this);
        session.attachActivity(this);
        session.cleanupStaleCacheOnce(getCacheDir(), getFilesDir());
        exportController = new ExportController(this, session.exportState());
        settingsController = new SettingsController(this, session.baseplateState());
        importController = new ImportController(this, session.importState());

        var preferences = getPreferences(MODE_PRIVATE);
        presentation = new TimelinePresentation(
                TimelinePresentation.readFraming(preferences.getString("timelineFraming", null)),
                preferences.getInt("timelineSpeed", TimelinePresentation.DEFAULT.speed()),
                new TimelineFraming(preferences.getInt("timelineZoom", TimelineFraming.DEFAULT.zoom()),
                        preferences.getInt("timelineX", 0), preferences.getInt("timelineY", 0)));
        if (state != null) {
            customizeOpen = state.getBoolean("customizeOpen");
            showFramingGrid = state.getBoolean("showFramingGrid");
            selected = state.getInt("selected", -1);
            checkedRecoveredDrafts = state.getBoolean("checkedRecoveredDrafts");
            if (state.containsKey("exportFrom") && exportController.pendingSpec() == null) {
                exportController.restorePendingSpec(new ExportController.Spec(
                        LocalDate.parse(state.getString("exportFrom")),
                        LocalDate.parse(state.getString("exportThrough")),
                        new TimelinePresentation(TimelinePresentation.readFraming(state.getString("exportFraming")),
                                state.getInt("exportSpeed", 6),
                                new TimelineFraming(state.getInt("exportZoom", 100),
                                        state.getInt("exportX"), state.getInt("exportY")))));
            }
        }

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (busy) {
                    requestCancelActiveJob();
                    return;
                }
                switch (screen) {
                    case "camera" -> leaveCamera();
                    case "saved" -> showTimeline();
                    case "choices" -> showCamera(null);
                    case "batchAlignment" -> showChoices(null);
                    case "captureConflict" -> showChoices(null);
                    case "importAlignment" -> importController.showImportSummary();
                    case "importReview", "importSummary" -> importController.confirmCancel();
                    case "baseplate" -> settingsController.returnFromBaseplate();
                    case "editor" -> {
                        if (editorController != null) editorController.confirmLeave(MainActivity.this::showTimeline);
                        else showTimeline();
                    }
                    case "export", "settings", "compare" -> showTimeline();
                    case "timeline" -> {
                        if (customizeOpen && customization != null) setCustomizationVisible(false);
                        else finish();
                    }
                    default -> finish();
                }
            }
        });

        // Reattach to an in-flight job if this Activity recreated across a configuration change.
        ProjectSession.ActiveJob<?> retainedJob = session.activeJob();
        if (retainedJob != null) {
            reattachActiveJob(retainedJob);
            return;
        }

        openStoreAndResume(preferences);
    }

    private void openStoreAndResume(android.content.SharedPreferences preferences) {
        run("Opening Facelapse", "Loading your timeline…", () -> {
            ProjectStore loaded = session.openStore();
            store = loaded;
            return loaded.snapshot();
        }, loaded -> {
            snapshot = loaded;
            if (!preferences.contains("timelineZoom") && !store.timelineFraming().equals(TimelineFraming.DEFAULT)) {
                presentation = new TimelinePresentation(presentation.framing(), presentation.speed(),
                        store.timelineFraming());
                savePresentation();
            }
            if (selected < 0 || selected >= snapshot.frames().size()) {
                selected = Math.max(0, snapshot.frames().size() - 1);
            }
            if (pendingBaseplate != null) {
                Uri uri = pendingBaseplate;
                pendingBaseplate = null;
                settingsController.loadBaseplate(uri);
            } else if (pendingBackupExport != null) {
                Uri uri = pendingBackupExport;
                pendingBackupExport = null;
                settingsController.exportBackupTo(uri);
            } else if (pendingBackupRestore != null) {
                Uri uri = pendingBackupRestore;
                pendingBackupRestore = null;
                settingsController.restoreBackupFrom(uri);
            } else if (!pendingImport.isEmpty()) {
                List<Uri> uris = pendingImport;
                pendingImport = List.of();
                importController.scan(uris);
            } else if (pendingVideoDestination != null) {
                Uri destination = pendingVideoDestination;
                pendingVideoDestination = null;
                exportController.onDestinationChosen(destination);
            } else {
                resumeRetainedScreen();
            }
        }, error -> {
            snapshot = null;
            showTimeline();
            showError(error);
        });
    }

    private void resumeRetainedScreen() {
        String target = session.activeScreen();
        ProjectSession.BatchState batchState = session.batchState();
        switch (target) {
            case "camera" -> showCamera(batchState.lastCue);
            case "choices" -> {
                if (!batchState.choices.isEmpty()) showChoices(batchState.lastCue);
                else showTimeline();
            }
            case "batchAlignment" -> {
                if (batchState.reviewingChoice != null) reviewBatchChoice(batchState.reviewingChoice);
                else showTimeline();
            }
            case "captureConflict" -> {
                ProjectStore.Frame existing = existingFrame(batchState.conflictDay);
                if (batchState.reviewingChoice != null && existing != null) {
                    showCaptureConflict(batchState.reviewingChoice, batchState.conflictDay, existing);
                } else showTimeline();
            }
            case "importReview" -> {
                if (importController.hasActiveReview()) importController.showImportReview();
                else if (importController.hasActiveSession()) importController.showImportSummary();
                else showTimeline();
            }
            case "importSummary" -> {
                if (importController.hasActiveSession()) importController.showImportSummary();
                else showTimeline();
            }
            case "importAlignment" -> {
                if (importController.hasActiveSession()) importController.resumeAlignmentReview();
                else showTimeline();
            }
            case "editor" -> {
                if (!session.editorState().draftOrder.isEmpty()) showEditor();
                else showTimeline();
            }
            case "compare" -> {
                frames = snapshot.frames();
                if (frames.size() > 1) showCompare();
                else showTimeline();
            }
            case "export" -> showExport();
            case "settings" -> showSettings();
            case "baseplate" -> settingsController.resumeBaseplatePreview();
            default -> showTimeline();
        }
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("customizeOpen", customizeOpen);
        state.putBoolean("showFramingGrid", showFramingGrid);
        state.putInt("selected", selected);
        state.putBoolean("checkedRecoveredDrafts", checkedRecoveredDrafts);
        ExportController.Spec pendingExport = exportController.pendingSpec();
        if (pendingExport != null) {
            state.putString("exportFrom", pendingExport.from().toString());
            state.putString("exportThrough", pendingExport.through().toString());
            state.putString("exportFraming", pendingExport.presentation().framing().name());
            state.putInt("exportSpeed", pendingExport.presentation().speed());
            state.putInt("exportZoom", pendingExport.presentation().zoom());
            state.putInt("exportX", pendingExport.presentation().crop().x());
            state.putInt("exportY", pendingExport.presentation().crop().y());
        }
    }

    // --- Shared accessors for controllers ---

    ProjectSession session() { return session; }
    ProjectStore store() { return store; }
    ProjectStore.Snapshot snapshot() { return snapshot; }
    TimelinePresentation presentation() { return presentation; }
    int pageGeneration() { return pageGeneration; }
    int selectedIndex() { return selected; }
    void setEditorPosition(int pos) { session.editorState().position = pos; }
    void setNotice(String text) { notice = text; }

    boolean copyCapturesToGallery() {
        return getPreferences(MODE_PRIVATE).getBoolean(PREF_GALLERY_COPY, true);
    }

    void setCopyCapturesToGallery(boolean enabled) {
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_GALLERY_COPY, enabled).apply();
    }

    void launchBaseplatePicker() { baseplatePicker.launch(new String[]{"image/*"}); }
    void launchBackupExport(String suggestedName) { backupExporter.launch(suggestedName); }
    void launchBackupRestore() { backupRestorer.launch(new String[]{"application/zip", "application/octet-stream", "*/*"}); }
    void launchVideoDestination(String suggestedName) { videoDestination.launch(suggestedName); }

    void onBaseplateApplied(ProjectStore.Snapshot updated) {
        snapshot = updated;
        session.evictPreviews();
        notice = "Baseplate updated";
        showTimeline();
    }

    void onImportCommitted(ProjectStore.Snapshot updated, LocalDate lastDay, int count) {
        snapshot = updated;
        session.evictPreviews();
        selectDay(lastDay);
        notice = count == 1 ? "1 photo added" : count + " photos added";
        showTimeline();
    }

    void onBackupRestored(ProjectBackup.RestoreResult result) {
        try {
            store = session.openStore();
        } catch (Exception ignored) {}
        snapshot = result.snapshot();
        session.evictPreviews();
        if (result.presentation() != null) {
            presentation = result.presentation();
            savePresentation();
        }
        selected = Math.max(0, snapshot.frames().size() - 1);
        notice = "Backup restored";
        showTimeline();
    }

    // --- Timeline screen ---

    void showTimeline() {
        if (snapshot == null) {
            LinearLayout page = openPage("unavailable");
            UiKit.bar(this, page, "Facelapse", null, null, null, null);
            LinearLayout card = UiKit.card(this);
            card.addView(UiKit.text(this, "Couldn’t open the timeline", 22, UiKit.INK));
            UiKit.paddedText(this, card,
                    "The local timeline index could not be read. You can try again or restore a saved project backup ZIP.");
            page.addView(card);
            page.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
            UiKit.addButton(this, page, "Restore from backup", true, this::launchBackupRestore, 12);
            UiKit.addButton(this, page, "Try again", false,
                    () -> openStoreAndResume(getPreferences(MODE_PRIVATE)), 8);
            return;
        }
        frames = snapshot.frames();
        openPage("timeline");
        customization = null;
        UiKit.bar(this, root, "Facelapse", null, frames.isEmpty() ? null : "Export", this::showExport, this::showMainMenu);

        // Offer resume or discard if previous process death left unsaved camera drafts.
        if (!checkedRecoveredDrafts && session.batchState().files.isEmpty()) {
            checkedRecoveredDrafts = true;
            List<File> recovered = store.recoveredDrafts();
            if (!recovered.isEmpty()) {
                LinearLayout recoverBar = UiKit.line(this);
                recoverBar.setGravity(Gravity.CENTER_VERTICAL);
                recoverBar.setPadding(0, 0, 0, UiKit.dp(this, 8));
                TextView prompt = UiKit.text(this,
                        recovered.size() + (recovered.size() == 1 ? " unsaved selfie found" : " unsaved selfies found"),
                        14, UiKit.ACCENT);
                recoverBar.addView(prompt, new LinearLayout.LayoutParams(0, -2, 1));
                recoverBar.addView(UiKit.button(this, "Resume", false, () -> {
                    ProjectSession.BatchState bs = session.batchState();
                    bs.files.clear();
                    bs.files.addAll(recovered);
                    bs.day = today();
                    showCamera(null);
                }), new LinearLayout.LayoutParams(-2, UiKit.dp(this, 40)));
                LinearLayout.LayoutParams discardParams = new LinearLayout.LayoutParams(-2, UiKit.dp(this, 40));
                discardParams.leftMargin = UiKit.dp(this, 6);
                recoverBar.addView(UiKit.button(this, "Discard", false, () -> {
                    session.decodePool().execute(() -> ProjectStore.discardDrafts(recovered));
                    showTimeline();
                }), discardParams);
                root.addView(recoverBar);
            }
        }

        if (notice != null || store.canUndo()) {
            LinearLayout statusBar = UiKit.line(this);
            statusBar.setGravity(Gravity.CENTER_VERTICAL);
            String label = notice != null ? notice : store.undoLabel() != null ? store.undoLabel() : "Timeline updated";
            TextView feedback = UiKit.text(this, label, 14, UiKit.ACCENT);
            feedback.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 4), UiKit.dp(this, 2), UiKit.dp(this, 10));
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            statusBar.addView(feedback, new LinearLayout.LayoutParams(0, -2, 1));
            if (store.canUndo()) {
                statusBar.addView(UiKit.button(this, "Undo", false, () ->
                                updateProject("Undoing change", store::undoLastChange, () -> {
                                    session.evictPreviews();
                                    notice = "Change undone";
                                    showTimeline();
                                })),
                        new LinearLayout.LayoutParams(-2, UiKit.dp(this, 42)));
            }
            root.addView(statusBar);
        }

        if (frames.isEmpty()) {
            LinearLayout empty = UiKit.card(this);
            empty.setGravity(Gravity.CENTER);
            ImageView mark = new ImageView(this);
            mark.setImageResource(R.drawable.ic_facelapse_badge);
            empty.addView(mark, new LinearLayout.LayoutParams(UiKit.dp(this, 72), UiKit.dp(this, 72)));
            TextView title = UiKit.text(this, "Your face, one day at a time", 25, UiKit.INK);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setGravity(Gravity.CENTER);
            empty.addView(title);
            TextView intro = UiKit.text(this,
                    "Import your existing selfies or take a few shots to start today’s batch.", 15, UiKit.MUTED);
            intro.setGravity(Gravity.CENTER);
            intro.setPadding(UiKit.dp(this, 12), UiKit.dp(this, 8), UiKit.dp(this, 12), 0);
            empty.addView(intro);
            root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            FrameLayout imageCard = new FrameLayout(this);
            imageCard.setBackground(UiKit.background(this, UiKit.PANEL, 24, UiKit.BORDER));
            imageCard.setClipToOutline(true);
            timelinePhoto = new TimelinePreview(this);
            timelinePhoto.setPresentation(presentation);
            timelinePhoto.setContentDescription("Aligned timeline photo");
            imageCard.addView(timelinePhoto, new FrameLayout.LayoutParams(-1, -1));
            root.addView(imageCard, new LinearLayout.LayoutParams(-1, 0, 1));

            LinearLayout labels = UiKit.line(this);
            labels.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 12), UiKit.dp(this, 2), 0);
            timelineDate = UiKit.text(this, "", 23, UiKit.INK);
            timelineDate.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            timelineDate.setOnClickListener(view -> {
                stopPlayback();
                pickTimelineDay(frames.get(selected).day(), this::jumpToDate);
            });
            labels.addView(timelineDate, new LinearLayout.LayoutParams(0, -2, 1));
            timelineCounter = UiKit.text(this, "", 13, UiKit.MUTED);
            timelineCounter.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            labels.addView(timelineCounter);
            root.addView(labels);

            LinearLayout controls = UiKit.line(this);
            controls.setGravity(Gravity.CENTER_VERTICAL);
            playButton = UiKit.button(this, getString(R.string.play_label), false, this::togglePlayback);
            playButton.setEnabled(frames.size() > 1);
            controls.addView(playButton, new LinearLayout.LayoutParams(UiKit.dp(this, 78), UiKit.dp(this, 46)));
            scrub = new SeekBar(this);
            scrub.setMax(frames.size() - 1);
            scrub.setEnabled(frames.size() > 1);
            scrub.setProgressTintList(ColorStateList.valueOf(UiKit.ACCENT));
            scrub.setThumbTintList(ColorStateList.valueOf(UiKit.ACCENT));
            scrub.setContentDescription("Scrub photos by date");
            scrub.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onStartTrackingTouch(SeekBar bar) { stopPlayback(); }
                @Override public void onStopTrackingTouch(SeekBar bar) {}
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (fromUser) selectFrame(value);
                }
            });
            controls.addView(scrub, new LinearLayout.LayoutParams(0, UiKit.dp(this, 46), 1));
            ImageButton options = UiKit.iconButton(this, R.drawable.ic_more, "Photo options", false, 16, this::frameOptions);
            controls.addView(options, new LinearLayout.LayoutParams(UiKit.dp(this, 44), UiKit.dp(this, 46)));
            root.addView(controls);

            ScrollView controlsScroll = new ScrollView(this);
            controlsScroll.addView(timelineCustomization());
            customization = controlsScroll;
            root.addView(customization, new LinearLayout.LayoutParams(-1, UiKit.dp(this, 234)));
            setCustomizationVisible(customizeOpen);
            selectFrame(Math.max(0, Math.min(selected, frames.size() - 1)));
        }

        UiKit.addButton(this, root, "Shoot batch", true, this::startBatch, 14);
        LinearLayout actions = UiKit.line(this);
        UiKit.addAction(this, actions, "Import", this::pickDocuments);
        if (!frames.isEmpty()) UiKit.addAction(this, actions, "Edit", this::openEditor);
        if (frames.size() > 1) UiKit.addAction(this, actions, "Compare", this::showCompare);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-1, -2);
        actionParams.topMargin = UiKit.dp(this, 8);
        root.addView(actions, actionParams);
    }

    private void showMainMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        if (customization != null) {
            String label = customizeOpen ? "Hide timeline controls" : "Customize timeline";
            menu.getMenu().add(label).setOnMenuItemClickListener(item -> {
                setCustomizationVisible(!customizeOpen);
                return true;
            });
        }
        menu.getMenu().add("Settings").setOnMenuItemClickListener(item -> {
            showSettings();
            return true;
        });
        menu.show();
    }

    private void setCustomizationVisible(boolean visible) {
        customizeOpen = visible;
        customization.setVisibility(visible ? View.VISIBLE : View.GONE);
        timelinePhoto.setShowGrid(visible && showFramingGrid);
        timelinePhoto.setPanEnabled(visible);
    }

    private LinearLayout timelineCustomization() {
        LinearLayout panel = UiKit.column(this);
        panel.setBackground(UiKit.background(this, UiKit.PANEL, 16, UiKit.BORDER));
        panel.setPadding(UiKit.dp(this, 10), UiKit.dp(this, 4), UiKit.dp(this, 10), UiKit.dp(this, 4));

        Button aspect = UiKit.button(this, aspectLabel(), false, () -> {});
        aspect.setOnClickListener(anchor -> {
            PopupMenu menu = new PopupMenu(this, anchor);
            for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
                menu.getMenu().add(framing.label).setOnMenuItemClickListener(item -> {
                    applyPresentation(new TimelinePresentation(framing, presentation.speed(), presentation.crop()));
                    aspect.setText(aspectLabel());
                    return true;
                });
            }
            menu.show();
        });
        panel.addView(aspect, new LinearLayout.LayoutParams(-1, UiKit.dp(this, 40)));

        TextView zoom = UiKit.text(this, getString(R.string.timeline_zoom, presentation.zoom()), 14, UiKit.INK);
        SeekBar zoomSlider = addTimelineSlider(panel, zoom, "Timeline zoom", TimelineFraming.MIN_ZOOM,
                TimelineFraming.MAX_ZOOM, presentation.zoom(), value -> {
                    applyCrop(new TimelineFraming(value, presentation.crop().x(), presentation.crop().y()));
                    zoom.setText(getString(R.string.timeline_zoom, value));
                });
        TextView horizontal = UiKit.text(this, offsetLabel(true, presentation.crop().x()), 14, UiKit.INK);
        SeekBar xSlider = addTimelineSlider(panel, horizontal, "Horizontal offset", -TimelineFraming.MAX_SHIFT,
                TimelineFraming.MAX_SHIFT, presentation.crop().x(), value -> {
                    applyCrop(new TimelineFraming(presentation.zoom(), value, presentation.crop().y()));
                    horizontal.setText(offsetLabel(true, value));
                });
        TextView vertical = UiKit.text(this, offsetLabel(false, presentation.crop().y()), 14, UiKit.INK);
        SeekBar ySlider = addTimelineSlider(panel, vertical, "Vertical offset", -TimelineFraming.MAX_SHIFT,
                TimelineFraming.MAX_SHIFT, presentation.crop().y(), value -> {
                    applyCrop(new TimelineFraming(presentation.zoom(), presentation.crop().x(), value));
                    vertical.setText(offsetLabel(false, value));
                });
        Runnable refreshOffsets = () -> {
            int x = presentation.crop().x();
            int y = presentation.crop().y();
            xSlider.setProgress(x + TimelineFraming.MAX_SHIFT);
            ySlider.setProgress(y + TimelineFraming.MAX_SHIFT);
            horizontal.setText(offsetLabel(true, x));
            vertical.setText(offsetLabel(false, y));
        };
        addOffsetReset(xSlider, "Reset horizontal offset", () -> {
            applyCrop(new TimelineFraming(presentation.zoom(), 0, presentation.crop().y()));
            refreshOffsets.run();
        });
        addOffsetReset(ySlider, "Reset vertical offset", () -> {
            applyCrop(new TimelineFraming(presentation.zoom(), presentation.crop().x(), 0));
            refreshOffsets.run();
        });
        timelinePhoto.setPanListener((x, y) -> {
            if (playing) stopPlayback();
            applyCrop(new TimelineFraming(presentation.zoom(), x, y));
            refreshOffsets.run();
        });

        TextView speed = UiKit.text(this, getResources().getQuantityString(R.plurals.timeline_speed,
                presentation.speed(), presentation.speed()), 14, UiKit.INK);
        addTimelineSlider(panel, speed, "Timeline playback speed", TimelinePresentation.MIN_SPEED,
                TimelinePresentation.MAX_SPEED, presentation.speed(), value -> {
                    applyPresentation(new TimelinePresentation(presentation.framing(), value, presentation.crop()));
                    speed.setText(getResources().getQuantityString(R.plurals.timeline_speed, value, value));
                });
        LinearLayout options = UiKit.line(this);
        UiKit.addAction(this, options, "Reset crop", () -> {
            applyCrop(TimelineFraming.DEFAULT);
            zoomSlider.setProgress(TimelineFraming.DEFAULT.zoom() - TimelineFraming.MIN_ZOOM);
            zoom.setText(getString(R.string.timeline_zoom, presentation.zoom()));
            refreshOffsets.run();
        });
        UiKit.addAction(this, options, getString(showFramingGrid ? R.string.hide_grid : R.string.show_grid), () -> {
            showFramingGrid = !showFramingGrid;
            timelinePhoto.setShowGrid(showFramingGrid);
            ((Button) options.getChildAt(1)).setText(getString(showFramingGrid ? R.string.hide_grid : R.string.show_grid));
        });
        panel.addView(options);
        return panel;
    }

    private String aspectLabel() {
        return getString(R.string.timeline_aspect, presentation.framing().label);
    }

    String offsetLabel(boolean horizontal, int value) {
        return getString(horizontal ? R.string.timeline_horizontal : R.string.timeline_vertical, value);
    }

    private void addOffsetReset(SeekBar slider, String description, Runnable reset) {
        Button button = UiKit.button(this, "Reset", false, reset);
        button.setContentDescription(description);
        button.setPadding(UiKit.dp(this, 6), 0, UiKit.dp(this, 6), 0);
        LinearLayout row = (LinearLayout) slider.getParent();
        row.addView(button, new LinearLayout.LayoutParams(UiKit.dp(this, 62), UiKit.dp(this, 40)));
    }

    private void applyCrop(TimelineFraming crop) {
        applyPresentation(new TimelinePresentation(presentation.framing(), presentation.speed(), crop));
    }

    private SeekBar addTimelineSlider(LinearLayout panel, TextView label, String description, int min, int max,
                                      int initial, java.util.function.IntConsumer change) {
        LinearLayout row = UiKit.line(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(label, new LinearLayout.LayoutParams(UiKit.dp(this, 132), -2));
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        slider.setProgress(initial - min);
        slider.setContentDescription(description);
        slider.setProgressTintList(ColorStateList.valueOf(UiKit.ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(UiKit.ACCENT));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser) change.accept(value + min);
            }
        });
        row.addView(slider, new LinearLayout.LayoutParams(0, UiKit.dp(this, 42), 1));
        panel.addView(row);
        return slider;
    }

    private void applyPresentation(TimelinePresentation updated) {
        if (presentation.equals(updated)) return;
        boolean speedChanged = presentation.speed() != updated.speed();
        presentation = updated;
        timelinePhoto.setPresentation(updated);
        savePresentation();
        if (playing && speedChanged) restartPlaybackClock();
    }

    private void savePresentation() {
        getPreferences(MODE_PRIVATE).edit()
                .putString("timelineFraming", presentation.framing().name())
                .putInt("timelineZoom", presentation.zoom())
                .putInt("timelineSpeed", presentation.speed())
                .putInt("timelineX", presentation.crop().x())
                .putInt("timelineY", presentation.crop().y())
                .apply();
    }

    private void selectFrame(int position) {
        selected = position;
        ProjectStore.Frame frame = frames.get(position);
        timelineDate.setText(UiKit.dayLabel(frame.day()));
        timelineCounter.setText(getString(R.string.frame_counter, position + 1, frames.size()));
        timelinePhoto.setContentDescription("Aligned photo from " + UiKit.dayLabel(frame.day()));
        scrub.setProgress(position);

        File previewFile = snapshot.previewFile(frame);
        PhotoEngine.Pose alignment = snapshot.alignment();
        int token = ++frameLoadToken;
        int generation = pageGeneration;
        ProjectSession.PreviewBundle cached = session.cachedPreview(previewFile);
        if (cached != null) {
            timelinePhoto.setPhoto(cached.preview(), cached.backdrop(), frame.pose(), alignment);
        } else {
            session.loadPreviewAsync(previewFile,
                    () -> !isDestroyed() && pageGeneration == generation && token == frameLoadToken,
                    bundle -> {
                        if (bundle != null) {
                            timelinePhoto.setPhoto(bundle.preview(), bundle.backdrop(), frame.pose(), alignment);
                        }
                    });
        }
        session.prefetch(snapshot, frames, position, playing ? 8 : 3);
    }

    private void jumpToDate(LocalDate day) {
        int nearest = nearestDay(day);
        if (nearest >= 0) selectFrame(nearest);
    }

    int nearestDay(LocalDate day) {
        int nearest = -1;
        long distance = Long.MAX_VALUE;
        boolean wantOrdered = ProjectDay.isOrdered(day);
        for (int i = 0; i < frames.size(); i++) {
            LocalDate date = frames.get(i).day();
            if (ProjectDay.isOrdered(date) != wantOrdered) continue;
            long delta = Math.abs(date.toEpochDay() - day.toEpochDay());
            if (delta < distance) {
                nearest = i;
                distance = delta;
            }
        }
        return nearest;
    }

    private void togglePlayback() {
        if (playing) {
            stopPlayback();
            return;
        }
        playing = true;
        playButton.setText(getString(R.string.pause_label));
        session.prefetch(snapshot, frames, selected, 8);
        restartPlaybackClock();
    }

    private void restartPlaybackClock() {
        main.removeCallbacks(playback);
        playbackStartFrame = selected;
        playbackStartTime = SystemClock.uptimeMillis();
        scheduleNextFrame(0);
    }

    private void scheduleNextFrame(long advance) {
        long offset = (advance + 1) * 1000;
        long nextAt = playbackStartTime + (offset + presentation.speed() - 1) / presentation.speed();
        main.postAtTime(playback, nextAt);
    }

    private void stopPlayback() {
        playing = false;
        main.removeCallbacks(playback);
        if (playButton != null) playButton.setText(getString(R.string.play_label));
    }

    private void frameOptions() {
        stopPlayback();
        ProjectStore.Frame frame = frames.get(selected);
        new AlertDialog.Builder(this).setTitle(UiKit.dayLabel(frame.day()))
                .setItems(new String[]{"Move to date", "Use as baseplate", "Choose face", "Delete photo"},
                        (dialog, which) -> {
                            if (which == 0) moveToDate(frame);
                            else if (which == 1) openFrameBaseplate(frame, "timeline");
                            else if (which == 2) chooseFrameFace(frame, this::showTimeline);
                            else confirmDeleteFrame(frame, this::showTimeline);
                        }).show();
    }

    void confirmDeleteFrame(ProjectStore.Frame frame, Runnable afterDelete) {
        boolean isBaseplate = snapshot.reference() != null && snapshot.reference().id().equals(frame.id());
        int totalRemaining = Math.max(0, snapshot.frames().size() - 1);
        new AlertDialog.Builder(this)
                .setTitle("Delete photo?")
                .setMessage("Remove the photo for " + UiKit.dayLabel(frame.day())
                        + " from your timeline? You can undo right after.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> runCancellable("Deleting photo",
                        isBaseplate && totalRemaining > 0 ? "Re-aligning remaining photos…" : "Saving…",
                        cancelled -> {
                            store.deleteFrame(frame, count -> {
                                if (isBaseplate && totalRemaining > 0) {
                                    progress("Aligned " + count + " of " + totalRemaining + " photos…");
                                }
                            }, cancelled);
                            return store.snapshot();
                        }, updated -> {
                            snapshot = updated;
                            session.evictPreviews();
                            selected = Math.max(0, Math.min(selected, snapshot.frames().size() - 1));
                            notice = "Photo removed";
                            afterDelete.run();
                        }, error -> {
                            afterDelete.run();
                            if (!(error instanceof CancellationException)) showError(error);
                        }))
                .show();
    }

    private LocalDate today() {
        return ProjectDay.of(LocalDateTime.now(), snapshot.dayStart());
    }

    // --- Navigation to screen controllers ---

    void showSettings() {
        settingsController.show(openPage("settings"));
    }

    void showCompare() {
        if (frames.size() < 2) return;
        new CompareController(this, frames).show(openPage("compare"), selected);
    }

    void showExport() {
        if (snapshot.frames().isEmpty()) return;
        exportController.show(openPage("export"));
    }

    private void openEditor() {
        ProjectSession.EditorState editorState = session.editorState();
        editorState.draftOrder = new ArrayList<>(snapshot.frames());
        editorState.position = Math.min(selected, editorState.draftOrder.size() - 1);
        showEditor();
    }

    void showEditor() {
        ProjectSession.EditorState editorState = session.editorState();
        if (editorState.draftOrder.isEmpty()) {
            showTimeline();
            return;
        }
        LinearLayout page = openPage("editor");
        editorController = new TimelineEditorController(this, editorState.draftOrder, editorState.position);
        editorController.show(page);
    }

    void moveToDate(ProjectStore.Frame frame) {
        pickDate(frame.day(), day -> {
            ProjectStore.Frame existing = existingFrame(day);
            if (existing != null && existing.id().equals(frame.id())) return;
            Runnable move = () -> updateProject("Moving photo", () -> store.moveToDate(frame, day), () -> {
                selectDay(day);
                showTimeline();
            });
            new AlertDialog.Builder(this).setTitle(existing == null ? "Move photo?" : "Swap photos?")
                    .setMessage(existing == null ? "Move this photo to " + UiKit.dayLabel(day) + "?"
                            : "Swap the photos for " + UiKit.dayLabel(frame.day()) + " and " + UiKit.dayLabel(day) + "?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(existing == null ? "Move" : "Swap", (dialog, which) -> move.run()).show();
        });
    }

    // --- Camera batch capture & conflict protection ---

    private void startBatch() {
        clearBatch();
        notice = null;
        session.batchState().day = today();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA);
        } else {
            showCamera(null);
        }
    }

    private void showCamera(String cue) {
        ProjectSession.BatchState batchState = session.batchState();
        batchState.lastCue = cue;
        if (batchState.day == null) batchState.day = today();
        openPage("camera");
        UiKit.bar(this, root, "Today’s batch", this::leaveCamera, null, null, null);

        FrameLayout stage = new FrameLayout(this);
        CameraGuideView.AspectFrameLayout viewfinder = new CameraGuideView.AspectFrameLayout(this, 3f / 4f);
        viewfinder.setBackground(UiKit.background(this, UiKit.PANEL, 24, UiKit.BORDER));
        viewfinder.setClipToOutline(true);

        PreviewView preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        viewfinder.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        CameraGuideView guide = new CameraGuideView(this, snapshot.alignment());
        viewfinder.addView(guide, new FrameLayout.LayoutParams(-1, -1));

        shutterFlash = new View(this);
        shutterFlash.setBackgroundColor(Color.WHITE);
        shutterFlash.setAlpha(0f);
        shutterFlash.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        viewfinder.addView(shutterFlash, new FrameLayout.LayoutParams(-1, -1));

        if (snapshot.reference() != null) {
            int generation = pageGeneration;
            session.loadPreviewAsync(snapshot.previewFile(snapshot.reference()),
                    () -> !isDestroyed() && pageGeneration == generation,
                    bundle -> {
                        if (bundle != null) guide.setReferenceBitmap(bundle.preview());
                    });
            Button overlay = UiKit.button(this, getString(R.string.hide_reference), false, () -> {});
            overlay.setOnClickListener(view -> {
                guide.setShowReference(!guide.isShowingReference());
                overlay.setText(getString(guide.isShowingReference()
                        ? R.string.hide_reference : R.string.show_reference));
            });
            FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(-2, UiKit.dp(this, 40),
                    Gravity.TOP | Gravity.END);
            overlayParams.setMargins(0, UiKit.dp(this, 12), UiKit.dp(this, 12), 0);
            viewfinder.addView(overlay, overlayParams);
        }
        stage.addView(viewfinder, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView hint = UiKit.text(this,
                cue == null ? "Match your eyes to the guide and look straight ahead." : cue,
                15, cue == null ? UiKit.MUTED : UiKit.ACCENT);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, UiKit.dp(this, 10), 0, 0);
        root.addView(hint);

        LinearLayout controls = UiKit.line(this);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        batchThumb = new ImageView(this);
        batchThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        batchThumb.setBackground(UiKit.background(this, UiKit.PANEL, 12, UiKit.BORDER));
        batchThumb.setClipToOutline(true);
        batchThumb.setContentDescription("Review shots");
        batchThumb.setOnClickListener(view -> chooseBatchWinner(true));
        updateBatchThumb();
        controls.addView(batchThumb, new LinearLayout.LayoutParams(UiKit.dp(this, 52), UiKit.dp(this, 52)));

        LinearLayout captureColumn = UiKit.column(this);
        captureColumn.setGravity(Gravity.CENTER);
        shutter = UiKit.iconButton(this, R.drawable.ic_shutter, "Take selfie", true, 40, this::takeShot);
        shutter.setEnabled(false);
        captureColumn.addView(shutter, new LinearLayout.LayoutParams(UiKit.dp(this, 68), UiKit.dp(this, 68)));
        photoCount = UiKit.text(this, shotCountWithSuggestion(), 13, UiKit.MUTED);
        photoCount.setGravity(Gravity.CENTER);
        photoCount.setPadding(0, UiKit.dp(this, 4), 0, 0);
        photoCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        captureColumn.addView(photoCount);
        controls.addView(captureColumn, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(new View(this), new LinearLayout.LayoutParams(UiKit.dp(this, 52), 1));
        LinearLayout.LayoutParams captureParams = new LinearLayout.LayoutParams(-1, -2);
        captureParams.topMargin = UiKit.dp(this, 10);
        root.addView(controls, captureParams);
        finish = UiKit.addButton(this, root, "Finish batch", true, () -> chooseBatchWinner(false), 10);
        finish.setEnabled(!batchState.files.isEmpty());
        preview.post(() -> bindCamera(preview));
    }

    private void bindCamera(PreviewView view) {
        int generation = pageGeneration;
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            if (pageGeneration != generation || isDestroyed()) return;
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
                CameraSelector selector = cameraProvider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                        ? CameraSelector.DEFAULT_FRONT_CAMERA : CameraSelector.DEFAULT_BACK_CAMERA;
                cameraProvider.bindToLifecycle(this, selector, preview, camera);
                shutter.setEnabled(true);
            } catch (Exception error) {
                camera = null;
                message("No camera is available on this device. You can still import photos.");
            }
        }, ContextCompat.getMainExecutor(this));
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
        File file = store.newDraft();
        int generation = pageGeneration;
        ImageCapture.Metadata metadata = new ImageCapture.Metadata();
        ImageCapture.OutputFileOptions output = new ImageCapture.OutputFileOptions.Builder(file)
                .setMetadata(metadata).build();
        camera.takePicture(output, ContextCompat.getMainExecutor(this), new ImageCapture.OnImageSavedCallback() {
            @Override public void onImageSaved(ImageCapture.OutputFileResults result) {
                if (pageGeneration != generation || isDestroyed()) {
                    file.delete();
                    return;
                }
                shooting = false;
                session.batchState().files.add(file);
                photoCount.setText(shotCountWithSuggestion());
                updateBatchThumb();
                shutter.setEnabled(true);
                finish.setEnabled(true);
            }

            @Override public void onError(ImageCaptureException error) {
                file.delete();
                if (pageGeneration != generation || isDestroyed()) return;
                shooting = false;
                shutter.setEnabled(camera != null);
                finish.setEnabled(!session.batchState().files.isEmpty());
                message("Couldn’t take that photo. Try again.");
            }
        });
    }

    private String shotCount() {
        int size = session.batchState().files.size();
        return size + (size == 1 ? " photo" : " photos");
    }

    private String shotCountWithSuggestion() {
        String history = getPreferences(MODE_PRIVATE).getString(BATCH_SHOT_HISTORY, "[]");
        return getString(R.string.batch_shot_suggestion,
                session.batchState().files.size(), BatchShotAdvice.suggest(history));
    }

    private void updateBatchThumb() {
        List<File> files = session.batchState().files;
        batchThumb.setEnabled(!files.isEmpty());
        if (files.isEmpty()) {
            batchThumb.setImageDrawable(null);
            return;
        }
        File latest = files.get(files.size() - 1);
        int generation = pageGeneration;
        session.decodePool().execute(() -> {
            Bitmap thumb = null;
            try {
                thumb = PhotoEngine.decode(latest, 160);
            } catch (IOException ignored) {}
            Bitmap result = thumb;
            main.post(() -> {
                if (!isDestroyed() && pageGeneration == generation) {
                    batchThumb.setImageBitmap(result);
                } else if (result != null) {
                    result.recycle();
                }
            });
        });
    }

    private void leaveCamera() {
        if (shooting) return;
        if (session.batchState().files.isEmpty()) {
            showTimeline();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Leave this batch?")
                .setNegativeButton("Keep shooting", null)
                .setPositiveButton("Discard batch", (dialog, which) -> {
                    clearBatch();
                    showTimeline();
                }).show();
    }

    private void chooseBatchWinner(boolean review) {
        ProjectSession.BatchState batchState = session.batchState();
        if (batchState.files.isEmpty() || shooting) return;
        List<File> submitted = List.copyOf(batchState.files);
        PhotoEngine.Pose reference = snapshot.reference() == null ? null : snapshot.reference().pose();
        PhotoEngine.Pose target = snapshot.alignment();
        runCancellable("Picking today’s photo", "Checking " + shotCount() + "…", cancelled -> {
            List<PhotoEngine.Choice> ranked = new ArrayList<>();
            try (PhotoEngine.Detector detector = PhotoEngine.detector(this)) {
                for (File file : submitted) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("Cancelled");
                    PhotoEngine.Pose pose;
                    try {
                        pose = PhotoEngine.analyze(file, detector);
                    } catch (IOException unreadableShot) {
                        continue;
                    }
                    ranked.add(PhotoEngine.score(file, pose, reference, target));
                }
            }
            ranked.sort(PhotoEngine.bestFirst(PhotoEngine.Choice::score));
            if (ranked.isEmpty()) throw new IOException("Couldn’t read the photos in this batch.");
            return ranked;
        }, ranked -> {
            batchState.choices = ranked;
            PhotoEngine.Choice best = ranked.get(0);
            batchState.confirmWinner = ranked.size() > 1
                    && (PhotoEngine.needsWinnerConfirmation(best, ranked.get(1)) || best.needsBaseplateUpgrade());
            if (review) showChoices(null);
            else if (best.cue() == null && !batchState.confirmWinner) reviewBatchChoice(best);
            else showChoices(best.cue());
        }, error -> {
            showCamera(null);
            if (!(error instanceof CancellationException)) showError(error);
        });
    }

    private void reviewBatchChoice(PhotoEngine.Choice choice) {
        ProjectSession.BatchState batchState = session.batchState();
        batchState.reviewingChoice = choice;
        LocalDate day = batchState.day != null ? batchState.day : today();
        LinearLayout page = openPage("batchAlignment");
        new AlignmentReviewController(this,
                List.of(new AlignmentReviewController.Candidate(choice.file(), choice.pose(), day)),
                () -> showChoices(null), "Choose another shot", "Save to timeline",
                () -> saveOrConfirmCapture(choice, day), null, null, null).show(page, 0);
    }

    private void saveOrConfirmCapture(PhotoEngine.Choice choice, LocalDate day) {
        ProjectStore.Frame existing = existingFrame(day);
        if (existing != null) {
            showCaptureConflict(choice, day, existing);
        } else {
            saveChoice(choice, day);
        }
    }

    private void showCaptureConflict(PhotoEngine.Choice choice, LocalDate day, ProjectStore.Frame existing) {
        ProjectSession.BatchState batchState = session.batchState();
        batchState.reviewingChoice = choice;
        batchState.conflictDay = day;
        openPage("captureConflict");
        UiKit.bar(this, root, "Replace saved photo?", () -> reviewBatchChoice(choice), null, null, null);
        root.addView(UiKit.text(this,
                "There’s already a saved photo for " + UiKit.dayLabel(day)
                        + ". Keep it, save this shot to another date, or replace it (undoable).",
                15, UiKit.MUTED));

        LinearLayout compareLabels = UiKit.line(this);
        compareLabels.setPadding(0, UiKit.dp(this, 10), 0, UiKit.dp(this, 6));
        compareLabels.addView(UiKit.text(this, "Saved photo", 13, UiKit.MUTED),
                new LinearLayout.LayoutParams(0, -2, 1));
        compareLabels.addView(UiKit.text(this, "New capture", 13, UiKit.MUTED),
                new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(compareLabels);

        LinearLayout previewRow = UiKit.line(this);
        previewRow.setBaselineAligned(false);
        ImageView currentView = UiKit.imagePanel(this);
        currentView.setContentDescription("Existing photo for " + UiKit.dayLabel(day));
        int generation = pageGeneration;
        session.loadPreviewAsync(snapshot.previewFile(existing),
                () -> !isDestroyed() && pageGeneration == generation,
                bundle -> {
                    if (bundle != null) currentView.setImageBitmap(bundle.preview());
                });
        LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1);
        left.rightMargin = UiKit.dp(this, 6);
        previewRow.addView(currentView, left);

        ImageView candidateView = UiKit.imagePanel(this);
        showRendered(candidateView, choice.file(), choice.pose());
        candidateView.setContentDescription("Captured photo for " + UiKit.dayLabel(day));
        previewRow.addView(candidateView, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(previewRow, new LinearLayout.LayoutParams(-1, 0, 1));

        // Safe default: keep the existing saved photo.
        UiKit.addButton(this, root, "Keep existing photo", true, () -> {
            clearBatch();
            showTimeline();
        }, 12);
        UiKit.addButton(this, root, "Save to another date", false, () -> pickDate(day, chosenDate ->
                saveOrConfirmCapture(choice, chosenDate)), 8);
        UiKit.addButton(this, root, "Replace photo", false, () -> saveChoice(choice, day), 8);
    }

    private void saveChoice(PhotoEngine.Choice choice, LocalDate day) {
        ProjectSession.BatchState batchState = session.batchState();
        List<File> submitted = List.copyOf(batchState.files);
        boolean copyToGallery = copyCapturesToGallery();
        run("Saving photo", "Aligning the selected shot…", () -> {
            ProjectStore.Candidate candidate = ProjectStore.candidate(choice.file(), "Captured photo", day, choice.pose());
            store.save(List.of(new ProjectStore.Selection(candidate, day)), count -> {});
            if (choice.pose() != null) {
                var preferences = getPreferences(MODE_PRIVATE);
                int pickedShot = submitted.indexOf(choice.file()) + 1;
                String history = preferences.getString(BATCH_SHOT_HISTORY, "[]");
                preferences.edit().putString(BATCH_SHOT_HISTORY, BatchShotAdvice.record(history, pickedShot)).apply();
            }
            ProjectStore.discardDrafts(submitted);
            ProjectStore.Snapshot updated = store.snapshot();
            ProjectStore.Frame winner = updated.frames().stream()
                    .filter(frame -> frame.day().equals(day)).findFirst().orElseThrow();
            if (!copyToGallery) {
                return new BatchSave(updated, false, false);
            }
            progress("Saving the original to your gallery…");
            try {
                GalleryExport.save(getContentResolver(), updated.originalFile(winner), winner);
                return new BatchSave(updated, true, true);
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("Facelapse", "Couldn’t save the winning photo to the gallery", error);
                return new BatchSave(updated, true, false);
            }
        }, saved -> {
            snapshot = saved.snapshot();
            session.evictPreviews();
            batchState.files.clear();
            batchState.choices = List.of();
            batchState.confirmWinner = false;
            batchState.reviewingChoice = null;
            batchState.conflictDay = null;
            selectDay(day);
            showSaved(saved.galleryRequested(), saved.gallerySaved());
        }, error -> {
            showChoices("Couldn’t save the photo. You can try again.");
            showError(error);
        });
    }

    private void showSaved(boolean galleryRequested, boolean gallerySaved) {
        openPage("saved");
        ProjectStore.Frame frame = snapshot.frames().get(selected);
        String heading = frame.day().equals(today()) ? "Saved for today" : "Saved for " + UiKit.dayLabel(frame.day());
        UiKit.bar(this, root, heading, this::showTimeline, null, null, null);
        ImageView image = UiKit.imagePanel(this);
        image.setContentDescription("The photo saved for " + UiKit.dayLabel(frame.day()));
        int generation = pageGeneration;
        session.loadPreviewAsync(snapshot.previewFile(frame),
                () -> !isDestroyed() && pageGeneration == generation,
                bundle -> {
                    if (bundle != null) image.setImageBitmap(bundle.preview());
                });
        root.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
        String galleryStatus = !galleryRequested ? "Saved to timeline"
                : gallerySaved ? "Original saved to gallery" : "Gallery copy couldn’t be saved";
        TextView label = UiKit.text(this, UiKit.dayLabel(frame.day()) + " · " + galleryStatus, 15, UiKit.MUTED);
        label.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 10), 0, 0);
        root.addView(label);
        UiKit.addButton(this, root, "View timeline", true, this::showTimeline, 14);
        if (galleryRequested && !gallerySaved) {
            UiKit.addButton(this, root, "Retry gallery save", false, () -> retryGallerySave(frame), 8);
        }
    }

    private void retryGallerySave(ProjectStore.Frame frame) {
        run("Saving to gallery", "Copying the full-resolution photo…", () ->
                        GalleryExport.save(getContentResolver(), snapshot.originalFile(frame), frame),
                result -> showSaved(true, true), error -> {
                    showSaved(true, false);
                    showError(error);
                });
    }

    private void showChoices(String cue) {
        ProjectSession.BatchState batchState = session.batchState();
        batchState.lastCue = cue;
        openPage("choices");
        boolean noBaseplate = snapshot.reference() == null;
        String heading = noBaseplate ? "Choose your first photo"
                : batchState.confirmWinner ? "Confirm today’s photo"
                : cue == null ? "Choose a photo" : "Try another shot";
        UiKit.bar(this, root, heading, () -> showCamera(cue), null, null, null);
        String prompt = noBaseplate && cue == null
                ? "Your first saved photo becomes your framing guide."
                : batchState.confirmWinner && cue == null
                ? "The top shots scored closely. Choose which photo to save."
                : cue;
        if (prompt != null) {
            TextView hint = UiKit.text(this, prompt, 17, UiKit.ACCENT);
            hint.setPadding(0, 0, 0, UiKit.dp(this, 10));
            root.addView(hint);
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = UiKit.column(this);
        scroll.addView(list);
        for (int i = 0; i < batchState.choices.size(); i++) {
            PhotoEngine.Choice choice = batchState.choices.get(i);
            int number = batchState.files.indexOf(choice.file()) + 1;
            String prefix = i == 0 && choice.cue() == null
                    ? (choice.unreferenced() ? "Recommended · " : "Best match · ") : "";
            String label = prefix + "Shot " + number + (choice.cue() != null ? " · " + choice.cue() : "");
            addPhotoRow(list, choice.file(), choice.pose(), label, "Review", () -> reviewBatchChoice(choice));
            if (choice.pose() == null) {
                list.addView(UiKit.button(this, "Choose face in shot " + number, false, () -> chooseFace(
                        choice.file(), snapshot.alignment(), false, () -> showChoices(cue), selectedPose -> {
                            PhotoEngine.Pose reference = snapshot.reference() == null
                                    ? null : snapshot.reference().pose();
                            List<PhotoEngine.Choice> updated = new ArrayList<>(batchState.choices);
                            int idx = updated.indexOf(choice);
                            if (idx >= 0) {
                                updated.set(idx, PhotoEngine.score(choice.file(), selectedPose, reference,
                                        snapshot.alignment()));
                                updated.sort(PhotoEngine.bestFirst(PhotoEngine.Choice::score));
                                batchState.choices = updated;
                                PhotoEngine.Choice top = updated.get(0);
                                batchState.confirmWinner = updated.size() > 1
                                        && (PhotoEngine.needsWinnerConfirmation(top, updated.get(1))
                                        || top.needsBaseplateUpgrade());
                            }
                            showChoices(batchState.choices.get(0).cue());
                        })));
            }
        }
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        UiKit.addButton(this, root, "Keep shooting", true, () -> showCamera(cue), 10);
    }

    private void pickDocuments() {
        stopPlayback();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/zip",
                "application/x-zip-compressed"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        documentPicker.launch(intent);
    }

    ProjectStore.Frame existingFrame(LocalDate date) {
        if (date == null || snapshot == null) return null;
        for (ProjectStore.Frame frame : snapshot.frames()) if (frame.day().equals(date)) return frame;
        return null;
    }

    void selectDay(LocalDate day) {
        List<ProjectStore.Frame> updated = snapshot.frames();
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).day().equals(day)) {
                selected = i;
                return;
            }
        }
        selected = Math.max(0, updated.size() - 1);
    }

    // --- Date & undated-sequence pickers (supports mixed timelines) ---

    void pickTimelineDay(LocalDate initial, Consumer<LocalDate> selection) {
        boolean hasDated = false;
        boolean hasUndated = false;
        for (ProjectStore.Frame frame : snapshot.frames()) {
            if (ProjectDay.isOrdered(frame.day())) hasUndated = true;
            else hasDated = true;
        }
        if (hasDated && hasUndated) {
            new AlertDialog.Builder(this)
                    .setTitle("Choose how to select")
                    .setItems(new String[]{"Calendar date", "Undated frame number"}, (d, which) -> {
                        if (which == 0) pickDate(ProjectDay.isOrdered(initial) ? LocalDate.now() : initial, selection);
                        else pickSequencePosition(initial, selection);
                    }).show();
        } else if (hasUndated) {
            pickSequencePosition(initial, selection);
        } else {
            pickDate(initial, selection);
        }
    }

    private void pickSequencePosition(LocalDate initial, Consumer<LocalDate> selection) {
        int maxPos = 1;
        for (ProjectStore.Frame frame : snapshot.frames()) {
            if (ProjectDay.isOrdered(frame.day())) {
                maxPos = Math.max(maxPos, ProjectDay.position(frame.day()));
            }
        }
        int currentPos = ProjectDay.isOrdered(initial)
                ? Math.max(1, Math.min(maxPos, ProjectDay.position(initial))) : 1;
        NumberPicker picker = new NumberPicker(this);
        picker.setMinValue(1);
        picker.setMaxValue(maxPos);
        picker.setValue(currentPos);
        picker.setWrapSelectorWheel(false);
        picker.setFormatter(value -> "Undated · " + value);
        new AlertDialog.Builder(this)
                .setTitle("Choose frame number")
                .setView(picker)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Select", (d, w) -> selection.accept(ProjectDay.ordered(picker.getValue())))
                .show();
    }

    void pickDate(LocalDate initial, Consumer<LocalDate> selection) {
        if (ProjectDay.isOrdered(initial)) initial = LocalDate.now();
        DatePickerDialog picker = new DatePickerDialog(this, (view, year, month, day) ->
                selection.accept(LocalDate.of(year, month + 1, day)),
                initial.getYear(), initial.getMonthValue() - 1, initial.getDayOfMonth());
        picker.show();
    }

    // --- Face selection & baseplate helpers ---

    void openFrameBaseplate(ProjectStore.Frame frame, String returnScreen) {
        Runnable back = "editor".equals(returnScreen) ? this::showEditor
                : "timeline".equals(returnScreen) ? this::showTimeline : this::showSettings;
        if (frame.pose() != null && (frame.pose().anchors() != null || !PhotoEngine.usesHermes(this))) {
            settingsController.previewBaseplate(frame, null, returnScreen);
        } else {
            File source = snapshot.originalFile(frame);
            chooseFace(source, null, true, back, selectedPose -> settingsController.previewBaseplate(null,
                    new ProjectStore.Candidate(source, "", frame.day(), frame.digest(), selectedPose, false, false),
                    returnScreen));
        }
    }

    void chooseFrameFace(ProjectStore.Frame frame, Runnable returnTo) {
        chooseFace(snapshot.originalFile(frame), snapshot.alignment(), false, returnTo,
                selectedPose -> saveFrameFace(frame, selectedPose, returnTo));
    }

    void saveFrameFace(ProjectStore.Frame frame, PhotoEngine.Pose pose, Runnable returnTo) {
        boolean isBaseplate = snapshot.reference() != null && snapshot.reference().id().equals(frame.id())
                && snapshot.framed();
        int total = snapshot.frames().size();
        runCancellable("Updating face",
                isBaseplate ? "Re-aligning timeline with updated baseplate…" : "Saving the new crop…",
                cancelled -> {
                    store.selectFace(frame, pose, count -> {
                        if (isBaseplate) progress("Aligned " + count + " of " + total + " photos…");
                    }, cancelled);
                    return store.snapshot();
                }, updated -> {
                    snapshot = updated;
                    session.evictPreviews();
                    selectDay(frame.day());
                    ProjectStore.Frame replacement = updated.frames().get(selected);
                    List<ProjectStore.Frame> draftOrder = session.editorState().draftOrder;
                    int position = draftOrder.indexOf(frame);
                    if (position >= 0) draftOrder.set(position, replacement);
                    returnTo.run();
                }, error -> {
                    returnTo.run();
                    if (!(error instanceof CancellationException)) showError(error);
                });
    }

    void chooseFace(File file, PhotoEngine.Pose target, boolean isBaseplate,
                    Runnable returnTo, Consumer<PhotoEngine.Pose> complete) {
        runCancellable("Choose face", "Finding faces with visible eyes…", cancelled -> {
            try (PhotoEngine.Detector detector = PhotoEngine.detector(this)) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Cancelled");
                PhotoEngine.DetectionWithBitmap result = PhotoEngine.detectWithBitmap(file, detector, 540);
                List<PhotoEngine.DetectedFace> faces = PhotoEngine.selectableFaces(result.detection());
                Bitmap source = result.bitmap();
                try {
                    if (faces.isEmpty()) throw new IOException("No face has two usable eye landmarks.");
                    List<FaceOption> options = new ArrayList<>();
                    for (PhotoEngine.DetectedFace face : faces) {
                        float[] bounds = face.bounds();
                        int width = source.getWidth();
                        int height = source.getHeight();
                        int left = Math.max(0, Math.min(width - 1, (int) (bounds[0] * width)));
                        int top = Math.max(0, Math.min(height - 1, (int) (bounds[1] * height)));
                        int right = Math.min(width, Math.max(left + 1, (int) Math.ceil(bounds[2] * width)));
                        int bottom = Math.min(height, Math.max(top + 1, (int) Math.ceil(bounds[3] * height)));
                        options.add(new FaceOption(face.pose(), Bitmap.createBitmap(source, left, top,
                                right - left, bottom - top)));
                    }
                    return options;
                } finally {
                    source.recycle();
                }
            }
        }, options -> {
            returnTo.run();
            showFacePicker(file, target, isBaseplate, options, complete);
        }, error -> {
            returnTo.run();
            if (!(error instanceof CancellationException)) showError(error);
        });
    }

    private void showFacePicker(File file, PhotoEngine.Pose target, boolean isBaseplate,
                                List<FaceOption> options, Consumer<PhotoEngine.Pose> complete) {
        LinearLayout content = UiKit.column(this);
        content.setPadding(UiKit.dp(this, 16), 0, UiKit.dp(this, 16), 0);
        ImageView preview = UiKit.imagePanel(this);
        preview.setContentDescription("Aligned crop preview");
        content.addView(preview, new LinearLayout.LayoutParams(-1, UiKit.dp(this, 220)));
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        LinearLayout faces = UiKit.line(this);
        scroll.addView(faces);
        content.addView(scroll);

        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Choose face to align").setView(content)
                .setNegativeButton("Cancel", null).setPositiveButton("Use face", null).create();
        FaceOption[] selection = {options.get(0)};
        List<ImageView> faceViews = new ArrayList<>();
        Consumer<FaceOption> update = option -> {
            selection[0] = option;
            for (int index = 0; index < faceViews.size(); index++) {
                ImageView thumbnail = faceViews.get(index);
                boolean active = options.get(index) == option;
                thumbnail.setSelected(active);
                thumbnail.setBackground(UiKit.background(this, UiKit.PANEL, 10, active ? UiKit.ACCENT : UiKit.BORDER));
            }
            showRendered(preview, file, option.pose(), isBaseplate ? option.pose() : target);
        };
        for (FaceOption option : options) {
            ImageView thumbnail = UiKit.imagePanel(this);
            faceViews.add(thumbnail);
            thumbnail.setContentDescription("Face " + faceViews.size());
            thumbnail.setImageBitmap(option.thumbnail());
            int pad = UiKit.dp(this, 3);
            thumbnail.setPadding(pad, pad, pad, pad);
            thumbnail.setOnClickListener(view -> update.accept(option));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(UiKit.dp(this, 72), UiKit.dp(this, 72));
            params.setMargins(0, UiKit.dp(this, 8), UiKit.dp(this, 8), 0);
            faces.addView(thumbnail, params);
        }
        dialog.show();
        update.accept(selection[0]);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            dialog.dismiss();
            complete.accept(selection[0].pose());
        });
    }

    // --- Shared rendering & lifecycle-safe job runner ---

    void addPhotoRow(LinearLayout list, File filename, PhotoEngine.Pose pose,
                     String description, String action, Runnable click) {
        LinearLayout row = UiKit.line(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(UiKit.background(this, UiKit.PANEL, 18, UiKit.BORDER));
        int pad = UiKit.dp(this, 8);
        row.setPadding(pad, pad, pad, pad);
        ImageView photo = UiKit.imagePanel(this);
        showRendered(photo, filename, pose);
        photo.setContentDescription(description);
        row.addView(photo, new LinearLayout.LayoutParams(UiKit.dp(this, 58), UiKit.dp(this, 76)));
        TextView label = UiKit.text(this, description, 15, UiKit.INK);
        label.setPadding(UiKit.dp(this, 10), 0, UiKit.dp(this, 6), 0);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(UiKit.button(this, action, false, click), new LinearLayout.LayoutParams(-2, UiKit.dp(this, 44)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = UiKit.dp(this, 8);
        list.addView(row, params);
    }

    void showRendered(ImageView image, File file, PhotoEngine.Pose pose) {
        showRendered(image, file, pose, snapshot == null ? null : snapshot.alignment());
    }

    void showRendered(ImageView image, File file, PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        int generation = pageGeneration;
        int viewToken = renderTokenCounter.incrementAndGet();
        image.setTag(viewToken);
        session.decodePool().execute(() -> {
            try {
                Bitmap bitmap = PhotoEngine.render(file, pose, target, 270, 360, 1100);
                main.post(() -> {
                    if (pageGeneration == generation && !isDestroyed()
                            && Integer.valueOf(viewToken).equals(image.getTag())) {
                        image.setImageBitmap(bitmap);
                    } else {
                        bitmap.recycle();
                    }
                });
            } catch (IOException unreadable) {
                android.util.Log.w("Facelapse", "Preview unavailable", unreadable);
            }
        });
    }

    void updateProject(String title, ProjectEdit edit, Runnable done) {
        run(title, "Saving…", () -> {
            edit.apply();
            return store.snapshot();
        }, updated -> {
            snapshot = updated;
            notice = null;
            done.run();
        });
    }

    <T> void run(String title, String status, Callable<T> operation, Consumer<T> complete) {
        run(title, status, operation, complete, error -> {
            showTimeline();
            showError(error);
        });
    }

    <T> void run(String title, String status, Callable<T> operation, Consumer<T> complete,
                 Consumer<Exception> failure) {
        executeJob(title, status, false, cancelled -> operation.call(), complete, failure);
    }

    <T> void runCancellable(String title, String status, CancellableTask<T> operation,
                            Consumer<T> complete, Consumer<Exception> failure) {
        executeJob(title, status, true, operation, complete, failure);
    }

    private <T> void executeJob(String title, String status, boolean cancellable,
                                CancellableTask<T> operation, Consumer<T> complete,
                                Consumer<Exception> failure) {
        ProjectSession.ActiveJob<T> job = new ProjectSession.ActiveJob<>(
                title, status, cancellable,
                (live, result) -> {
                    if (live == this) complete.accept(result);
                    else live.onRetainedJobCompleted(result);
                },
                (live, error) -> {
                    if (live == this) failure.accept(error);
                    else live.onRetainedJobFailed(error);
                });
        session.setActiveJob(job);
        showBusyScreen(job);

        session.projectWriter().submit(() -> {
            try {
                T result = operation.run(job::isCancelled);
                job.result = result;
                job.finished = true;
            } catch (Exception error) {
                if (!(error instanceof CancellationException)) {
                    android.util.Log.e("Facelapse", title, error);
                }
                job.error = error;
                job.finished = true;
            }
            main.post(() -> {
                MainActivity live = session.attachedActivity();
                if (live != null) live.deliverJobIfAttached(job);
            });
        });
    }

    private void onRetainedJobCompleted(Object result) {
        try {
            store = session.openStore();
            snapshot = store.snapshot();
        } catch (Exception ignored) {}
        session.evictPreviews();
        if (result instanceof ProjectStore.Snapshot updated) {
            snapshot = updated;
        } else if (result instanceof ProjectBackup.RestoreResult restored) {
            onBackupRestored(restored);
            return;
        }
        resumeRetainedScreen();
    }

    private void onRetainedJobFailed(Exception error) {
        try {
            store = session.openStore();
            snapshot = store.snapshot();
        } catch (Exception ignored) {}
        resumeRetainedScreen();
        if (!(error instanceof CancellationException)) showError(error);
    }

    private <T> void reattachActiveJob(ProjectSession.ActiveJob<T> job) {
        try {
            store = session.openStore();
            snapshot = store.snapshot();
        } catch (Exception ignored) {}
        if (job.finished) {
            deliverJobIfAttached(job);
            return;
        }
        showBusyScreen(job);
    }

    private void showBusyScreen(ProjectSession.ActiveJob<?> job) {
        busy = true;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        openPage("busy");
        UiKit.bar(this, root, job.title, null, null, null, null);
        LinearLayout panel = UiKit.card(this);
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(UiKit.ACCENT));
        panel.addView(spinner, new LinearLayout.LayoutParams(UiKit.dp(this, 32), UiKit.dp(this, 32)));
        progressText = UiKit.text(this, job.status, 16, UiKit.MUTED);
        progressText.setPadding(0, UiKit.dp(this, 14), 0, 0);
        panel.addView(progressText);
        root.addView(panel);
        if (job.cancellable) {
            cancelJobButton = UiKit.addButton(this, root, "Cancel", false, this::requestCancelActiveJob, 14);
            if (job.isCancelled()) {
                cancelJobButton.setEnabled(false);
                progressText.setText(getString(R.string.cancelling));
            }
        } else {
            cancelJobButton = null;
        }
    }

    private <T> void deliverJobIfAttached(ProjectSession.ActiveJob<T> job) {
        if (isDestroyed() || isFinishing()) return;
        session.clearActiveJob(job);
        finishBusy();
        if (job.error != null) {
            if (job.onFailure != null) job.onFailure.accept(this, job.error);
        } else {
            if (job.onComplete != null) job.onComplete.accept(this, job.result);
        }
    }

    private void requestCancelActiveJob() {
        ProjectSession.ActiveJob<?> job = session.activeJob();
        if (job != null && job.requestCancel()) {
            job.status = getString(R.string.cancelling);
            if (progressText != null) progressText.setText(getString(R.string.cancelling));
            if (cancelJobButton != null) cancelJobButton.setEnabled(false);
        }
    }

    private void finishBusy() {
        busy = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    void progress(String status) {
        ProjectSession.ActiveJob<?> job = session.activeJob();
        if (job != null) job.status = status;
        main.post(() -> {
            if (busy && !isDestroyed() && progressText != null) progressText.setText(status);
        });
    }

    void showError(Exception error) {
        String detail = error.getLocalizedMessage();
        if (detail == null || detail.isBlank() || detail.startsWith("java.") || detail.contains(getPackageName())) {
            detail = "Try again. Your saved timeline is still available.";
        }
        new AlertDialog.Builder(this).setTitle("Couldn’t finish").setMessage(detail)
                .setPositiveButton("OK", null).show();
    }

    void message(String value) {
        new AlertDialog.Builder(this).setMessage(value).setPositiveButton("OK", null).show();
    }

    LinearLayout openPage(String name) {
        if (screen.equals("camera") && cameraProvider != null) {
            cameraProvider.unbindAll();
            camera = null;
        }
        if (editorController != null && !name.equals("editor")) {
            editorController.dispose();
            editorController = null;
        }
        stopPlayback();
        screen = name;
        if (!name.equals("busy") && !name.equals("unavailable")) {
            session.setActiveScreen(name);
        }
        pageGeneration++;
        root = UiKit.column(this);
        root.setBackgroundColor(UiKit.BACKGROUND);
        root.setPadding(UiKit.dp(this, 20), UiKit.dp(this, 10), UiKit.dp(this, 20), UiKit.dp(this, 14));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(UiKit.dp(this, 20) + bars.left, UiKit.dp(this, 10) + bars.top,
                        UiKit.dp(this, 20) + bars.right, UiKit.dp(this, 14) + bars.bottom);
            } else {
                @SuppressWarnings("deprecation")
                int l = insets.getSystemWindowInsetLeft();
                @SuppressWarnings("deprecation")
                int t = insets.getSystemWindowInsetTop();
                @SuppressWarnings("deprecation")
                int r = insets.getSystemWindowInsetRight();
                @SuppressWarnings("deprecation")
                int b = insets.getSystemWindowInsetBottom();
                view.setPadding(UiKit.dp(this, 20) + l, UiKit.dp(this, 10) + t,
                        UiKit.dp(this, 20) + r, UiKit.dp(this, 14) + b);
            }
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
        return root;
    }

    private void clearBatch() {
        ProjectSession.BatchState bs = session.batchState();
        List<File> discarded = List.copyOf(bs.files);
        bs.files.clear();
        bs.choices = List.of();
        bs.confirmWinner = false;
        bs.reviewingChoice = null;
        bs.conflictDay = null;
        bs.lastCue = null;
        if (!discarded.isEmpty()) {
            session.decodePool().execute(() -> ProjectStore.discardDrafts(discarded));
        }
    }

    @Override protected void onStop() {
        stopPlayback();
        super.onStop();
    }

    @Override protected void onDestroy() {
        session.detachActivity(this);
        main.removeCallbacksAndMessages(null);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (editorController != null) {
            editorController.dispose();
            editorController = null;
        }
        // Only cancel jobs and discard temporary sessions when truly finishing (not rotating).
        if (!isChangingConfigurations() && isFinishing()) {
            ProjectSession.ActiveJob<?> job = session.activeJob();
            if (job != null) job.requestCancel();
            clearBatch();
            importController.clear();
            settingsController.clearBaseplate();
            exportController.clearRetryFile();
        }
        super.onDestroy();
    }
}
