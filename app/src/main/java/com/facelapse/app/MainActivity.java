package com.facelapse.app;

import android.Manifest;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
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
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.view.WindowCompat;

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
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class MainActivity extends ComponentActivity {
    private static final String PREF_GALLERY_COPY = "copyCapturesToGallery";

    @FunctionalInterface
    interface CancellableTask<T> {
        T run(BooleanSupplier cancelled) throws Exception;
    }

    @FunctionalInterface
    interface ProjectEdit {
        void apply() throws Exception;
    }

    private record FaceOption(PhotoEngine.Pose pose, Bitmap thumbnail) {}

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AtomicInteger renderTokenCounter = new AtomicInteger();

    private ProjectSession session;
    private ProjectStore store;
    private ProjectStore.Snapshot snapshot;
    private ExportController exportController;
    private SettingsController settingsController;
    private ImportController importController;
    private CameraBatchController cameraController;
    private TimelineEditorController editorController;
    private AlignmentAdjustController adjustController;

    private LinearLayout root;
    private String screen = "";
    private volatile int pageGeneration;
    private boolean busy;
    private TextView progressText;
    private Button cancelJobButton;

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
    private boolean draftsDismissed;

    private List<Uri> pendingImport = List.of();
    private Uri pendingVideoDestination;
    private Uri pendingBaseplate;
    private Uri pendingBackupExport;
    private Uri pendingBackupRestore;
    private Boolean pendingCameraPermissionResult;

    private final ActivityResultLauncher<String[]> baseplatePicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                if (snapshot == null) pendingBaseplate = uri;
                else settingsController.loadBaseplate(uri);
            });

    private final ActivityResultLauncher<PickVisualMediaRequest> baseplatePhotoPicker =
            registerForActivityResult(new ActivityResultContracts.PickVisualMedia(), uri -> {
                if (uri == null) return;
                if (snapshot == null) pendingBaseplate = uri;
                else settingsController.loadBaseplate(uri);
            });

    private final ActivityResultLauncher<PickVisualMediaRequest> photoPicker =
            registerForActivityResult(new ActivityResultContracts.PickMultipleVisualMedia(), uris -> {
                if (uris == null || uris.isEmpty()) return;
                LinkedHashSet<Uri> selectedUris = new LinkedHashSet<>();
                for (Uri uri : uris) {
                    if (uri != null) selectedUris.add(uri);
                }
                if (selectedUris.isEmpty()) return;
                if (snapshot == null) pendingImport = List.copyOf(selectedUris);
                else importController.scan(List.copyOf(selectedUris));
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
                if (snapshot == null) pendingCameraPermissionResult = allowed;
                else cameraController.onCameraPermissionResult(allowed);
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
        cameraController = new CameraBatchController(this, session.batchState());

        SharedPreferences preferences = getPreferences(MODE_PRIVATE);
        presentation = new TimelinePresentation(
                TimelinePresentation.readFraming(preferences.getString("timelineFraming", null)),
                preferences.getInt("timelineSpeed", TimelinePresentation.DEFAULT.speed()),
                new TimelineFraming(preferences.getInt("timelineZoom", TimelineFraming.DEFAULT.zoom()),
                        preferences.getInt("timelineX", 0), preferences.getInt("timelineY", 0)));
        if (state != null) {
            customizeOpen = state.getBoolean("customizeOpen");
            showFramingGrid = state.getBoolean("showFramingGrid");
            selected = state.getInt("selected", -1);
            draftsDismissed = state.getBoolean("draftsDismissed");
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
                    case "camera" -> cameraController.leaveCamera();
                    case "saved" -> showTimeline();
                    case "choices" -> cameraController.showCamera(null);
                    case "batchAlignment" -> cameraController.showChoices(null);
                    case "captureConflict" -> {
                        if (session.batchState().reviewingChoice != null) {
                            cameraController.reviewBatchChoice(session.batchState().reviewingChoice);
                        } else {
                            cameraController.showChoices(null);
                        }
                    }
                    case "importAlignment" -> importController.showImportSummary();
                    case "importReview", "importSummary" -> importController.confirmCancel();
                    case "baseplate" -> settingsController.returnFromBaseplate();
                    case "editor" -> {
                        if (editorController != null) editorController.confirmLeave(MainActivity::showTimeline);
                        else showTimeline();
                    }
                    case "adjustAlignment" -> {
                        if (adjustController != null) adjustController.cancel();
                        else showTimeline();
                    }
                    case "compare" -> {
                        session.compareState().reset();
                        showTimeline();
                    }
                    case "export", "settings" -> showTimeline();
                    case "timeline" -> {
                        if (customizeOpen && customization != null) setCustomizationVisible(false);
                        else finish();
                    }
                    default -> finish();
                }
            }
        });

        List<Uri> sharedImport = state == null ? consumeShareIntent(getIntent()) : List.of();

        // Reattach to an in-flight job if this Activity recreated across a configuration change.
        ProjectSession.ActiveJob<?> retainedJob = session.activeJob();
        if (retainedJob != null) {
            reattachActiveJob(retainedJob);
            if (!sharedImport.isEmpty()) {
                message("Wait for the current task to finish, then share those photos again.");
            }
            return;
        }

        if (!sharedImport.isEmpty()) {
            pendingImport = sharedImport;
        }
        openStoreAndResume();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        List<Uri> sharedImport = consumeShareIntent(intent);
        if (sharedImport.isEmpty()) return;
        if (busy || session.activeJob() != null) {
            message("Wait for the current task to finish, then share those photos again.");
            return;
        }
        if (snapshot == null) {
            pendingImport = sharedImport;
        } else {
            stopPlayback();
            importController.scan(sharedImport);
        }
    }

    private List<Uri> consumeShareIntent(Intent intent) {
        List<Uri> uris = extractSharedImageUris(intent);
        if (!uris.isEmpty()) {
            setIntent(new Intent(Intent.ACTION_MAIN));
        }
        return uris;
    }

    static List<Uri> extractSharedImageUris(Intent intent) {
        if (intent == null) return List.of();
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return List.of();
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            return List.of();
        }
        LinkedHashSet<Uri> uris = new LinkedHashSet<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri stream = getParcelableExtraCompat(intent, Intent.EXTRA_STREAM);
            addContentUri(uris, stream);
        } else {
            ArrayList<Uri> streams = getParcelableArrayListExtraCompat(intent, Intent.EXTRA_STREAM);
            if (streams != null) {
                for (Uri stream : streams) addContentUri(uris, stream);
            }
        }
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                addContentUri(uris, clip.getItemAt(i).getUri());
            }
        }
        return List.copyOf(uris);
    }

    private static void addContentUri(LinkedHashSet<Uri> out, Uri uri) {
        if (uri != null && "content".equalsIgnoreCase(uri.getScheme())) {
            out.add(uri);
        }
    }

    @SuppressWarnings("deprecation")
    private static Uri getParcelableExtraCompat(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(key, Uri.class);
        }
        return intent.getParcelableExtra(key);
    }

    @SuppressWarnings("deprecation")
    private static ArrayList<Uri> getParcelableArrayListExtraCompat(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableArrayListExtra(key, Uri.class);
        }
        return intent.getParcelableArrayListExtra(key);
    }

    private void openStoreAndResume() {
        ProjectSession activeSession = session;
        run("Opening Facelapse", "Loading your timeline…", () -> {
            ProjectStore loaded = activeSession.openStore();
            ProjectStore.Snapshot snap = loaded.snapshot();
            activeSession.publishSnapshot(snap);
            return snap;
        }, MainActivity::onStoreLoaded, (live, error) -> {
            live.snapshot = null;
            if (live.pendingBackupRestore != null) {
                Uri uri = live.pendingBackupRestore;
                live.pendingBackupRestore = null;
                live.settingsController.restoreBackupFrom(uri);
                return;
            }
            live.showTimeline();
            live.showError(error);
        });
    }

    private void onStoreLoaded(ProjectStore.Snapshot loaded) {
        store = session.storeOrNull();
        snapshot = loaded;
        SharedPreferences preferences = getPreferences(MODE_PRIVATE);
        if (store != null && !preferences.contains("timelineZoom")
                && !store.timelineFraming().equals(TimelineFraming.DEFAULT)) {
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
        } else if (pendingCameraPermissionResult != null) {
            boolean allowed = pendingCameraPermissionResult;
            pendingCameraPermissionResult = null;
            cameraController.onCameraPermissionResult(allowed);
        } else {
            resumeRetainedScreen();
        }
    }

    private void resumeRetainedScreen() {
        String target = session.activeScreen();
        ProjectSession.BatchState batchState = session.batchState();
        switch (target) {
            case "camera" -> cameraController.showCamera(batchState.lastCue);
            case "choices" -> {
                if (!batchState.choices.isEmpty()) cameraController.showChoices(batchState.lastCue);
                else showTimeline();
            }
            case "batchAlignment" -> {
                if (batchState.reviewingChoice != null) cameraController.reviewBatchChoice(batchState.reviewingChoice);
                else showTimeline();
            }
            case "captureConflict" -> {
                ProjectStore.Frame existing = existingFrame(batchState.conflictDay);
                if (batchState.reviewingChoice != null && existing != null) {
                    cameraController.showCaptureConflict(batchState.reviewingChoice, batchState.conflictDay, existing);
                } else showTimeline();
            }
            case "saved" -> cameraController.showSaved(batchState.savedGalleryRequested, batchState.savedGallerySaved);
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
            case "adjustAlignment" -> {
                if (session.adjustState().frame != null) showAdjustAlignment();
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
        state.putBoolean("draftsDismissed", draftsDismissed);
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
    ExportController exportController() { return exportController; }
    SettingsController settingsController() { return settingsController; }
    ImportController importController() { return importController; }
    CameraBatchController cameraController() { return cameraController; }
    int pageGeneration() { return pageGeneration; }
    int selectedIndex() { return selected; }
    void setEditorPosition(int pos) { session.editorState().position = pos; }
    void setNotice(String text) { notice = text; }

    void applyUpdatedSnapshot(ProjectStore.Snapshot updated) {
        snapshot = updated;
        session.publishSnapshot(updated);
        session.evictPreviews();
    }

    boolean copyCapturesToGallery() {
        return getPreferences(MODE_PRIVATE).getBoolean(PREF_GALLERY_COPY, false);
    }

    void setCopyCapturesToGallery(boolean enabled) {
        getPreferences(MODE_PRIVATE).edit().putBoolean(PREF_GALLERY_COPY, enabled).apply();
    }

    void openTimelineCustomize() {
        customizeOpen = true;
        showTimeline();
    }

    void requestCameraPermission() { cameraPermission.launch(Manifest.permission.CAMERA); }
    void launchBaseplatePicker() {
        new AlertDialog.Builder(this)
                .setTitle("Import baseplate")
                .setItems(new CharSequence[]{"Google Photos & gallery", "Files"}, (dialog, which) -> {
                    if (which == 0) {
                        baseplatePhotoPicker.launch(new PickVisualMediaRequest.Builder()
                                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                                .build());
                    } else {
                        baseplatePicker.launch(new String[]{"image/*"});
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
    void launchBackupExport(String suggestedName) { backupExporter.launch(suggestedName); }
    void launchBackupRestore() { backupRestorer.launch(new String[]{"application/zip", "application/octet-stream", "*/*"}); }
    void launchVideoDestination(String suggestedName) { videoDestination.launch(suggestedName); }

    void onBaseplateApplied(ProjectStore.Snapshot updated) {
        applyUpdatedSnapshot(updated);
        session.warmMissingPreviewsAsync(updated, selected);
        notice = "Baseplate updated";
        showTimeline();
    }

    void onImportCommitted(ProjectStore.Snapshot updated, LocalDate lastDay, int count) {
        applyUpdatedSnapshot(updated);
        selectDay(lastDay);
        notice = count == 1 ? "1 photo added" : count + " photos added";
        showTimeline();
    }

    void onBackupRestored(ProjectBackup.RestoreResult result) {
        store = session.storeOrNull();
        applyUpdatedSnapshot(result.snapshot());
        if (result.presentation() != null) {
            presentation = result.presentation();
            savePresentation();
        }
        selected = Math.max(0, snapshot.frames().size() - 1);
        session.warmMissingPreviewsAsync(snapshot, selected);
        notice = "Backup restored";
        showTimeline();
    }

    void onEditorFrameDeleted(ProjectStore.Frame frame) {
        ProjectSession.EditorState editorState = session.editorState();
        editorState.draftOrder.remove(frame);
        if (editorState.draftOrder.isEmpty()) {
            showTimeline();
        } else {
            editorState.position = Math.min(editorState.position, editorState.draftOrder.size() - 1);
            showEditor();
        }
    }

    // --- Timeline screen ---

    void showTimeline() {
        if (snapshot == null) {
            LinearLayout page = openPage("unavailable");
            UiKit.bar(this, page, "Facelapse", null, null, null, null);
            LinearLayout card = UiKit.card(this);
            card.addView(UiKit.text(this, "Couldn’t open the timeline", 22, UiKit.INK));
            UiKit.paddedText(this, card,
                    "The local timeline index could not be read. You can recover surviving local photos, restore a backup ZIP, or try again.");
            page.addView(card);
            page.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
            UiKit.addButton(this, page, "Restore from backup", true, this::launchBackupRestore, 12);
            UiKit.addButton(this, page, "Recover local photos", false, this::confirmRecoverLocalOriginals, 8);
            UiKit.addButton(this, page, "Try again", false, this::openStoreAndResume, 8);
            return;
        }
        frames = snapshot.frames();
        openPage("timeline");
        customization = null;
        UiKit.bar(this, root, "Facelapse", null, frames.isEmpty() ? null : "Export", this::showExport, this::showMainMenu);

        // Asynchronously check for unsaved camera drafts left behind by process death; keep visible until resolved.
        LinearLayout recoverHost = UiKit.column(this);
        recoverHost.setVisibility(View.GONE);
        root.addView(recoverHost);
        if (!draftsDismissed && session.batchState().files.isEmpty()) {
            int generation = pageGeneration;
            ProjectStore activeStore = store;
            int dayStart = snapshot.dayStart();
            session.decodePool().execute(() -> {
                List<File> recovered = activeStore.recoveredDrafts();
                if (recovered.isEmpty()) return;
                LocalDate draftDay = ProjectStore.draftDay(recovered.get(0), dayStart);
                main.post(() -> {
                    if (isDestroyed() || pageGeneration != generation || draftsDismissed) return;
                    recoverHost.removeAllViews();
                    LinearLayout recoverBar = UiKit.line(this);
                    recoverBar.setGravity(Gravity.CENTER_VERTICAL);
                    recoverBar.setPadding(0, 0, 0, UiKit.dp(this, 8));
                    String countLabel = recovered.size()
                            + (recovered.size() == 1 ? " unsaved selfie" : " unsaved selfies")
                            + " (" + UiKit.dayLabel(draftDay) + ")";
                    TextView prompt = UiKit.text(this, countLabel, 14, UiKit.ACCENT);
                    recoverBar.addView(prompt, new LinearLayout.LayoutParams(0, -2, 1));
                    recoverBar.addView(UiKit.button(this, "Resume", false, () -> {
                        draftsDismissed = true;
                        ProjectSession.BatchState bs = session.batchState();
                        bs.files.clear();
                        bs.files.addAll(recovered);
                        bs.day = draftDay;
                        cameraController.showCamera(null);
                    }), new LinearLayout.LayoutParams(-2, UiKit.dp(this, 40)));
                    LinearLayout.LayoutParams discardParams = new LinearLayout.LayoutParams(-2, UiKit.dp(this, 40));
                    discardParams.leftMargin = UiKit.dp(this, 6);
                    recoverBar.addView(UiKit.button(this, "Discard", false, () -> {
                        draftsDismissed = true;
                        session.decodePool().execute(() -> ProjectStore.discardDrafts(recovered));
                        showTimeline();
                    }), discardParams);
                    recoverHost.addView(recoverBar);
                    recoverHost.setVisibility(View.VISIBLE);
                });
            });
        }

        if (snapshot.recoveredFromBackup() || snapshot.quarantinedCount() > 0) {
            LinearLayout backupNotice = UiKit.line(this);
            backupNotice.setGravity(Gravity.CENTER_VERTICAL);
            backupNotice.setPadding(0, 0, 0, UiKit.dp(this, 8));
            List<File> quarantined = snapshot.quarantinedOriginals();
            int extra = Math.max(snapshot.quarantinedCount(), quarantined.size());
            String msg;
            if (snapshot.recoveredFromBackup()) {
                msg = extra > 0
                        ? "Recovered timeline from backup index (" + extra
                                + (extra == 1 ? " extra original preserved)." : " extra originals preserved).")
                        : "Recovered timeline from backup index.";
            } else {
                msg = extra + (extra == 1 ? " local original not in the backup was preserved."
                        : " local originals not in the backup were preserved.");
            }
            backupNotice.addView(UiKit.text(this, msg, 13, UiKit.ACCENT), new LinearLayout.LayoutParams(0, -2, 1));
            ProjectStore targetStore = store;
            if (!quarantined.isEmpty()) {
                backupNotice.addView(UiKit.button(this, "Re-import", false, () ->
                        updateProject("Preparing recovery", targetStore::clearRecoveryNotice,
                                live -> live.importController().scanLocalFiles(quarantined))),
                        new LinearLayout.LayoutParams(-2, UiKit.dp(this, 38)));
            }
            LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(-2, UiKit.dp(this, 38));
            dismissParams.leftMargin = UiKit.dp(this, 6);
            backupNotice.addView(UiKit.button(this, "Dismiss", false, () ->
                    updateProject("Dismissing notice", targetStore::clearRecoveryNotice, MainActivity::showTimeline)),
                    dismissParams);
            root.addView(backupNotice);
        }

        if (notice != null || snapshot.canUndo()) {
            LinearLayout statusBar = UiKit.line(this);
            statusBar.setGravity(Gravity.CENTER_VERTICAL);
            String label = notice != null ? notice : snapshot.undoLabel() != null ? snapshot.undoLabel() : "Timeline updated";
            TextView feedback = UiKit.text(this, label, 14, UiKit.ACCENT);
            feedback.setPadding(UiKit.dp(this, 2), UiKit.dp(this, 4), UiKit.dp(this, 2), UiKit.dp(this, 10));
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            statusBar.addView(feedback, new LinearLayout.LayoutParams(0, -2, 1));
            if (snapshot.canUndo()) {
                ProjectStore targetStore = store;
                statusBar.addView(UiKit.button(this, "Undo", false, () ->
                                updateProject("Undoing change", targetStore::undoLastChange, live -> {
                                    live.session.evictPreviews();
                                    live.session.warmMissingPreviewsAsync(live.snapshot, live.selected);
                                    live.notice = "Change undone";
                                    live.showTimeline();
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

            ScrollView controlsScroll = new ScrollView(this);
            controlsScroll.addView(timelineCustomization());
            customization = controlsScroll;

            if (UiKit.isCompactLandscape(this)) {
                LinearLayout split = UiKit.line(this);
                split.setBaselineAligned(false);
                split.addView(imageCard, new LinearLayout.LayoutParams(0, -1, 1.3f));
                LinearLayout sidebar = UiKit.column(this);
                sidebar.setPadding(UiKit.dp(this, 12), 0, 0, 0);
                sidebar.addView(labels);
                sidebar.addView(controls);
                sidebar.addView(customization, new LinearLayout.LayoutParams(-1, 0, 1));
                UiKit.addButton(this, sidebar, "Shoot batch", true, cameraController::startBatch, 10);
                LinearLayout actions = UiKit.line(this);
                UiKit.addAction(this, actions, "Import", this::showImportChooser);
                UiKit.addAction(this, actions, "Edit", this::openEditor);
                if (customization != null) {
                    UiKit.addAction(this, actions, "Adjust view", () -> setCustomizationVisible(!customizeOpen));
                }
                if (frames.size() > 1) UiKit.addAction(this, actions, "Compare", this::showCompare);
                LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-1, -2);
                actionParams.topMargin = UiKit.dp(this, 8);
                sidebar.addView(actions, actionParams);
                split.addView(sidebar, new LinearLayout.LayoutParams(0, -1, 1f));
                root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
                setCustomizationVisible(customizeOpen);
                selectFrame(Math.max(0, Math.min(selected, frames.size() - 1)));
                return;
            }

            root.addView(imageCard, new LinearLayout.LayoutParams(-1, 0, 1));
            root.addView(labels);
            root.addView(controls);
            int drawerHeight = Math.min(UiKit.dp(this, 234),
                    Math.max(UiKit.dp(this, 120), getResources().getDisplayMetrics().heightPixels / 3));
            root.addView(customization, new LinearLayout.LayoutParams(-1, drawerHeight));
            setCustomizationVisible(customizeOpen);
            selectFrame(Math.max(0, Math.min(selected, frames.size() - 1)));
        }

        UiKit.addButton(this, root, "Shoot batch", true, cameraController::startBatch, 14);
        LinearLayout actions = UiKit.line(this);
        UiKit.addAction(this, actions, "Import", this::showImportChooser);
        if (!frames.isEmpty()) UiKit.addAction(this, actions, "Edit", this::openEditor);
        if (!frames.isEmpty() && customization != null) {
            UiKit.addAction(this, actions, "Adjust view", () -> setCustomizationVisible(!customizeOpen));
        }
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
            timelinePhoto.setAlpha(1f);
            timelinePhoto.setPhoto(cached.preview(), cached.backdrop(), frame.pose(), alignment);
        } else {
            // Visually signal decoding on manual scrub, without flicker during continuous playback.
            if (!playing) timelinePhoto.setAlpha(0.45f);
            session.loadPreviewAsync(snapshot, frame,
                    () -> !isDestroyed() && pageGeneration == generation && token == frameLoadToken,
                    bundle -> {
                        timelinePhoto.setAlpha(1f);
                        if (bundle != null) {
                            timelinePhoto.setPhoto(bundle.preview(), bundle.backdrop(), frame.pose(), alignment);
                        } else {
                            timelinePhoto.setPhoto(null, null, frame.pose(), alignment);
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
                .setItems(new String[]{"Move to date", "Adjust alignment", "Use as baseplate",
                                "Choose face", "Delete photo"},
                        (dialog, which) -> {
                            if (which == 0) moveToDate(frame);
                            else if (which == 1) openAdjustAlignment(frame, "timeline");
                            else if (which == 2) openFrameBaseplate(frame, "timeline");
                            else if (which == 3) chooseFrameFace(frame, "timeline");
                            else confirmDeleteFrame(frame, MainActivity::showTimeline, MainActivity::showTimeline);
                        }).show();
    }

    void confirmDeleteFrame(ProjectStore.Frame frame, Consumer<MainActivity> onDeleted,
                            Consumer<MainActivity> onNotDeleted) {
        boolean isBaseplate = snapshot.framed()
                && snapshot.reference() != null && snapshot.reference().id().equals(frame.id());
        int totalRemaining = Math.max(0, snapshot.frames().size() - 1);
        ProjectSession activeSession = session;
        ProjectStore targetStore = store;
        String deleteMsg = isBaseplate && totalRemaining > 0
                ? "This photo is your current baseplate. Deleting it will choose another baseplate and re-align your remaining photos. You can undo right after."
                : "Remove the photo for " + UiKit.dayLabel(frame.day())
                        + " from your timeline? You can undo right after.";
        new AlertDialog.Builder(this)
                .setTitle("Delete photo?")
                .setMessage(deleteMsg)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> runCancellable("Deleting photo",
                        isBaseplate && totalRemaining > 0 ? "Re-aligning remaining photos…" : "Saving…",
                        cancelled -> {
                            targetStore.deleteFrame(frame, count -> {
                                if (isBaseplate && totalRemaining > 0) {
                                    activeSession.updateProgress("Aligned " + count + " of " + totalRemaining + " photos…");
                                }
                            }, cancelled);
                            ProjectStore.Snapshot updated = targetStore.snapshot();
                            activeSession.publishSnapshot(updated);
                            return updated;
                        }, (live, updated) -> {
                            live.applyUpdatedSnapshot(updated);
                            live.selected = Math.max(0, Math.min(live.selected, updated.frames().size() - 1));
                            if (isBaseplate) live.session.warmMissingPreviewsAsync(updated, live.selected);
                            live.notice = "Photo removed";
                            onDeleted.accept(live);
                        }, (live, error) -> {
                            onNotDeleted.accept(live);
                            if (!(error instanceof CancellationException)) live.showError(error);
                        }))
                .show();
    }

    LocalDate today() {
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

    void openAdjustAlignment(ProjectStore.Frame frame, String returnScreen) {
        session.adjustState().start(frame, returnScreen);
        showAdjustAlignment();
    }

    void showAdjustAlignment() {
        ProjectSession.AdjustState adjustState = session.adjustState();
        if (adjustState.frame == null) {
            returnToScreen(adjustState.returnScreen);
            return;
        }
        LinearLayout page = openPage("adjustAlignment");
        adjustController = new AlignmentAdjustController(this, adjustState);
        adjustController.show(page);
    }

    void returnToScreen(String target) {
        if ("editor".equals(target)) showEditor();
        else if ("settings".equals(target)) showSettings();
        else showTimeline();
    }

    void moveToDate(ProjectStore.Frame frame) {
        moveToDate(frame, "timeline");
    }

    void moveToDate(ProjectStore.Frame frame, String returnScreen) {
        pickDate(frame.day(), day -> {
            ProjectStore.Frame existing = existingFrame(day);
            if (existing != null && existing.id().equals(frame.id())) return;
            ProjectStore targetStore = store;
            Runnable move = () -> updateProject("Moving photo", () -> targetStore.moveToDate(frame, day), live -> {
                live.selectDay(day);
                if ("editor".equals(returnScreen)) {
                    ProjectSession.EditorState editorState = live.session.editorState();
                    editorState.draftOrder = new ArrayList<>(live.snapshot.frames());
                    editorState.position = Math.max(0, Math.min(live.selected, editorState.draftOrder.size() - 1));
                    live.showEditor();
                } else {
                    live.showTimeline();
                }
            });
            new AlertDialog.Builder(this).setTitle(existing == null ? "Move photo?" : "Swap photos?")
                    .setMessage(existing == null ? "Move this photo to " + UiKit.dayLabel(day) + "?"
                            : "Swap the photos for " + UiKit.dayLabel(frame.day()) + " and " + UiKit.dayLabel(day) + "?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(existing == null ? "Move" : "Swap", (dialog, which) -> move.run()).show();
        });
    }

    private void showImportChooser() {
        stopPlayback();
        new AlertDialog.Builder(this)
                .setTitle("Import photos")
                .setItems(new CharSequence[]{"Google Photos & gallery", "Files & ZIP archives"}, (dialog, which) -> {
                    if (which == 0) pickVisualMedia();
                    else pickDocuments();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pickVisualMedia() {
        stopPlayback();
        photoPicker.launch(new PickVisualMediaRequest.Builder()
                .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE)
                .build());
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
        if (frame.pose() != null && (frame.pose().anchors() != null || !PhotoEngine.usesHermes(this))) {
            settingsController.previewBaseplate(frame, null, null, returnScreen);
        } else {
            File source = snapshot.originalFile(frame);
            chooseFace(source, null, true,
                    live -> live.returnToScreen(returnScreen),
                    (live, selectedPose) -> live.settingsController().previewBaseplate(frame, selectedPose,
                            null, returnScreen));
        }
    }

    void chooseFrameFace(ProjectStore.Frame frame, String returnScreen) {
        chooseFace(snapshot.originalFile(frame), snapshot.alignment(), false,
                live -> live.returnToScreen(returnScreen),
                (live, selectedPose) -> live.saveFrameFace(frame, selectedPose, returnScreen));
    }

    void saveFrameFace(ProjectStore.Frame frame, PhotoEngine.Pose pose, String returnScreen) {
        boolean isBaseplate = snapshot.reference() != null && snapshot.reference().id().equals(frame.id())
                && snapshot.framed();
        int total = snapshot.frames().size();
        ProjectSession activeSession = session;
        ProjectStore targetStore = store;
        runCancellable("Updating face",
                isBaseplate ? "Re-aligning timeline with updated baseplate…" : "Saving the new crop…",
                cancelled -> {
                    targetStore.selectFace(frame, pose, count -> {
                        if (isBaseplate) activeSession.updateProgress("Aligned " + count + " of " + total + " photos…");
                    }, cancelled);
                    ProjectStore.Snapshot updated = targetStore.snapshot();
                    activeSession.publishSnapshot(updated);
                    return updated;
                }, (live, updated) -> {
                    live.applyUpdatedSnapshot(updated);
                    live.selectDay(frame.day());
                    if (isBaseplate) live.session.warmMissingPreviewsAsync(updated, live.selected);
                    if (!updated.frames().isEmpty()) {
                        ProjectStore.Frame replacement = updated.frames().get(live.selected);
                        List<ProjectStore.Frame> draftOrder = live.session.editorState().draftOrder;
                        int position = draftOrder.indexOf(frame);
                        if (position >= 0) draftOrder.set(position, replacement);
                    }
                    live.returnToScreen(returnScreen);
                }, (live, error) -> {
                    live.returnToScreen(returnScreen);
                    if (!(error instanceof CancellationException)) live.showError(error);
                });
    }

    void chooseFace(File file, PhotoEngine.Pose target, boolean isBaseplate,
                    Consumer<MainActivity> returnTo, BiConsumer<MainActivity, PhotoEngine.Pose> complete) {
        Context appContext = getApplicationContext();
        runCancellable("Choose face", "Finding faces with visible eyes…", cancelled -> {
            try (PhotoEngine.Detector detector = PhotoEngine.detector(appContext)) {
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
                        Bitmap thumb = Bitmap.createBitmap(source, left, top, right - left, bottom - top);
                        if (thumb == source) {
                            thumb = source.copy(Bitmap.Config.ARGB_8888, false);
                        }
                        options.add(new FaceOption(face.pose(), thumb));
                    }
                    return options;
                } finally {
                    source.recycle();
                }
            }
        }, (live, options) -> {
            returnTo.accept(live);
            live.showFacePicker(file, target, isBaseplate, options, complete);
        }, (live, error) -> {
            returnTo.accept(live);
            if (!(error instanceof CancellationException)) live.showError(error);
        });
    }

    private void showFacePicker(File file, PhotoEngine.Pose target, boolean isBaseplate,
                                List<FaceOption> options, BiConsumer<MainActivity, PhotoEngine.Pose> complete) {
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
            complete.accept(this, selection[0].pose());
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

    static void cancelRendered(ImageView image) {
        if (image.getTag() instanceof AtomicInteger existing) {
            existing.set(0);
        }
        image.setImageDrawable(null);
    }

    void showRendered(ImageView image, File file, PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        int generation = pageGeneration;
        int viewToken = renderTokenCounter.incrementAndGet();
        AtomicInteger holder = image.getTag() instanceof AtomicInteger existing ? existing : new AtomicInteger();
        holder.set(viewToken);
        image.setTag(holder);
        session.decodePool().execute(() -> {
            if (pageGeneration != generation || isDestroyed() || holder.get() != viewToken) {
                return;
            }
            try {
                Bitmap bitmap = PhotoEngine.render(file, pose, target, 270, 360, 1100);
                main.post(() -> {
                    if (pageGeneration == generation && !isDestroyed()
                            && image.getTag() == holder && holder.get() == viewToken) {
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

    void updateProject(String title, ProjectEdit edit, Consumer<MainActivity> done) {
        ProjectSession activeSession = session;
        ProjectStore targetStore = store;
        run(title, "Saving…", () -> {
            edit.apply();
            ProjectStore.Snapshot updated = targetStore.snapshot();
            activeSession.publishSnapshot(updated);
            return updated;
        }, (live, updated) -> {
            live.snapshot = updated;
            live.notice = null;
            done.accept(live);
        }, (live, error) -> {
            live.showTimeline();
            live.showError(error);
        });
    }

    private void confirmRecoverLocalOriginals() {
        new AlertDialog.Builder(this)
                .setTitle("Recover local photos?")
                .setMessage("Moves any surviving local original photos into recovery storage and opens a clean timeline so you can re-import them.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Recover", (d, w) -> {
                    ProjectSession activeSession = session;
                    File filesDir = getApplicationContext().getFilesDir();
                    run("Recovering local photos", "Preserving surviving originals…", () -> {
                        ProjectStore recovered = ProjectStore.recoverOrphanedOriginals(filesDir);
                        ProjectStore.Snapshot snap = recovered.snapshot();
                        activeSession.adoptRecoveredStore(recovered, snap);
                        return snap;
                    }, (live, snap) -> {
                        live.store = activeSession.storeOrNull();
                        live.snapshot = snap;
                        List<File> recovered = snap.quarantinedOriginals();
                        if (!recovered.isEmpty()) {
                            live.importController.scanLocalFiles(recovered);
                        } else {
                            live.showTimeline();
                        }
                    }, (live, error) -> {
                        live.showTimeline();
                        live.showError(error);
                    });
                }).show();
    }

    <T> void run(String title, String status, Callable<T> operation,
                 BiConsumer<MainActivity, T> complete,
                 BiConsumer<MainActivity, Exception> failure) {
        executeJob(title, status, false, false, cancelled -> operation.call(), complete, failure);
    }

    <T> void runCancellable(String title, String status, CancellableTask<T> operation,
                            BiConsumer<MainActivity, T> complete,
                            BiConsumer<MainActivity, Exception> failure) {
        executeJob(title, status, true, false, operation, complete, failure);
    }

    <T> void runForegroundCancellable(String title, String status, CancellableTask<T> operation,
                                      BiConsumer<MainActivity, T> complete,
                                      BiConsumer<MainActivity, Exception> failure) {
        executeJob(title, status, true, true, operation, complete, failure);
    }

    private <T> void executeJob(String title, String status, boolean cancellable, boolean foregroundService,
                                CancellableTask<T> operation,
                                BiConsumer<MainActivity, T> complete,
                                BiConsumer<MainActivity, Exception> failure) {
        ProjectSession activeSession = session;
        Context appContext = getApplicationContext();
        ProjectSession.ActiveJob<T> job = new ProjectSession.ActiveJob<>(
                title, status, cancellable, complete, failure);
        activeSession.setActiveJob(job);
        showBusyScreen(job);
        if (foregroundService) {
            FacelapseJobService.start(appContext, title, status, cancellable);
        }

        activeSession.projectWriter().submit(() -> {
            try {
                T result = operation.run(job::isCancelled);
                job.result = result;
                job.finished = true;
            } catch (Throwable error) {
                if (!(error instanceof CancellationException)) {
                    android.util.Log.e("Facelapse", title, error);
                }
                job.error = error instanceof Exception ex
                        ? ex : new IOException("The operation could not complete due to a device error.", error);
                job.finished = true;
            } finally {
                if (foregroundService) {
                    main.post(() -> FacelapseJobService.stop(appContext));
                }
            }
            main.post(() -> {
                MainActivity live = activeSession.attachedActivity();
                if (live != null) live.deliverJobIfAttached(job);
            });
        });
    }

    /** Reattaches to an active background job without blocking the main thread on ProjectStore locks. */
    private <T> void reattachActiveJob(ProjectSession.ActiveJob<T> job) {
        store = session.storeOrNull();
        snapshot = session.cachedSnapshot();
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
        if (!job.claimDelivery()) return;
        store = session.storeOrNull();
        if (snapshot == null) snapshot = session.cachedSnapshot();
        session.clearActiveJob(job);
        finishBusy();
        if (job.error != null) {
            if (job.onFailure != null) job.onFailure.accept(this, job.error);
        } else {
            if (job.onComplete != null) job.onComplete.accept(this, job.result);
        }
    }

    void onExternalCancelRequested() {
        if (cancelJobButton != null) cancelJobButton.setEnabled(false);
        if (progressText != null) progressText.setText(getString(R.string.cancelling));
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

    void updateProgressText(String status) {
        if (busy && !isDestroyed() && progressText != null) progressText.setText(status);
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
        if (screen.equals("camera")) {
            cameraController.unbindCamera();
        }
        if (editorController != null) {
            editorController.dispose();
            editorController = null;
        }
        if (adjustController != null) {
            adjustController.dispose();
            adjustController = null;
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

    @Override protected void onStop() {
        stopPlayback();
        super.onStop();
    }

    @Override protected void onDestroy() {
        session.detachActivity(this);
        main.removeCallbacksAndMessages(null);
        cameraController.dispose();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (editorController != null) {
            editorController.dispose();
            editorController = null;
        }
        if (adjustController != null) {
            adjustController.dispose();
            adjustController = null;
        }
        // Only cancel jobs and discard temporary sessions when truly finishing (not rotating).
        if (!isChangingConfigurations() && isFinishing()) {
            ProjectSession.ActiveJob<?> job = session.activeJob();
            if (job != null) job.requestCancel();
            cameraController.clearBatch();
            importController.clear();
            settingsController.clearBaseplate();
            exportController.clearRetryFile();
            session.adjustState().clear();
        }
        super.onDestroy();
    }
}
