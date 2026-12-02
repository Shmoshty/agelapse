package com.facelapse.app;

import android.Manifest;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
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
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

public final class MainActivity extends ComponentActivity {
    private static final int BACKGROUND = Color.BLACK;
    private static final int PANEL = Color.rgb(24, 24, 26);
    private static final int BORDER = Color.rgb(52, 52, 57);
    private static final int INK = Color.rgb(247, 244, 239);
    private static final int MUTED = Color.rgb(176, 175, 181);
    private static final int ACCENT = Color.rgb(200, 209, 245);
    private static final int DARK_INK = Color.rgb(21, 27, 46);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM);

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<File> batch = new ArrayList<>();
    private final android.util.LruCache<String, Bitmap> thumbnails = new android.util.LruCache<>(8);

    private ProjectStore store;
    private ProjectStore.Snapshot snapshot;
    private LinearLayout root;
    private String screen = "";
    private int pageGeneration;
    private boolean busy;
    private TextView progress;
    private boolean shooting;
    private LocalDate batchDay;
    private ProcessCameraProvider cameraProvider;
    private ImageCapture camera;
    private Button shutter;
    private Button finish;
    private TextView photoCount;
    private static final String BATCH_SHOT_HISTORY = "batchShotHistory";
    private ImageView batchThumb;
    private List<PhotoEngine.Choice> choices = List.of();
    private boolean confirmBatchWinner;

    private List<ProjectStore.Frame> frames = List.of();
    private int selected;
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

    private File importStage;
    private List<ProjectStore.Candidate> importQueue = List.of();
    private final TreeMap<LocalDate, ProjectStore.Candidate> incoming = new TreeMap<>();
    private int importPosition;
    private int unreadable;
    private int alternatives;
    private boolean keepSavedOnConflict;
    private final Map<LocalDate, List<ProjectStore.Candidate>> importAlternatives = new HashMap<>();
    private final LinkedHashSet<LocalDate> closeImportWinners = new LinkedHashSet<>();
    private int skipped;
    private ProjectStore.Candidate reviewing;
    private LocalDate reviewDate;
    private List<Uri> pendingImport = List.of();
    private ExportSpec pendingExport;
    private Uri pendingVideoDestination;
    private Uri pendingBaseplate;
    private File baseplateStage;
    private List<ProjectStore.Frame> draftOrder = List.of();
    private int editorPosition;

    private final ActivityResultLauncher<String[]> baseplatePicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocument(), uri -> {
                if (uri == null) return;
                if (snapshot == null) pendingBaseplate = uri;
                else loadBaseplate(uri);
            });

    private record BatchSave(ProjectStore.Snapshot snapshot, boolean gallerySaved) {}

    private record ExportSpec(LocalDate from, LocalDate through, TimelinePresentation presentation) {}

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
                else scanImport(List.copyOf(selectedUris));
            });

    private final ActivityResultLauncher<String> videoDestination =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("video/mp4"), uri -> {
                if (uri == null) {
                    pendingExport = null;
                } else if (pendingExport != null) {
                    if (snapshot == null) pendingVideoDestination = uri;
                    else exportPendingVideo(uri);
                }
            });

    private final Runnable playback = new Runnable() {
        @Override public void run() {
            if (!playing || !screen.equals("timeline")) return;
            long elapsed = android.os.SystemClock.uptimeMillis() - playbackStartTime;
            long advance = elapsed * presentation.speed() / 1000;
            int position = (int) ((playbackStartFrame + advance) % frames.size());
            if (position != selected) selectFrame(position);
            scheduleNextFrame(advance);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        var preferences = getPreferences(MODE_PRIVATE);
        presentation = new TimelinePresentation(
                TimelinePresentation.readFraming(preferences.getString("timelineFraming", null)),
                preferences.getInt("timelineSpeed", TimelinePresentation.DEFAULT.speed()),
                new TimelineFraming(preferences.getInt("timelineZoom", TimelineFraming.DEFAULT.zoom()),
                        preferences.getInt("timelineX", 0), preferences.getInt("timelineY", 0)));
        if (state != null) {
            customizeOpen = state.getBoolean("customizeOpen");
            showFramingGrid = state.getBoolean("showFramingGrid");
        }
        if (state != null && state.containsKey("exportFrom")) {
            pendingExport = new ExportSpec(LocalDate.parse(state.getString("exportFrom")),
                    LocalDate.parse(state.getString("exportThrough")),
                    new TimelinePresentation(TimelinePresentation.readFraming(state.getString("exportFraming")),
                            state.getInt("exportSpeed", 6),
                            new TimelineFraming(state.getInt("exportZoom", 100),
                                    state.getInt("exportX"), state.getInt("exportY"))));
        }
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (busy) return;
                switch (screen) {
                    case "camera" -> leaveCamera();
                    case "saved" -> showTimeline();
                    case "choices" -> showCamera(null);
                    case "batchAlignment" -> showChoices(null);
                    case "importAlignment" -> showImportSummary();
                    case "importReview", "importSummary" -> new AlertDialog.Builder(MainActivity.this)
                            .setTitle("Cancel this import?")
                            .setMessage("Your existing timeline will stay as it is.")
                            .setNegativeButton("Continue import", null)
                            .setPositiveButton("Cancel import", (dialog, which) -> {
                                clearImport();
                                showTimeline();
                            }).show();
                    case "baseplate" -> showSettings();
                    case "export", "settings", "editor", "compare" -> showTimeline();
                    case "timeline" -> {
                        if (customizeOpen && customization != null) setCustomizationVisible(false);
                        else finish();
                    }
                    default -> finish();
                }
            }
        });
        run("Opening Facelapse", "Loading your timeline…",
                () -> {
                    ProjectStore loaded = new ProjectStore(getFilesDir());
                    store = loaded;
                    return loaded.snapshot();
                }, loaded -> {
                    snapshot = loaded;
                    if (!preferences.contains("timelineZoom") && !store.timelineFraming().equals(TimelineFraming.DEFAULT)) {
                        presentation = new TimelinePresentation(presentation.framing(), presentation.speed(),
                                store.timelineFraming());
                        savePresentation();
                    }
                    selected = Math.max(0, snapshot.frames().size() - 1);
                    if (pendingBaseplate != null) {
                        Uri uri = pendingBaseplate;
                        pendingBaseplate = null;
                        loadBaseplate(uri);
                    } else if (!pendingImport.isEmpty()) {
                        List<Uri> uris = pendingImport;
                        pendingImport = List.of();
                        scanImport(uris);
                    } else if (pendingVideoDestination != null) {
                        Uri destination = pendingVideoDestination;
                        pendingVideoDestination = null;
                        exportPendingVideo(destination);
                    } else showTimeline();
                });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("customizeOpen", customizeOpen);
        state.putBoolean("showFramingGrid", showFramingGrid);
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

    private void showTimeline() {
        if (snapshot == null) {
            page("unavailable");
            bar("Facelapse", null, null, null);
            root.addView(text("Couldn’t open the timeline. Reopen Facelapse to try again.", 17, MUTED));
            return;
        }
        frames = snapshot.frames();
        page("timeline");
        customization = null;
        bar("Facelapse", null, frames.isEmpty() ? null : "Export", this::showExport);
        if (notice != null || store.canUndo()) {
            LinearLayout statusBar = line();
            statusBar.setGravity(Gravity.CENTER_VERTICAL);
            TextView feedback = text(notice == null ? "Timeline updated" : notice, 14, ACCENT);
            feedback.setPadding(dp(2), dp(4), dp(2), dp(10));
            feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            statusBar.addView(feedback, new LinearLayout.LayoutParams(0, -2, 1));
            if (store.canUndo()) statusBar.addView(button("Undo", false, () ->
                    updateProject("Undoing timeline edit", store::undoLayout, this::showTimeline)),
                    new LinearLayout.LayoutParams(-2, dp(42)));
            root.addView(statusBar);
        }
        if (frames.isEmpty()) {
            LinearLayout empty = card();
            empty.setGravity(Gravity.CENTER);
            ImageView mark = new ImageView(this);
            mark.setImageResource(R.drawable.ic_facelapse_badge);
            empty.addView(mark, new LinearLayout.LayoutParams(dp(72), dp(72)));
            TextView title = text("Your face, one day at a time", 25, INK);
            title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            title.setGravity(Gravity.CENTER);
            empty.addView(title);
            TextView intro = text("Import your existing selfies or take a few shots to start today’s batch.", 15, MUTED);
            intro.setGravity(Gravity.CENTER);
            intro.setPadding(dp(12), dp(8), dp(12), 0);
            empty.addView(intro);
            root.addView(empty, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            FrameLayout imageCard = new FrameLayout(this);
            imageCard.setBackground(background(PANEL, 24, BORDER));
            imageCard.setClipToOutline(true);
            timelinePhoto = new TimelinePreview(this);
            timelinePhoto.setPresentation(presentation);
            timelinePhoto.setContentDescription("Aligned timeline photo");
            imageCard.addView(timelinePhoto, new FrameLayout.LayoutParams(-1, -1));
            root.addView(imageCard, new LinearLayout.LayoutParams(-1, 0, 1));

            LinearLayout labels = line();
            labels.setPadding(dp(2), dp(12), dp(2), 0);
            timelineDate = text("", 23, INK);
            timelineDate.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            timelineDate.setOnClickListener(view -> {
                stopPlayback();
                pickDate(frames.get(selected).day(), this::jumpToDate);
            });
            labels.addView(timelineDate, new LinearLayout.LayoutParams(0, -2, 1));
            timelineCounter = text("", 13, MUTED);
            timelineCounter.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            labels.addView(timelineCounter);
            root.addView(labels);

            LinearLayout controls = line();
            controls.setGravity(Gravity.CENTER_VERTICAL);
            playButton = button("Play", false, this::togglePlayback);
            playButton.setEnabled(frames.size() > 1);
            controls.addView(playButton, new LinearLayout.LayoutParams(dp(78), dp(46)));
            scrub = new SeekBar(this);
            scrub.setMax(frames.size() - 1);
            scrub.setEnabled(frames.size() > 1);
            scrub.setProgressTintList(ColorStateList.valueOf(ACCENT));
            scrub.setThumbTintList(ColorStateList.valueOf(ACCENT));
            scrub.setContentDescription("Scrub photos by date");
            scrub.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onStartTrackingTouch(SeekBar bar) { stopPlayback(); }
                @Override public void onStopTrackingTouch(SeekBar bar) {}
                @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                    if (fromUser) selectFrame(value);
                }
            });
            controls.addView(scrub, new LinearLayout.LayoutParams(0, dp(46), 1));
            Button options = button("⋯", false, this::frameOptions);
            options.setContentDescription("Photo options");
            controls.addView(options, new LinearLayout.LayoutParams(dp(44), dp(46)));
            root.addView(controls);
            ScrollView controlsScroll = new ScrollView(this);
            controlsScroll.addView(timelineCustomization());
            customization = controlsScroll;
            root.addView(customization, new LinearLayout.LayoutParams(-1, dp(234)));
            setCustomizationVisible(customizeOpen);
            selectFrame(Math.max(0, Math.min(selected, frames.size() - 1)));
        }

        addButton("Shoot batch", true, this::startBatch, 14);
        LinearLayout actions = line();
        addAction(actions, "Import", this::pickDocuments);
        if (!frames.isEmpty()) addAction(actions, "Edit", this::openEditor);
        if (frames.size() > 1) addAction(actions, "Compare", this::showCompare);
        LinearLayout.LayoutParams controls = new LinearLayout.LayoutParams(-1, -2);
        controls.topMargin = dp(8);
        root.addView(actions, controls);
    }

    private void showMainMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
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
        LinearLayout panel = column();
        panel.setBackground(background(PANEL, 16, BORDER));
        panel.setPadding(dp(10), dp(4), dp(10), dp(4));

        Button aspect = button(aspectLabel(), false, () -> {});
        aspect.setOnClickListener(anchor -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
            for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
                menu.getMenu().add(framing.label).setOnMenuItemClickListener(item -> {
                    applyPresentation(new TimelinePresentation(framing, presentation.speed(), presentation.crop()));
                    aspect.setText(aspectLabel());
                    return true;
                });
            }
            menu.show();
        });
        panel.addView(aspect, new LinearLayout.LayoutParams(-1, dp(40)));

        TextView zoom = text(getString(R.string.timeline_zoom, presentation.zoom()), 14, INK);
        SeekBar zoomSlider = addTimelineSlider(panel, zoom, "Timeline zoom", TimelineFraming.MIN_ZOOM,
                TimelineFraming.MAX_ZOOM, presentation.zoom(), value -> {
                    applyCrop(new TimelineFraming(value, presentation.crop().x(), presentation.crop().y()));
                    zoom.setText(getString(R.string.timeline_zoom, value));
                });
        TextView horizontal = text(offsetLabel(true, presentation.crop().x()), 14, INK);
        SeekBar xSlider = addTimelineSlider(panel, horizontal, "Horizontal offset", -TimelineFraming.MAX_SHIFT,
                TimelineFraming.MAX_SHIFT, presentation.crop().x(), value -> {
                    applyCrop(new TimelineFraming(presentation.zoom(), value, presentation.crop().y()));
                    horizontal.setText(offsetLabel(true, value));
                });
        TextView vertical = text(offsetLabel(false, presentation.crop().y()), 14, INK);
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

        TextView speed = text(getString(R.string.timeline_speed, presentation.speed()), 14, INK);
        addTimelineSlider(panel, speed, "Timeline playback speed", TimelinePresentation.MIN_SPEED,
                TimelinePresentation.MAX_SPEED, presentation.speed(), value -> {
                    applyPresentation(new TimelinePresentation(presentation.framing(), value, presentation.crop()));
                    speed.setText(getString(R.string.timeline_speed, value));
                });
        LinearLayout options = line();
        addAction(options, "Reset crop", () -> {
            applyCrop(TimelineFraming.DEFAULT);
            zoomSlider.setProgress(TimelineFraming.DEFAULT.zoom() - TimelineFraming.MIN_ZOOM);
            zoom.setText(getString(R.string.timeline_zoom, presentation.zoom()));
            refreshOffsets.run();
        });
        addAction(options, showFramingGrid ? "Hide grid" : "Show grid", () -> {
            showFramingGrid = !showFramingGrid;
            timelinePhoto.setShowGrid(showFramingGrid);
            ((Button) options.getChildAt(1)).setText(showFramingGrid ? "Hide grid" : "Show grid");
        });
        panel.addView(options);
        return panel;
    }

    private String aspectLabel() {
        return getString(R.string.timeline_aspect, presentation.framing().label);
    }

    private void addOffsetReset(SeekBar slider, String description, Runnable reset) {
        Button button = button("Reset", false, reset);
        button.setContentDescription(description);
        button.setPadding(dp(6), 0, dp(6), 0);
        LinearLayout row = (LinearLayout) slider.getParent();
        row.addView(button, new LinearLayout.LayoutParams(dp(62), dp(40)));
    }

    private String offsetLabel(boolean horizontal, int value) {
        return getString(horizontal ? R.string.timeline_horizontal : R.string.timeline_vertical, value);
    }

    private void applyCrop(TimelineFraming crop) {
        applyPresentation(new TimelinePresentation(presentation.framing(), presentation.speed(), crop));
    }

    private SeekBar addTimelineSlider(LinearLayout panel, TextView label, String description, int min, int max,
                                   int initial, java.util.function.IntConsumer change) {
        LinearLayout row = line();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(label, new LinearLayout.LayoutParams(dp(132), -2));
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        slider.setProgress(initial - min);
        slider.setContentDescription(description);
        slider.setProgressTintList(ColorStateList.valueOf(ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(ACCENT));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser) change.accept(value + min);
            }
        });
        row.addView(slider, new LinearLayout.LayoutParams(0, dp(42), 1));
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
        getPreferences(MODE_PRIVATE).edit().putString("timelineFraming", presentation.framing().name())
                .putInt("timelineZoom", presentation.zoom()).putInt("timelineSpeed", presentation.speed())
                .putInt("timelineX", presentation.crop().x()).putInt("timelineY", presentation.crop().y()).apply();
    }

    private void selectFrame(int position) {
        selected = position;
        ProjectStore.Frame frame = frames.get(position);
        timelinePhoto.setPhoto(loadPreview(frame), frame.pose(), store.alignment());
        timelineDate.setText(dayLabel(frame.day()));
        timelineCounter.setText((position + 1) + " / " + frames.size());
        timelinePhoto.setContentDescription("Aligned photo from " + dayLabel(frame.day()));
        scrub.setProgress(position);
    }

    private Bitmap loadPreview(ProjectStore.Frame frame) {
        File previewFile = store.preview(frame);
        Bitmap bitmap = thumbnails.get(previewFile.getName());
        if (bitmap == null) {
            bitmap = android.graphics.BitmapFactory.decodeFile(previewFile.getAbsolutePath());
            if (bitmap != null) thumbnails.put(previewFile.getName(), bitmap);
        }
        return bitmap;
    }

    private void jumpToDate(LocalDate day) {
        int nearest = nearestDate(day);
        if (nearest >= 0) selectFrame(nearest);
        else message("These photos are in an undated sequence. Use the timeline slider to browse them.");
    }

    private int nearestDate(LocalDate day) {
        int nearest = -1;
        long distance = Long.MAX_VALUE;
        for (int i = 0; i < frames.size(); i++) {
            LocalDate date = frames.get(i).day();
            if (ProjectDay.isOrdered(date)) continue;
            long delta = Math.abs(date.toEpochDay() - day.toEpochDay());
            if (delta < distance) {
                nearest = i;
                distance = delta;
            }
        }
        return nearest;
    }

    private void showCompare() {
        if (frames.size() < 2) return;
        page("compare");
        new CompareScreen().show();
    }

    private SeekBar comparisonSlider(int max, String label, java.util.function.IntConsumer select) {
        return comparisonSlider(max, label, false, select);
    }

    private SeekBar comparisonSlider(int max, String label, boolean includeProgrammaticChanges,
                                     java.util.function.IntConsumer select) {
        SeekBar slider = new SeekBar(MainActivity.this);
        slider.setMax(max);
        slider.setContentDescription(label);
        slider.setProgressTintList(ColorStateList.valueOf(ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(ACCENT));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser || includeProgrammaticChanges) select.accept(value);
            }
        });
        return slider;
    }

    private final class CompareScreen {
        private final int generation = pageGeneration;
        private final FrameLayout stage = new FrameLayout(MainActivity.this);
        private final CompareFrame first = new CompareFrame("First photo");
        private final CompareFrame second = new CompareFrame("Second photo");
        private LinearLayout overlayControls;
        private Button sideBySide;
        private Button overlay;
        private int opacity = 50;

        void show() {
            bar("Compare", MainActivity.this::showTimeline, "Swap", this::swap);
            LinearLayout modes = line();
            sideBySide = button("Side by side", false, () -> setMode(false));
            overlay = button("Overlay", false, () -> setMode(true));
            modes.addView(sideBySide, new LinearLayout.LayoutParams(0, dp(46), 1));
            LinearLayout.LayoutParams overlayParams = new LinearLayout.LayoutParams(0, dp(46), 1);
            overlayParams.leftMargin = dp(8);
            modes.addView(overlay, overlayParams);
            root.addView(modes);

            stage.setBackground(background(PANEL, 20, BORDER));
            stage.setClipToOutline(true);
            LinearLayout.LayoutParams stageParams = new LinearLayout.LayoutParams(-1, 0, 1);
            stageParams.topMargin = dp(8);
            root.addView(stage, stageParams);

            overlayControls = line();
            overlayControls.setGravity(Gravity.CENTER_VERTICAL);
            TextView opacityLabel = text(getString(R.string.compare_opacity, opacity), 14, MUTED);
            overlayControls.addView(opacityLabel);
            SeekBar alpha = comparisonSlider(100, "Second photo opacity", value -> {
                opacity = value;
                opacityLabel.setText(getString(R.string.compare_opacity, value));
                second.image.setAlpha(value / 100f);
            });
            alpha.setProgress(opacity);
            overlayControls.addView(alpha, new LinearLayout.LayoutParams(0, dp(46), 1));
            root.addView(overlayControls);
            root.addView(first.controls());
            root.addView(second.controls());

            first.select(selected == 0 ? frames.size() - 1 : 0);
            second.select(selected);
            setMode(false);
        }

        private void setMode(boolean useOverlay) {
            if (first.image.getParent() instanceof android.view.ViewGroup parent) parent.removeView(first.image);
            if (second.image.getParent() instanceof android.view.ViewGroup parent) parent.removeView(second.image);
            stage.removeAllViews();
            styleMode(sideBySide, !useOverlay);
            styleMode(overlay, useOverlay);
            overlayControls.setVisibility(useOverlay ? View.VISIBLE : View.GONE);
            second.image.setAlpha(useOverlay ? opacity / 100f : 1f);
            if (useOverlay) {
                stage.addView(first.image, new FrameLayout.LayoutParams(-1, -1));
                stage.addView(second.image, new FrameLayout.LayoutParams(-1, -1));
            } else {
                LinearLayout columns = line();
                columns.addView(first.image, new LinearLayout.LayoutParams(0, -1, 1));
                LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -1, 1);
                right.leftMargin = dp(3);
                columns.addView(second.image, right);
                stage.addView(columns, new FrameLayout.LayoutParams(-1, -1));
            }
        }

        private void styleMode(Button control, boolean active) {
            control.setSelected(active);
            control.setBackground(buttonBackground(active, 16));
            control.setTextColor(active ? DARK_INK : INK);
        }

        private void swap() {
            int before = first.position;
            first.select(second.position);
            second.select(before);
        }

        private final class CompareFrame {
            private final ImageView image = new ImageView(MainActivity.this);
            private final String label;
            private Button date;
            private SeekBar slider;
            private Button previous;
            private Button next;
            private int position;
            private boolean loading;

            CompareFrame(String label) {
                this.label = label;
                image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            }

            LinearLayout controls() {
                LinearLayout panel = column();
                LinearLayout row = line();
                date = button(label, false, () -> pickDate(frames.get(position).day(), day -> {
                    int target = nearestDate(day);
                    if (target >= 0) select(target);
                    else message("Use the sliders to browse undated photos.");
                }));
                previous = button("‹", false, () -> select(position - 1));
                previous.setContentDescription("Previous " + label.toLowerCase(java.util.Locale.ROOT));
                next = button("›", false, () -> select(position + 1));
                next.setContentDescription("Next " + label.toLowerCase(java.util.Locale.ROOT));
                row.addView(previous, new LinearLayout.LayoutParams(dp(46), dp(42)));
                LinearLayout.LayoutParams dateParams = new LinearLayout.LayoutParams(0, dp(42), 1);
                dateParams.setMargins(dp(4), 0, dp(4), 0);
                row.addView(date, dateParams);
                row.addView(next, new LinearLayout.LayoutParams(dp(46), dp(42)));
                panel.addView(row);
                slider = comparisonSlider(frames.size() - 1, "Scrub " + label.toLowerCase(java.util.Locale.ROOT),
                        this::select);
                panel.addView(slider, new LinearLayout.LayoutParams(-1, dp(36)));
                panel.setPadding(0, dp(6), 0, 0);
                return panel;
            }

            void select(int index) {
                position = Math.max(0, Math.min(index, frames.size() - 1));
                String day = dayLabel(frames.get(position).day());
                date.setText(label + " · " + day);
                date.setContentDescription("Choose date for " + label.toLowerCase(java.util.Locale.ROOT) + ", " + day);
                previous.setEnabled(position > 0);
                next.setEnabled(position + 1 < frames.size());
                slider.setProgress(position);
                if (!loading) load();
            }

            private void load() {
                loading = true;
                int requested = position;
                ProjectStore.Frame frame = frames.get(requested);
                worker.execute(() -> {
                    Bitmap bitmap = loadPreview(frame);
                    main.post(() -> {
                        if (isDestroyed() || pageGeneration != generation) return;
                        loading = false;
                        if (requested != position) {
                            load();
                        } else {
                            image.setImageBitmap(bitmap);
                            image.setContentDescription(label + " · " + dayLabel(frame.day()));
                        }
                    });
                });
            }
        }
    }

    private void togglePlayback() {
        if (playing) {
            stopPlayback();
            return;
        }
        playing = true;
        playButton.setText("Pause");
        restartPlaybackClock();
    }

    private void restartPlaybackClock() {
        main.removeCallbacks(playback);
        playbackStartFrame = selected;
        playbackStartTime = android.os.SystemClock.uptimeMillis();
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
        if (playButton != null) playButton.setText("Play");
    }

    private void frameOptions() {
        stopPlayback();
        ProjectStore.Frame frame = frames.get(selected);
        new AlertDialog.Builder(this).setTitle(dayLabel(frame.day()))
                .setItems(new String[]{"Move to date", "Use as baseplate", "Choose face"}, (dialog, which) -> {
                    if (which == 0) moveToDate(frame);
                    else if (which == 1) openFrameBaseplate(frame, this::showTimeline);
                    else chooseFrameFace(frame, this::showTimeline);
                }).show();
    }

    private LocalDate today() {
        return ProjectDay.of(LocalDateTime.now(), snapshot.dayStart());
    }

    private String dayLabel(LocalDate day) {
        return ProjectDay.isOrdered(day) ? "Undated · " + ProjectDay.position(day) : DATE.format(day);
    }

    private void showSettings() {
        clearBaseplate();
        page("settings");
        bar("Settings", this::showTimeline, null, null);
        LinearLayout settings = card();
        settings.addView(text("Baseplate", 22, INK));
        paddedText(settings, "Sets the framing for the project and guides new batches.");
        if (snapshot.reference() != null) {
            ImageView thumbnail = imagePanel();
            thumbnail.setImageBitmap(android.graphics.BitmapFactory.decodeFile(
                    store.preview(snapshot.reference()).getAbsolutePath()));
            thumbnail.setContentDescription("Current baseplate");
            settings.addView(thumbnail, new LinearLayout.LayoutParams(-1, dp(130)));
        }
        if (!snapshot.frames().isEmpty()) {
            settings.addView(button("Use selected timeline photo", false, () -> {
                var current = snapshot.frames();
                ProjectStore.Frame frame = current.get(Math.min(selected, current.size() - 1));
                if (frame.pose() == null) message("Choose a photo with one clearly visible face.");
                else previewBaseplate(frame, null);
            }), new LinearLayout.LayoutParams(-1, dp(52)));
        }
        settings.addView(button("Import baseplate", true, () -> baseplatePicker.launch(new String[]{"image/*"})),
                new LinearLayout.LayoutParams(-1, dp(52)));
        paddedText(settings, "Project day");
        LocalTime start = LocalTime.of(snapshot.dayStart() / 60, snapshot.dayStart() % 60);
        String startLabel = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(start);
        settings.addView(button("Day starts at " + startLabel, false, this::pickDayStart),
                new LinearLayout.LayoutParams(-1, dp(52)));
        paddedText(settings, "Applies to new imports and camera batches. Use Move to date for a saved photo.");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(settings);
        root.addView(scroll);
    }

    private void pickDayStart() {
        int minutes = snapshot.dayStart();
        new android.app.TimePickerDialog(this, (view, hour, minute) ->
                updateProject("Saving day start", () -> store.setDayStart(hour * 60 + minute),
                        this::showSettings), minutes / 60, minutes % 60,
                android.text.format.DateFormat.is24HourFormat(this)).show();
    }

    private void loadBaseplate(Uri uri) {
        clearBaseplate();
        baseplateStage = new File(getCacheDir(), "baseplate-" + UUID.randomUUID());
        File stage = baseplateStage;
        run("Opening baseplate", "Checking the photo…", () -> {
            var scan = ProjectStore.scan(this, List.of(uri), stage, snapshot.dayStart(), count -> {});
            if (scan.ready().isEmpty()) throw new IOException("Couldn’t read the baseplate photo.");
            return scan.ready().get(0);
        }, candidate -> previewBaseplate(null, candidate), error -> {
            clearBaseplate();
            showSettings();
            showError(error);
        });
    }

    private void clearBaseplate() {
        File staging = baseplateStage;
        baseplateStage = null;
        if (staging != null) worker.execute(() -> deleteStage(staging));
    }

    private void previewBaseplate(ProjectStore.Frame frame, ProjectStore.Candidate candidate) {
        PhotoEngine.Pose pose = frame == null ? candidate.pose() : frame.pose();
        File source = frame == null ? candidate.file() : store.original(frame);
        page("baseplate");
        bar("Preview baseplate", this::showSettings, null, null);
        LinearLayout samples = line();
        addAlignmentSample(samples, "Baseplate", source, pose, pose);
        if (pose == null && candidate != null) {
            root.addView(samples, new LinearLayout.LayoutParams(-1, 0, 1));
            offerBaseplateFace(candidate);
            return;
        }
        List<ProjectStore.Frame> available = snapshot.frames();
        if (!available.isEmpty()) {
            ProjectStore.Frame first = available.get(0);
            addAlignmentSample(samples, "First frame", store.original(first), first.pose(), pose);
            if (available.size() > 1) {
                ProjectStore.Frame latest = available.get(available.size() - 1);
                addAlignmentSample(samples, "Last frame", store.original(latest), latest.pose(), pose);
            }
        }
        root.addView(samples, new LinearLayout.LayoutParams(-1, 0, 1));
        addButton("Apply baseplate", true, () -> run("Applying baseplate", "Aligning the timeline…", () -> {
            Consumer<Integer> progress = count -> progress("Aligned " + count + " of " + available.size() + " photos…");
            if (frame == null) store.setReference(candidate, progress);
            else store.setReference(frame, progress);
            return store.snapshot();
        }, updated -> {
            snapshot = updated;
            thumbnails.evictAll();
            clearBaseplate();
            notice = "Baseplate updated";
            showTimeline();
        }, error -> {
            previewBaseplate(frame, candidate);
            showError(error);
        }), 12);
        if (candidate != null) offerBaseplateFace(candidate);
    }

    private void offerBaseplateFace(ProjectStore.Candidate candidate) {
        addButton(candidate.pose() == null ? "Choose face" : "Change face", candidate.pose() == null,
                () -> chooseFace(candidate.file(), null, true, () -> previewBaseplate(null, candidate),
                        selectedPose -> previewBaseplate(null, candidate.withPose(selectedPose))), 8);
    }

    private void addAlignmentSample(LinearLayout row, String label, File file, PhotoEngine.Pose photo,
                                    PhotoEngine.Pose target) {
        LinearLayout cell = column();
        cell.setPadding(dp(3), 0, dp(3), 0);
        cell.addView(text(label, 13, MUTED));
        ImageView preview = imagePanel();
        preview.setContentDescription(label);
        cell.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        row.addView(cell, new LinearLayout.LayoutParams(0, -1, 1));
        showRendered(preview, file, photo, target);
    }

    private void openEditor() {
        draftOrder = new ArrayList<>(snapshot.frames());
        editorPosition = Math.min(selected, draftOrder.size() - 1);
        showEditor();
    }

    private void showEditor() {
        if (draftOrder.isEmpty()) {
            showTimeline();
            return;
        }
        page("editor");
        new TimelineEditor().show();
    }

    private final class TimelineEditor {
        private final int generation = pageGeneration;
        private final int tileWidth = dp(73);
        private final android.widget.HorizontalScrollView strip = new android.widget.HorizontalScrollView(MainActivity.this) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int space = Math.max(0, MeasureSpec.getSize(widthMeasureSpec) - tileWidth);
                int left = space / 2;
                int right = space - left;
                if (tiles.getPaddingLeft() != left || tiles.getPaddingRight() != right) {
                    tiles.setPadding(left, 0, right, 0);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }

            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                    touchingStrip = true;
                    main.removeCallbacks(settleStrip);
                }
                boolean handled = super.dispatchTouchEvent(event);
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP
                        || event.getActionMasked() == android.view.MotionEvent.ACTION_CANCEL) {
                    touchingStrip = false;
                    queueSettle();
                }
                return handled;
            }
        };
        private final LinearLayout tiles = line();
        private final FrameLayout stage = new FrameLayout(MainActivity.this);
        private final FrameLayout faceTargets = new FrameLayout(MainActivity.this);
        private final LinearLayout faceChoices = line();
        private final ImageView photo = new ImageView(MainActivity.this);
        private final List<ImageView> thumbs = new ArrayList<>();
        private final TextView title = text("", 18, INK);
        private final TextView hint = text("", 13, MUTED);
        private final Button cropToggle = button("Show crop", false, this::toggleCrop);
        private List<PhotoEngine.DetectedFace> faces = List.of();
        private int activeFace = -1;
        private Bitmap source;
        private Bitmap cropped;
        private boolean showingFaces;
        private boolean loading;
        private boolean touchingStrip;
        private boolean reordering;
        private boolean stripReady;
        private int request;
        private int loadedRequest = -1;
        private final Runnable settleStrip = this::settle;

        void show() {
            bar("Edit", MainActivity.this::showTimeline, "Options",
                    () -> rowOptions(draftOrder.get(editorPosition)));
            root.addView(title);
            root.addView(hint);
            stage.setBackground(background(PANEL, 20, BORDER));
            stage.setClipToOutline(true);
            photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
            stage.addView(photo, new FrameLayout.LayoutParams(-1, -1));
            stage.addView(faceTargets, new FrameLayout.LayoutParams(-1, -1));
            stage.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> layoutFaces());
            LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(-1, 0, 1);
            previewParams.topMargin = dp(8);
            root.addView(stage, previewParams);

            LinearLayout faceControls = line();
            android.widget.HorizontalScrollView choicesScroll = new android.widget.HorizontalScrollView(MainActivity.this);
            choicesScroll.setHorizontalScrollBarEnabled(false);
            choicesScroll.addView(faceChoices, new FrameLayout.LayoutParams(-2, -1));
            faceControls.addView(choicesScroll, new LinearLayout.LayoutParams(0, -1, 1));
            cropToggle.setVisibility(View.INVISIBLE);
            faceControls.addView(cropToggle, new LinearLayout.LayoutParams(-2, -1));
            root.addView(faceControls, new LinearLayout.LayoutParams(-1, dp(44)));
            strip.setContentDescription("Slide the filmstrip to select a frame");
            strip.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            strip.setHorizontalScrollBarEnabled(false);
            strip.addView(tiles, new FrameLayout.LayoutParams(-2, -1));
            strip.setOnScrollChangeListener((view, x, y, oldX, oldY) -> {
                if (!stripReady) return;
                loadVisibleThumbnails();
                if (!reordering) {
                    selectUnderSlot();
                    queueSettle();
                }
            });
            strip.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
                if (r - l == oldR - oldL || r <= l) return;
                stripReady = false;
                strip.post(() -> {
                    if (!isCurrent()) return;
                    strip.scrollTo(editorPosition * tileWidth, 0);
                    stripReady = true;
                    loadVisibleThumbnails();
                    queueSettle();
                });
            });
            strip.setOnDragListener((view, event) -> reorder(event));

            FrameLayout filmstrip = new FrameLayout(MainActivity.this);
            filmstrip.addView(strip, new FrameLayout.LayoutParams(-1, -1));
            View slot = new View(MainActivity.this);
            slot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GradientDrawable highlight = background(Color.TRANSPARENT, 11, ACCENT);
            highlight.setStroke(dp(2), ACCENT);
            slot.setBackground(highlight);
            FrameLayout.LayoutParams slotLayout = new FrameLayout.LayoutParams(tileWidth, -1, Gravity.CENTER);
            slotLayout.topMargin = dp(1);
            slotLayout.bottomMargin = dp(1);
            filmstrip.addView(slot, slotLayout);
            root.addView(filmstrip, new LinearLayout.LayoutParams(-1, dp(114)));
            buildStrip();

            LinearLayout actions = line();
            if (snapshot.customOrder()) addAction(actions, "Use date order", () -> updateProject(
                    "Restoring date order", () -> store.saveOrder(List.of()), MainActivity.this::showTimeline));
            addAction(actions, "Save order", () -> {
                List<String> ids = draftOrder.stream().map(ProjectStore.Frame::id)
                        .collect(java.util.stream.Collectors.toList());
                updateProject("Saving playback order", () -> store.saveOrder(ids), MainActivity.this::showTimeline);
            });
            root.addView(actions);
            select(editorPosition);
        }

        private void buildStrip() {
            tiles.removeAllViews();
            thumbs.clear();
            for (ProjectStore.Frame frame : draftOrder) {
                LinearLayout tile = column();
                tile.setGravity(Gravity.CENTER);
                tile.setPadding(dp(4), dp(5), dp(4), dp(4));
                ImageView thumbnail = imagePanel();
                thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                tile.addView(thumbnail, new LinearLayout.LayoutParams(dp(56), dp(74)));
                TextView day = text(dayLabel(frame.day()), 11, INK);
                day.setGravity(Gravity.CENTER);
                day.setMaxLines(1);
                day.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tile.addView(day, new LinearLayout.LayoutParams(-1, dp(25)));
                tile.setContentDescription("Scroll to " + dayLabel(frame.day()));
                tile.setBackground(background(PANEL, 11, BORDER));
                tile.setOnClickListener(view -> strip.smoothScrollTo(draftOrder.indexOf(frame) * tileWidth, 0));
                tile.setOnLongClickListener(view -> tile.startDragAndDrop(null,
                        new View.DragShadowBuilder(tile), frame, 0));
                tiles.addView(tile, new LinearLayout.LayoutParams(tileWidth, -1));
                thumbs.add(thumbnail);
            }
        }

        private void selectUnderSlot() {
            int position = Math.max(0, Math.min(draftOrder.size() - 1, Math.round(strip.getScrollX() / (float) tileWidth)));
            if (position != editorPosition) select(position);
        }

        private void queueSettle() {
            main.removeCallbacks(settleStrip);
            if (stripReady && !touchingStrip && !reordering) main.postDelayed(settleStrip, 110);
        }

        private void settle() {
            if (!isCurrent() || touchingStrip || reordering) return;
            selectUnderSlot();
            int target = editorPosition * tileWidth;
            if (strip.getScrollX() != target) {
                strip.smoothScrollTo(target, 0);
            } else if (!loading && loadedRequest != request) {
                loadFrame();
            }
        }

        private void loadVisibleThumbnails() {
            if (!isCurrent() || strip.getWidth() == 0) return;
            int offset = strip.getScrollX() - tiles.getPaddingLeft();
            int first = Math.max(0, Math.floorDiv(offset, tileWidth) - 1);
            int end = Math.min(draftOrder.size(), (offset + strip.getWidth()) / tileWidth + 2);
            for (int index = 0; index < thumbs.size(); index++) {
                ImageView thumbnail = thumbs.get(index);
                if (index < first || index >= end) {
                    if (thumbnail.getTag() != null) {
                        thumbnail.setTag(null);
                        thumbnail.setImageDrawable(null);
                    }
                    continue;
                }
                if (thumbnail.getTag() != null) continue;
                File file = store.preview(draftOrder.get(index));
                thumbnail.setTag(file);
                worker.execute(() -> {
                    Bitmap bitmap = android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(), previewDecodeOptions());
                    main.post(() -> {
                        if (isCurrent() && thumbnail.getTag() == file
                                && thumbnail.getParent() instanceof View tile && tile.getParent() == tiles) {
                            thumbnail.setImageBitmap(bitmap);
                            if (thumbs.get(editorPosition) == thumbnail && cropped == null && source == null) {
                                photo.setImageBitmap(bitmap);
                            }
                        } else if (bitmap != null) bitmap.recycle();
                    });
                });
            }
        }

        private boolean reorder(android.view.DragEvent event) {
            if (!(event.getLocalState() instanceof ProjectStore.Frame frame)) return false;
            if (event.getAction() == android.view.DragEvent.ACTION_DRAG_STARTED) {
                reordering = true;
                main.removeCallbacks(settleStrip);
            } else if (event.getAction() == android.view.DragEvent.ACTION_DRAG_LOCATION) {
                if (event.getX() < dp(35)) strip.scrollBy(-dp(12), 0);
                else if (event.getX() > strip.getWidth() - dp(35)) strip.scrollBy(dp(12), 0);
            } else if (event.getAction() == android.view.DragEvent.ACTION_DROP) {
                int position = Math.min(draftOrder.size() - 1, Math.max(0, Math.floorDiv(
                        strip.getScrollX() + (int) event.getX() - tiles.getPaddingLeft(), tileWidth)));
                if (draftOrder.remove(frame)) {
                    draftOrder.add(position, frame);
                    buildStrip();
                    select(position);
                    strip.scrollTo(position * tileWidth, 0);
                    loadVisibleThumbnails();
                }
            } else if (event.getAction() == android.view.DragEvent.ACTION_DRAG_ENDED) {
                reordering = false;
                touchingStrip = false;
                queueSettle();
            }
            return true;
        }

        private void select(int index) {
            tiles.getChildAt(editorPosition).setSelected(false);
            editorPosition = index;
            request++;
            ProjectStore.Frame frame = draftOrder.get(index);
            title.setText(dayLabel(frame.day()) + "  ·  " + (index + 1) + " / " + draftOrder.size());
            hint.setText("Swipe to browse. Touch and hold to reorder.");
            photo.setImageDrawable(thumbs.get(index).getDrawable());
            photo.setContentDescription("Photo for " + dayLabel(frame.day()));
            faceTargets.removeAllViews();
            faceChoices.removeAllViews();
            cropToggle.setVisibility(View.INVISIBLE);
            source = null;
            cropped = null;
            tiles.getChildAt(index).setSelected(true);
        }

        private void loadFrame() {
            loading = true;
            hint.setText("Checking for faces…");
            int requested = request;
            var frame = draftOrder.get(editorPosition);
            File original = store.original(frame);
            worker.execute(() -> {
                Bitmap aligned = loadPreview(frame);
                main.post(() -> {
                    if (isCurrent() && requested == request) {
                        cropped = aligned;
                        photo.setImageBitmap(aligned);
                    }
                });
                List<PhotoEngine.DetectedFace> detected = List.of();
                Bitmap fullPhoto = null;
                try (PhotoEngine.Detector detector = PhotoEngine.detector(MainActivity.this)) {
                    detected = PhotoEngine.selectableFaces(PhotoEngine.detect(original, detector));
                } catch (Exception unavailable) {
                    android.util.Log.w("Facelapse", "Face detection unavailable", unavailable);
                }
                if (frame.pose() != null || !detected.isEmpty()) {
                    try {
                        fullPhoto = PhotoEngine.decode(original, 1200);
                    } catch (IOException unavailable) {
                        android.util.Log.w("Facelapse", "Face selection preview unavailable", unavailable);
                    }
                }
                Bitmap facePhoto = fullPhoto;
                List<PhotoEngine.DetectedFace> options = detected;
                main.post(() -> {
                    if (!isCurrent() || requested != request) {
                        if (facePhoto != null) facePhoto.recycle();
                        loading = false;
                        if (isCurrent()) queueSettle();
                        return;
                    }
                    loading = false;
                    loadedRequest = requested;
                    activeFace = PhotoEngine.activeFaceIndex(frame.pose(), options);
                    if (frame.pose() != null && activeFace < 0) {
                        List<PhotoEngine.DetectedFace> withSavedFace = new ArrayList<>(options);
                        activeFace = withSavedFace.size();
                        withSavedFace.add(PhotoEngine.savedFace(frame.pose()));
                        faces = withSavedFace;
                    } else {
                        faces = options;
                    }
                    source = facePhoto;
                    showingFaces = source != null;
                    photo.setImageBitmap(showingFaces ? source : cropped);
                    cropToggle.setText("Show crop");
                    cropToggle.setVisibility(showingFaces && frame.pose() != null ? View.VISIBLE : View.INVISIBLE);
                    if (faces.isEmpty()) {
                        hint.setText("Centered crop · No selectable face");
                    } else if (activeFace < 0) {
                        hint.setText("Centered crop · Tap a face to align");
                    } else if (faces.size() == 1) {
                        hint.setText("Face 1 is active · No alternatives");
                    } else {
                        hint.setText("Face " + (activeFace + 1) + " is active · Tap another face to switch");
                    }
                    buildFaceChoices(frame);
                    layoutFaces();
                });
            });
        }

        private void toggleCrop() {
            if (source == null) return;
            showingFaces = !showingFaces;
            photo.setImageBitmap(showingFaces ? source : cropped);
            cropToggle.setText(showingFaces ? "Show crop" : "Show faces");
            layoutFaces();
        }

        private void buildFaceChoices(ProjectStore.Frame frame) {
            faceChoices.removeAllViews();
            for (int index = 0; index < faces.size(); index++) {
                boolean active = index == activeFace;
                PhotoEngine.Pose pose = faces.get(index).pose();
                Button choice = button((active ? "✓ " : "") + "Face " + (index + 1), active, () -> {
                    if (!active) saveFrameFace(frame, pose, MainActivity.this::showEditor);
                });
                choice.setSelected(active);
                choice.setContentDescription("Face " + (index + 1) + (active ? ", active" : ", use for alignment"));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -1);
                params.rightMargin = dp(4);
                faceChoices.addView(choice, params);
            }
        }

        private void layoutFaces() {
            faceTargets.removeAllViews();
            if (!showingFaces || source == null || stage.getWidth() == 0 || stage.getHeight() == 0) return;
            float scale = Math.min(stage.getWidth() / (float) source.getWidth(),
                    stage.getHeight() / (float) source.getHeight());
            float width = source.getWidth() * scale;
            float height = source.getHeight() * scale;
            float left = (stage.getWidth() - width) / 2;
            float top = (stage.getHeight() - height) / 2;
            ProjectStore.Frame frame = draftOrder.get(editorPosition);
            for (int i = 0; i < faces.size(); i++) {
                PhotoEngine.DetectedFace face = faces.get(i);
                float[] box = face.bounds();
                int x = Math.max(0, Math.round(left + box[0] * width));
                int y = Math.max(0, Math.round(top + box[1] * height));
                int right = Math.min(stage.getWidth(), Math.round(left + box[2] * width));
                int bottom = Math.min(stage.getHeight(), Math.round(top + box[3] * height));
                if (right <= x || bottom <= y) continue;
                boolean active = i == activeFace;
                TextView target = text(active ? "✓ " + (i + 1) : String.valueOf(i + 1), 13, INK);
                target.setPadding(dp(5), dp(3), 0, 0);
                target.setShadowLayer(dp(2), 0, dp(1), Color.BLACK);
                GradientDrawable outline = background(active ? 0x30C8D1F5 : 0x20000000,
                        8, active ? ACCENT : Color.WHITE);
                outline.setStroke(dp(active ? 3 : 2), active ? ACCENT : Color.WHITE);
                target.setBackground(outline);
                target.setContentDescription("Face " + (i + 1) + (active ? ", active" : ", use for alignment"));
                target.setSelected(active);
                target.setOnClickListener(view -> {
                    if (!active) saveFrameFace(frame, face.pose(), MainActivity.this::showEditor);
                });
                FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(right - x, bottom - y);
                bounds.leftMargin = x;
                bounds.topMargin = y;
                faceTargets.addView(target, bounds);
            }
        }

        private boolean isCurrent() {
            return !isDestroyed() && pageGeneration == generation;
        }
    }

    private android.graphics.BitmapFactory.Options previewDecodeOptions() {
        android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
        options.inSampleSize = 4;
        return options;
    }

    private void rowOptions(ProjectStore.Frame frame) {
        new AlertDialog.Builder(this).setTitle(dayLabel(frame.day()))
                .setItems(new String[]{"Move to position", "Move to date", "Use as baseplate", "Choose face"}, (dialog, which) -> {
                    if (which == 0) moveToPosition(frame);
                    else if (which == 1) moveToDate(frame);
                    else if (which == 2) openFrameBaseplate(frame, this::showEditor);
                    else chooseFrameFace(frame, this::showEditor);
                }).show();
    }

    private void moveToPosition(ProjectStore.Frame frame) {
        android.widget.EditText number = new android.widget.EditText(this);
        number.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        number.setText(String.valueOf(draftOrder.indexOf(frame) + 1));
        number.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Move to position")
                .setMessage("Enter a position from 1 to " + draftOrder.size() + ".").setView(number)
                .setNegativeButton("Cancel", null).setPositiveButton("Move", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int position;
            try {
                position = Integer.parseInt(number.getText().toString());
            } catch (NumberFormatException invalid) {
                position = 0;
            }
            if (position < 1 || position > draftOrder.size()) {
                number.setError("Enter a position in range");
                return;
            }
            draftOrder.remove(frame);
            draftOrder.add(position - 1, frame);
            editorPosition = position - 1;
            dialog.dismiss();
            showEditor();
        }));
        dialog.show();
    }

    private void moveToDate(ProjectStore.Frame frame) {
        pickDate(frame.day(), day -> {
            ProjectStore.Frame existing = existingFrame(day);
            if (existing != null && existing.id().equals(frame.id())) return;
            Runnable move = () -> updateProject("Moving photo", () -> store.moveToDate(frame, day), () -> {
                selectDay(day);
                showTimeline();
            });
            new AlertDialog.Builder(this).setTitle(existing == null ? "Move photo?" : "Swap photos?")
                    .setMessage(existing == null ? "Move this photo to " + dayLabel(day) + "?"
                            : "Swap the photos for " + dayLabel(frame.day()) + " and " + dayLabel(day) + "?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(existing == null ? "Move" : "Swap", (dialog, which) -> move.run()).show();
        });
    }

    private interface ProjectEdit { void apply() throws Exception; }

    private void updateProject(String title, ProjectEdit edit, Runnable done) {
        run(title, "Saving…", () -> {
            edit.apply();
            return store.snapshot();
        }, updated -> {
            snapshot = updated;
            notice = null;
            done.run();
        });
    }

    private void startBatch() {
        clearBatch();
        notice = null;
        batchDay = today();
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA);
        } else showCamera(null);
    }

    private void showCamera(String cue) {
        page("camera");
        bar("Today’s batch", this::leaveCamera, null, null);
        FrameLayout viewfinder = new FrameLayout(this);
        viewfinder.setBackground(background(PANEL, 24, BORDER));
        viewfinder.setClipToOutline(true);
        PreviewView preview = new PreviewView(this);
        preview.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        preview.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        viewfinder.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        Bitmap referenceImage = snapshot.reference() == null ? null :
                android.graphics.BitmapFactory.decodeFile(store.preview(snapshot.reference()).getAbsolutePath());
        Guide guide = new Guide(referenceImage, store.alignment());
        viewfinder.addView(guide, new FrameLayout.LayoutParams(-1, -1));
        if (referenceImage != null) {
            Button overlay = button("Hide reference", false, () -> {});
            overlay.setOnClickListener(view -> {
                guide.showReference = !guide.showReference;
                guide.invalidate();
                overlay.setText(guide.showReference ? "Hide reference" : "Show reference");
            });
            FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(-2, dp(40),
                    Gravity.TOP | Gravity.END);
            overlayParams.setMargins(0, dp(12), dp(12), 0);
            viewfinder.addView(overlay, overlayParams);
        }
        root.addView(viewfinder, new LinearLayout.LayoutParams(-1, 0, 1));

        TextView hint = text(cue == null ? "Match your eyes to the guide and look straight ahead." : cue,
                15, cue == null ? MUTED : ACCENT);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, dp(10), 0, 0);
        root.addView(hint);

        LinearLayout controls = line();
        controls.setGravity(Gravity.CENTER_VERTICAL);
        batchThumb = new ImageView(this);
        batchThumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        batchThumb.setBackground(background(PANEL, 12, BORDER));
        batchThumb.setClipToOutline(true);
        batchThumb.setContentDescription("Review shots");
        batchThumb.setOnClickListener(view -> chooseBatchWinner(true));
        updateBatchThumb();
        controls.addView(batchThumb, new LinearLayout.LayoutParams(dp(52), dp(52)));

        LinearLayout captureColumn = column();
        captureColumn.setGravity(Gravity.CENTER);
        shutter = button("●", true, this::takeShot);
        shutter.setTextSize(27);
        shutter.setBackground(buttonBackground(true, 40));
        shutter.setContentDescription("Take selfie");
        shutter.setEnabled(false);
        captureColumn.addView(shutter, new LinearLayout.LayoutParams(dp(68), dp(68)));
        photoCount = text(shotCountWithSuggestion(), 13, MUTED);
        photoCount.setGravity(Gravity.CENTER);
        photoCount.setPadding(0, dp(4), 0, 0);
        photoCount.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        captureColumn.addView(photoCount);
        controls.addView(captureColumn, new LinearLayout.LayoutParams(0, -2, 1));
        controls.addView(new View(this), new LinearLayout.LayoutParams(dp(52), 1));
        LinearLayout.LayoutParams captureParams = new LinearLayout.LayoutParams(-1, -2);
        captureParams.topMargin = dp(10);
        root.addView(controls, captureParams);
        finish = addButton("Finish batch", true, () -> chooseBatchWinner(false), 10);
        finish.setEnabled(!batch.isEmpty());
        bindCamera(preview);
    }

    private void bindCamera(PreviewView view) {
        int generation = pageGeneration;
        ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            if (pageGeneration != generation || isDestroyed()) return;
            try {
                cameraProvider = future.get();
                cameraProvider.unbindAll();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(view.getSurfaceProvider());
                int rotation = view.getDisplay() == null ? Surface.ROTATION_0 : view.getDisplay().getRotation();
                camera = new ImageCapture.Builder().setTargetRotation(rotation)
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build();
                cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_FRONT_CAMERA, preview, camera);
                shutter.setEnabled(true);
            } catch (Exception error) {
                camera = null;
                message("The front camera isn’t available. You can still import photos.");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void takeShot() {
        if (camera == null || shooting) return;
        shooting = true;
        shutter.setEnabled(false);
        finish.setEnabled(false);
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
                batch.add(file);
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
                finish.setEnabled(!batch.isEmpty());
                message("Couldn’t take that photo. Try again.");
            }
        });
    }

    private String shotCount() {
        return batch.size() + (batch.size() == 1 ? " photo" : " photos");
    }

    private String shotCountWithSuggestion() {
        String history = getPreferences(MODE_PRIVATE).getString(BATCH_SHOT_HISTORY, "[]");
        return getString(R.string.batch_shot_suggestion, batch.size(), BatchShotAdvice.suggest(history));
    }

    private void updateBatchThumb() {
        batchThumb.setEnabled(!batch.isEmpty());
        if (batch.isEmpty()) return;
        try {
            batchThumb.setImageBitmap(PhotoEngine.decode(batch.get(batch.size() - 1), 160));
        } catch (IOException ignored) {
            batchThumb.setImageDrawable(null);
        }
    }

    private void leaveCamera() {
        if (shooting) return;
        if (batch.isEmpty()) {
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
        if (batch.isEmpty() || shooting) return;
        List<File> submitted = List.copyOf(batch);
        PhotoEngine.Pose reference = snapshot.reference() == null ? null : snapshot.reference().pose();
        PhotoEngine.Pose target = store.alignment();
        run("Picking today’s photo", "Checking " + shotCount() + "…", () -> {
            List<PhotoEngine.Choice> ranked = new ArrayList<>();
            try (PhotoEngine.Detector detector = PhotoEngine.detector(this)) {
                for (File file : submitted) {
                    PhotoEngine.Pose pose = null;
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
            choices = ranked;
            PhotoEngine.Choice best = ranked.get(0);
            confirmBatchWinner = ranked.size() > 1 && PhotoEngine.needsWinnerConfirmation(best, ranked.get(1));
            if (review) showChoices(null);
            else if (best.cue() == null && !confirmBatchWinner) reviewBatchChoice(best);
            else showChoices(best.cue());
        }, error -> {
            showCamera(null);
            showError(error);
        });
    }

    private void reviewBatchChoice(PhotoEngine.Choice choice) {
        page("batchAlignment");
        new AlignmentReview(
                List.of(new AlignmentCandidate(choice.file(), choice.pose(), batchDay)),
                () -> showChoices(null), "Save to timeline", () -> saveChoice(choice)).show();
    }

    private void saveChoice(PhotoEngine.Choice choice) {
        LocalDate day = batchDay;
        List<File> submitted = List.copyOf(batch);
        run("Saving today’s photo", "Aligning the selected shot…", () -> {
            ProjectStore.Candidate candidate = ProjectStore.candidate(choice.file(), "Today’s photo", day, choice.pose());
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
            progress("Saving the original to your gallery…");
            try {
                GalleryExport.save(getContentResolver(), store.original(winner), winner);
                return new BatchSave(updated, true);
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("Facelapse", "Couldn’t save the winning photo to the gallery", error);
                return new BatchSave(updated, false);
            }
        }, saved -> {
            snapshot = saved.snapshot();
            batch.clear();
            choices = List.of();
            confirmBatchWinner = false;
            selectDay(day);
            showSaved(saved.gallerySaved());
        }, error -> {
            showChoices("Couldn’t save the photo. You can try again.");
            showError(error);
        });
    }

    private void showSaved(boolean gallerySaved) {
        page("saved");
        bar("Saved for today", this::showTimeline, null, null);
        ProjectStore.Frame frame = snapshot.frames().get(selected);
        ImageView image = imagePanel();
        image.setImageBitmap(android.graphics.BitmapFactory.decodeFile(store.preview(frame).getAbsolutePath()));
        image.setContentDescription("The photo saved for " + dayLabel(frame.day()));
        root.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
        String galleryStatus = gallerySaved ? "Original saved to gallery" : "Gallery copy couldn’t be saved";
        TextView label = text(dayLabel(frame.day()) + " · " + galleryStatus, 15, MUTED);
        label.setPadding(dp(2), dp(10), 0, 0);
        root.addView(label);
        addButton("View timeline", true, this::showTimeline, 14);
        if (!gallerySaved) addButton("Retry gallery save", false, () -> retryGallerySave(frame), 8);
    }

    private void retryGallerySave(ProjectStore.Frame frame) {
        run("Saving to gallery", "Copying the full-resolution photo…", () ->
                GalleryExport.save(getContentResolver(), store.original(frame), frame),
                result -> showSaved(true), error -> {
                    showSaved(false);
                    showError(error);
                });
    }

    private void showChoices(String cue) {
        page("choices");
        bar(confirmBatchWinner ? "Confirm today’s photo" : cue == null ? "Choose a photo" : "Try another shot",
                () -> showCamera(cue), null, null);
        String prompt = confirmBatchWinner ? "The top shots scored closely. Choose which photo to save." : cue;
        if (prompt != null) {
            TextView hint = text(prompt, 17, ACCENT);
            hint.setPadding(0, 0, 0, dp(10));
            root.addView(hint);
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = column();
        scroll.addView(list);
        for (int i = 0; i < choices.size(); i++) {
            PhotoEngine.Choice choice = choices.get(i);
            int number = batch.indexOf(choice.file()) + 1;
            String label = (i == 0 ? "Best match · " : "") + "Shot " + number;
            addPhotoRow(list, choice.file(), choice.pose(), label, "Review", () -> reviewBatchChoice(choice));
            if (choice.pose() == null) {
                list.addView(button("Choose face in shot " + number, false, () -> chooseFace(
                        choice.file(), store.alignment(), false, () -> showChoices(cue), selectedPose -> {
                            PhotoEngine.Pose reference = snapshot.reference() == null
                                    ? null : snapshot.reference().pose();
                            List<PhotoEngine.Choice> updated = new ArrayList<>(choices);
                            updated.set(updated.indexOf(choice),
                                    PhotoEngine.score(choice.file(), selectedPose, reference, store.alignment()));
                            choices = updated;
                            showChoices(cue);
                        })));
            }
        }
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addButton("Keep shooting", true, () -> showCamera(cue), 10);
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

    private void scanImport(List<Uri> uris) {
        clearImport();
        importStage = new File(getCacheDir(), "import-" + UUID.randomUUID());
        File stage = importStage;
        run("Preparing your photos", "Reading photos and capture dates…",
                () -> ProjectStore.scan(this, uris, stage, snapshot.dayStart(),
                        count -> progress("Checked " + count + (count == 1 ? " photo…" : " photos…"))),
                scan -> {
                    unreadable = scan.unreadable();
                    groupImport(scan.ready());
                    advanceImport();
                }, error -> {
                    clearImport();
                    showTimeline();
                    showError(error);
                });
    }

    private void groupImport(List<ProjectStore.Candidate> photos) {
        List<ProjectStore.Candidate> unknown = new ArrayList<>();
        TreeMap<LocalDate, List<ProjectStore.Candidate>> days = new TreeMap<>();
        for (ProjectStore.Candidate photo : photos) {
            if (photo.day() == null) unknown.add(photo);
            else days.computeIfAbsent(photo.day(), day -> new ArrayList<>()).add(photo);
        }
        List<ProjectStore.Candidate> queue = new ArrayList<>();
        PhotoEngine.Pose reference = snapshot.reference() == null ? null : snapshot.reference().pose();
        PhotoEngine.Pose target = store.alignment();
        for (var entry : days.entrySet()) {
            List<ProjectStore.Candidate> group = entry.getValue();
            Map<ProjectStore.Candidate, PhotoEngine.Choice> scores = new HashMap<>();
            for (ProjectStore.Candidate photo : group) {
                scores.put(photo, PhotoEngine.score(photo.file(), photo.pose(), reference, target));
            }
            group.sort(PhotoEngine.bestFirst(photo -> scores.get(photo).score()));
            importAlternatives.put(entry.getKey(), group);
            alternatives += group.size() - 1;
            boolean ambiguous = group.stream().anyMatch(ProjectStore.Candidate::dateOnly)
                    && group.stream().anyMatch(ProjectStore.Candidate::shifted);
            if (ambiguous) {
                queue.add(group.stream().filter(photo -> !photo.shifted()).findFirst().orElseThrow());
                queue.add(group.stream().filter(ProjectStore.Candidate::shifted).findFirst().orElseThrow());
                alternatives--;
            } else {
                ProjectStore.Candidate first = group.get(0);
                group.stream().filter(photo -> !first.digest().equals(photo.digest())).findFirst()
                        .filter(second -> PhotoEngine.needsWinnerConfirmation(scores.get(first), scores.get(second))
                                || needsMeshBaseplate(first.pose(), reference))
                        .ifPresent(second -> closeImportWinners.add(entry.getKey()));
                queue.add(first);
            }
        }
        queue.addAll(unknown);
        importQueue = queue;
    }

    private static boolean needsMeshBaseplate(PhotoEngine.Pose pose, PhotoEngine.Pose reference) {
        return pose != null && pose.anchors() != null && (reference == null || reference.anchors() == null);
    }

    private void advanceImport() {
        while (importPosition < importQueue.size()) {
            ProjectStore.Candidate photo = importQueue.get(importPosition);
            LocalDate day = photo.day();
            if (identicalOn(day, photo) || keepSavedOnConflict && existingFrame(day) != null) {
                skipped++;
                importPosition++;
                continue;
            }
            if (day == null || occupied(day) || closeImportWinners.contains(day)
                    || (photo.pose() == null && !ProjectDay.isOrdered(day))) {
                reviewing = photo;
                reviewDate = day;
                showImportReview();
                return;
            }
            incoming.put(day, photo);
            importPosition++;
        }
        showImportSummary();
    }

    private ProjectStore.Frame existingFrame(LocalDate date) {
        if (date == null) return null;
        for (ProjectStore.Frame frame : snapshot.frames()) if (frame.day().equals(date)) return frame;
        return null;
    }

    private boolean occupied(LocalDate date) {
        return date != null && (incoming.containsKey(date) || existingFrame(date) != null);
    }

    private boolean identicalOn(LocalDate date, ProjectStore.Candidate photo) {
        if (date == null) return false;
        ProjectStore.Candidate staged = incoming.get(date);
        if (staged != null) return staged.digest().equals(photo.digest());
        ProjectStore.Frame existing = existingFrame(date);
        return existing != null && existing.digest().equals(photo.digest());
    }

    private void showImportReview() {
        page("importReview");
        boolean conflict = occupied(reviewDate);
        boolean closeWinner = closeImportWinners.contains(reviewing.day());
        PhotoEngine.Pose reference = snapshot.reference() == null ? null : snapshot.reference().pose();
        boolean missingBaseplate = needsMeshBaseplate(reviewing.pose(), reference);
        bar(reviewDate == null ? "Choose a date" : conflict ? "Review duplicate date"
                : closeWinner ? "Confirm batch photo" : "Review photo", null, null, null);
        TextView reason = text(reviewDate == null ? "We couldn’t find a capture date for this photo."
                : conflict ? (reviewing.shifted() && incoming.containsKey(reviewDate)
                        ? "A late-night batch overlaps a photo with no capture time. Keep one or change its date."
                        : "There’s already a photo for this date.")
                : closeWinner ? (missingBaseplate ? "Set a baseplate to rank future batches by facial anchors. Choose a photo for this batch."
                        : "The top shots scored closely. Review the crops and choose a photo.")
                : reviewing.pose() == null ? "Choose a face or keep this photo centered."
                : "Review the updated crop before using this photo.", 15, MUTED);
        root.addView(reason);
        TextView fileName = text(reviewing.name(), 13, MUTED);
        fileName.setMaxLines(1);
        fileName.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        fileName.setPadding(0, dp(4), 0, dp(12));
        root.addView(fileName);

        LinearLayout previewRow = line();
        previewRow.setBaselineAligned(false);
        if (conflict) {
            LinearLayout compareLabels = line();
            compareLabels.addView(text("Current photo", 13, MUTED), new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.addView(text("Imported photo", 13, MUTED), new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.setPadding(0, 0, 0, dp(6));
            root.addView(compareLabels);
            ProjectStore.Candidate staged = incoming.get(reviewDate);
            ProjectStore.Frame existing = existingFrame(reviewDate);
            ImageView current = imagePanel();
            if (staged != null) showRendered(current, staged.file(), staged.pose());
            else current.setImageBitmap(android.graphics.BitmapFactory.decodeFile(store.preview(existing).getAbsolutePath()));
            current.setContentDescription("Current photo for " + dayLabel(reviewDate));
            LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1);
            left.rightMargin = dp(6);
            previewRow.addView(current, left);
        }
        ImageView candidate = imagePanel();
        showRendered(candidate, reviewing.file(), reviewing.pose());
        candidate.setContentDescription("Incoming photo, " + reviewing.name());
        previewRow.addView(candidate, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(previewRow, new LinearLayout.LayoutParams(-1, 0, 1));
        List<ProjectStore.Candidate> group = importAlternatives.getOrDefault(reviewing.day(), List.of());
        if (group.size() > 1) addButton("Compare batch photos", false, () -> {
            ScrollView scroll = new ScrollView(this);
            LinearLayout list = column();
            scroll.addView(list);
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Choose a shot")
                    .setView(scroll).setNegativeButton("Cancel", null).create();
            for (ProjectStore.Candidate photo : group) {
                addPhotoRow(list, photo.file(), photo.pose(), photo.name(), "Review", () -> {
                    reviewing = photo;
                    dialog.dismiss();
                    showImportReview();
                });
            }
            dialog.show();
        }, 8);
        if (reviewing.pose() == null) {
            addButton("Choose face", false, () -> chooseFace(reviewing.file(), store.alignment(), false,
                    this::showImportReview, selectedPose -> {
                        reviewing = reviewing.withPose(selectedPose);
                        showImportReview();
                    }), 8);
        }

        addButton(reviewDate == null ? "Set photo date" : dayLabel(reviewDate) + " · Change date", false,
                () -> pickDate(reviewDate == null ? LocalDate.now() : reviewDate, date -> {
                    reviewDate = date;
                    showImportReview();
                }), 10);
        Button accept = addButton(conflict ? "Replace photo" : "Use photo", true, () -> {
            incoming.put(reviewDate, reviewing);
            importPosition++;
            advanceImport();
        }, 8);
        accept.setEnabled(reviewDate != null);
        addButton(conflict ? "Keep existing photo" : "Skip photo", false, () -> {
            skipped++;
            importPosition++;
            advanceImport();
        }, 8);
        if (existingFrame(reviewDate) != null && importPosition + 1 < importQueue.size()) {
            addButton("Keep all saved photos", false, () -> {
                keepSavedOnConflict = true;
                skipped++;
                importPosition++;
                advanceImport();
            }, 8);
        }
        if (importPosition + 1 < importQueue.size()) {
            TextView remaining = text("Photo " + (importPosition + 1) + " of " + importQueue.size(), 13, MUTED);
            remaining.setGravity(Gravity.CENTER);
            root.addView(remaining);
        }
    }

    private void showImportSummary() {
        page("importSummary");
        bar("Review import", null, null, null);
        LinearLayout summary = card();
        summary.addView(text(incoming.isEmpty() ? "No new photos" : incoming.size()
                + (incoming.size() == 1 ? " photo ready" : " photos ready"), 26, INK));
        if (!incoming.isEmpty()) {
            long undated = incoming.keySet().stream().filter(ProjectDay::isOrdered).count();
            if (undated > 0) paddedText(summary, undated + " in the undated sequence");
            LocalDate firstDated = incoming.keySet().stream().filter(date -> !ProjectDay.isOrdered(date))
                    .findFirst().orElse(null);
            if (firstDated != null) paddedText(summary, dayLabel(firstDated) + " – " + dayLabel(incoming.lastKey()));
        }
        if (alternatives > 0) paddedText(summary, alternatives == 1
                ? "Picked the best shot from one batch" : "Best matches picked from " + alternatives + " extra shots");
        if (skipped > 0) paddedText(summary, skipped + (skipped == 1 ? " photo skipped" : " photos skipped"));
        if (unreadable > 0) paddedText(summary, "Couldn’t read " + unreadable
                + (unreadable == 1 ? " item" : " items"));
        root.addView(summary);
        root.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
        if (incoming.isEmpty()) {
            addButton("Back to timeline", true, () -> {
                clearImport();
                showTimeline();
            }, 12);
        } else {
            addButton("Review alignment", true, this::reviewImportAlignment, 12);
            addButton("Cancel import", false, () -> {
                clearImport();
                showTimeline();
            }, 8);
        }
    }

    private void reviewImportAlignment() {
        List<AlignmentCandidate> candidates = new ArrayList<>();
        incoming.forEach((date, photo) -> candidates.add(new AlignmentCandidate(photo.file(), photo.pose(), date)));
        page("importAlignment");
        String action = candidates.size() == 1 ? "Add to timeline" : "Add " + candidates.size() + " photos";
        new AlignmentReview(candidates, this::showImportSummary, action, this::commitImport).show();
    }

    private record AlignmentCandidate(File source, PhotoEngine.Pose pose, LocalDate day) {}

    private final class AlignmentReview {
        private final List<AlignmentCandidate> candidates;
        private final Runnable back;
        private final String confirmLabel;
        private final Runnable confirm;
        private final int generation = pageGeneration;
        private final PhotoEngine.Pose target = store.alignment();
        private final ImageView candidate = new ImageView(MainActivity.this);
        private TextView frameLabel;
        private Button confirmButton;
        private int position;
        private boolean loading;

        AlignmentReview(List<AlignmentCandidate> candidates, Runnable back, String confirmLabel, Runnable confirm) {
            this.candidates = candidates;
            this.back = back;
            this.confirmLabel = confirmLabel;
            this.confirm = confirm;
        }

        void show() {
            bar("Review alignment", back, null, null);
            FrameLayout stage = new FrameLayout(MainActivity.this);
            stage.setBackground(background(PANEL, 24, BORDER));
            stage.setClipToOutline(true);
            ProjectStore.Frame reference = snapshot.reference();
            if (reference != null) {
                ImageView baseplate = new ImageView(MainActivity.this);
                baseplate.setScaleType(ImageView.ScaleType.FIT_CENTER);
                baseplate.setContentDescription("Baseplate");
                stage.addView(baseplate, new FrameLayout.LayoutParams(-1, -1));
                showRendered(baseplate, store.original(reference), reference.pose(), target);
                candidate.setAlpha(0.5f);
            }
            candidate.setScaleType(ImageView.ScaleType.FIT_CENTER);
            stage.addView(candidate, new FrameLayout.LayoutParams(-1, -1));
            root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
            if (reference != null) {
                addOpacityControls(candidate);
            } else {
                paddedText(root, "No baseplate yet. This is the crop that will be saved.");
            }

            frameLabel = text("", 14, INK);
            frameLabel.setPadding(0, dp(8), 0, dp(4));
            root.addView(frameLabel);
            if (candidates.size() > 1) {
                SeekBar photos = comparisonSlider(candidates.size() - 1, "Choose a photo to preview",
                        this::select);
                root.addView(photos, new LinearLayout.LayoutParams(-1, dp(44)));
            }
            confirmButton = addButton(confirmLabel, true, confirm, 8);
            String backLabel = screen.equals("importAlignment") ? "Back to import" : "Choose another shot";
            addButton(backLabel, false, back, 8);
            select(0);
        }

        private void addOpacityControls(ImageView photo) {
            LinearLayout sliderRow = line();
            sliderRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView opacity = text(getString(R.string.compare_opacity, 50), 14, MUTED);
            sliderRow.addView(opacity);
            SeekBar blend = comparisonSlider(100, "New photo opacity", true, value -> {
                photo.setAlpha(value / 100f);
                opacity.setText(getString(R.string.compare_opacity, value));
            });
            blend.setProgress(50);
            sliderRow.addView(blend, new LinearLayout.LayoutParams(0, dp(44), 1));
            root.addView(sliderRow);

            LinearLayout presets = line();
            addAction(presets, "Baseplate", () -> blend.setProgress(0));
            addAction(presets, "Blend", () -> blend.setProgress(50));
            addAction(presets, "New photo", () -> blend.setProgress(100));
            root.addView(presets);
        }

        private void select(int index) {
            position = index;
            frameLabel.setText(dayLabel(candidates.get(index).day())
                    + (candidates.size() > 1 ? " · " + (index + 1) + " / " + candidates.size() : ""));
            confirmButton.setEnabled(false);
            if (!loading) load();
        }

        private void load() {
            loading = true;
            int requested = position;
            AlignmentCandidate photo = candidates.get(requested);
            worker.execute(() -> {
                Bitmap rendered = null;
                try {
                    rendered = PhotoEngine.render(photo.source(), photo.pose(), target,
                            PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT, 2000);
                } catch (IOException | RuntimeException error) {
                    android.util.Log.w("Facelapse", "Review preview unavailable", error);
                }
                Bitmap bitmap = rendered;
                main.post(() -> {
                    if (isDestroyed() || pageGeneration != generation || requested != position) {
                        if (bitmap != null) bitmap.recycle();
                        if (!isDestroyed() && pageGeneration == generation) load();
                        return;
                    }
                    loading = false;
                    candidate.setImageBitmap(bitmap);
                    candidate.setContentDescription("New photo for " + dayLabel(photo.day()));
                    if (bitmap != null) {
                        confirmButton.setEnabled(true);
                    } else {
                        frameLabel.setText("Preview unavailable");
                    }
                });
            });
        }
    }

    private void commitImport() {
        List<ProjectStore.Selection> photos = new ArrayList<>();
        incoming.forEach((date, photo) -> photos.add(new ProjectStore.Selection(photo, date)));
        run("Adding photos", "Saving aligned previews…", () -> {
            store.save(photos, count -> progress("Saved " + count + " of " + photos.size() + " photos…"));
            return store.snapshot();
        }, updated -> {
            snapshot = updated;
            selectDay(photos.get(photos.size() - 1).day());
            clearImport();
            notice = photos.size() == 1 ? "1 photo added" : photos.size() + " photos added";
            showTimeline();
        }, error -> {
            showImportSummary();
            showError(error);
        });
    }

    private void clearImport() {
        File stage = importStage;
        importStage = null;
        importPosition = 0;
        unreadable = 0;
        skipped = 0;
        alternatives = 0;
        keepSavedOnConflict = false;
        importAlternatives.clear();
        closeImportWinners.clear();
        importQueue = List.of();
        incoming.clear();
        reviewing = null;
        if (stage != null) worker.execute(() -> deleteStage(stage));
    }

    private static void deleteStage(File stage) {
        File[] files = stage.listFiles();
        if (files != null) for (File file : files) file.delete();
        stage.delete();
    }

    private void selectDay(LocalDate day) {
        List<ProjectStore.Frame> updated = snapshot.frames();
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).day().equals(day)) {
                selected = i;
                return;
            }
        }
        selected = Math.max(0, updated.size() - 1);
    }

    private void showExport() {
        List<ProjectStore.Frame> available = snapshot.frames();
        if (available.isEmpty()) return;
        page("export");
        bar("Export video", this::showTimeline, null, null);
        LinearLayout settings = card();
        LocalDate[] dates = {available.stream().map(ProjectStore.Frame::day).min(LocalDate::compareTo).orElseThrow(),
                available.stream().map(ProjectStore.Frame::day).max(LocalDate::compareTo).orElseThrow()};
        paddedText(settings, "Date range");
        Button from = button("From  " + dayLabel(dates[0]), false, () -> {});
        Button to = button("Through  " + dayLabel(dates[1]), false, () -> {});
        from.setOnClickListener(view -> pickDate(dates[0], day -> {
            dates[0] = day;
            from.setText("From  " + DATE.format(day));
        }));
        to.setOnClickListener(view -> pickDate(dates[1], day -> {
            dates[1] = day;
            to.setText("Through  " + DATE.format(day));
        }));
        settings.addView(from, new LinearLayout.LayoutParams(-1, dp(48)));
        settings.addView(to, new LinearLayout.LayoutParams(-1, dp(48)));
        paddedText(settings, "Timeline settings");
        paddedText(settings, presentation.framing().label + " · "
                + getString(R.string.timeline_zoom, presentation.zoom()) + " · "
                + offsetLabel(true, presentation.crop().x()) + " · "
                + offsetLabel(false, presentation.crop().y()) + " · "
                + getString(R.string.timeline_speed, presentation.speed()));

        ScrollView scroll = new ScrollView(this);
        scroll.addView(settings);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        addButton("Save MP4", true, () -> {
            if (photosInRange(dates[0], dates[1]).isEmpty()) {
                message("Choose a date range that contains photos.");
                return;
            }
            pendingExport = new ExportSpec(dates[0], dates[1], presentation);
            videoDestination.launch("Facelapse-" + LocalDate.now() + ".mp4");
        }, 12);
    }

    private List<ProjectStore.Frame> photosInRange(LocalDate from, LocalDate through) {
        List<ProjectStore.Frame> photos = new ArrayList<>();
        for (ProjectStore.Frame photo : snapshot.frames()) {
            if (!photo.day().isBefore(from) && !photo.day().isAfter(through)) photos.add(photo);
        }
        return photos;
    }

    private void exportPendingVideo(Uri destination) {
        ExportSpec spec = pendingExport;
        pendingExport = null;
        List<ProjectStore.Frame> photos = photosInRange(spec.from(), spec.through());
        run("Exporting video", "Preparing the video…", () -> {
            File output = File.createTempFile("facelapse-", ".mp4", getCacheDir());
            try {
                VideoExporter.export(store, photos, spec.presentation(), output,
                        count -> progress("Rendered " + count + " of " + photos.size() + " photos…"));
                try (OutputStream stream = getContentResolver().openOutputStream(destination, "wt")) {
                    if (stream == null) throw new IOException("Couldn’t open the selected location.");
                    Files.copy(output.toPath(), stream);
                }
            } finally {
                output.delete();
            }
            return destination;
        }, uri -> {
            notice = "Video saved";
            showTimeline();
            new AlertDialog.Builder(this).setTitle("Video saved")
                    .setNegativeButton("Done", null)
                    .setPositiveButton("Open video", (dialog, which) -> {
                        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        try {
                            startActivity(view);
                        } catch (android.content.ActivityNotFoundException error) {
                            message("You can open your saved video from the Files app.");
                        }
                    }).show();
        }, error -> {
            showExport();
            showError(error);
        });
    }

    private void pickDate(LocalDate initial, Consumer<LocalDate> selection) {
        if (ProjectDay.isOrdered(initial)) initial = LocalDate.now();
        DatePickerDialog picker = new DatePickerDialog(this, (view, year, month, day) ->
                selection.accept(LocalDate.of(year, month + 1, day)),
                initial.getYear(), initial.getMonthValue() - 1, initial.getDayOfMonth());
        picker.show();
    }

    private void clearBatch() {
        List<File> discarded = List.copyOf(batch);
        batch.clear();
        choices = List.of();
        confirmBatchWinner = false;
        worker.execute(() -> ProjectStore.discardDrafts(discarded));
    }

    private <T> void run(String title, String status, Callable<T> operation, Consumer<T> complete) {
        run(title, status, operation, complete, error -> {
            showTimeline();
            showError(error);
        });
    }

    private <T> void run(String title, String status, Callable<T> operation, Consumer<T> complete,
                         Consumer<Exception> failure) {
        busy = true;
        page("busy");
        bar(title, null, null, null);
        LinearLayout panel = card();
        ProgressBar spinner = new ProgressBar(this);
        spinner.setIndeterminateTintList(ColorStateList.valueOf(ACCENT));
        panel.addView(spinner, new LinearLayout.LayoutParams(dp(32), dp(32)));
        progress = text(status, 16, MUTED);
        progress.setPadding(0, dp(14), 0, 0);
        panel.addView(progress);
        root.addView(panel);
        worker.submit(() -> {
            try {
                T result = operation.call();
                main.post(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    complete.accept(result);
                });
            } catch (Exception error) {
                android.util.Log.e("Facelapse", title, error);
                main.post(() -> {
                    if (isDestroyed()) return;
                    busy = false;
                    failure.accept(error);
                });
            }
        });
    }

    private void progress(String status) {
        main.post(() -> {
            if (busy && !isDestroyed()) progress.setText(status);
        });
    }

    private void showError(Exception error) {
        String detail = error.getLocalizedMessage();
        if (detail == null || detail.isBlank() || detail.startsWith("java.") || detail.contains(getPackageName())) {
            detail = "Try again. Your saved timeline is still available.";
        }
        new AlertDialog.Builder(this).setTitle("Couldn’t finish").setMessage(detail)
                .setPositiveButton("OK", null).show();
    }

    private void message(String value) {
        new AlertDialog.Builder(this).setMessage(value).setPositiveButton("OK", null).show();
    }

    private void page(String name) {
        if (screen.equals("camera") && cameraProvider != null) {
            cameraProvider.unbindAll();
            camera = null;
        }
        stopPlayback();
        screen = name;
        pageGeneration++;
        root = column();
        root.setBackgroundColor(BACKGROUND);
        root.setPadding(dp(20), dp(10), dp(20), dp(14));
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout());
                view.setPadding(dp(20) + bars.left, dp(10) + bars.top,
                        dp(20) + bars.right, dp(14) + bars.bottom);
            } else {
                view.setPadding(dp(20) + insets.getSystemWindowInsetLeft(), dp(10) + insets.getSystemWindowInsetTop(),
                        dp(20) + insets.getSystemWindowInsetRight(), dp(14) + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
    }

    private void bar(String title, Runnable back, String action, Runnable onAction) {
        LinearLayout header = line();
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(10));
        if (back != null) {
            Button up = button("‹", false, back);
            up.setTextSize(29);
            up.setContentDescription("Back");
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(44), dp(44));
            params.rightMargin = dp(10);
            header.addView(up, params);
        }
        TextView heading = text(title, title.equals("Facelapse") ? 32 : 25, INK);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setLetterSpacing(-0.025f);
        heading.setAccessibilityHeading(true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        if (action != null) header.addView(button(action, false, onAction),
                new LinearLayout.LayoutParams(-2, dp(44)));
        if (screen.equals("timeline")) {
            Button settings = button("⚙", false, () -> {});
            settings.setOnClickListener(this::showMainMenu);
            settings.setContentDescription("Main menu");
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(48), dp(44));
            if (action != null) params.leftMargin = dp(6);
            header.addView(settings, params);
        }
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout line() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    private LinearLayout card() {
        LinearLayout card = column();
        card.setBackground(background(PANEL, 24, BORDER));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        return card;
    }

    private TextView text(String value, int size, int color) {
        TextView label = new TextView(this);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    private void paddedText(LinearLayout container, String value) {
        TextView label = text(value, 15, MUTED);
        label.setPadding(0, dp(12), 0, dp(3));
        container.addView(label);
    }

    private Button button(String label, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{MUTED, primary ? DARK_INK : INK}));
        button.setStateListAnimator(null);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(0);
        button.setMinimumHeight(0);
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setBackground(buttonBackground(primary, 16));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private void addAction(LinearLayout row, String label, Runnable action) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(50), 1);
        if (row.getChildCount() > 0) params.leftMargin = dp(8);
        row.addView(button(label, false, action), params);
    }

    private Button addButton(String label, boolean primary, Runnable click, int margin) {
        Button button = button(label, primary, click);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(52));
        params.topMargin = dp(margin);
        root.addView(button, params);
        return button;
    }

    private android.graphics.drawable.Drawable buttonBackground(boolean primary, int radius) {
        android.graphics.drawable.StateListDrawable states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, background(PANEL, radius, BORDER));
        states.addState(new int[]{}, new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(primary ? 0x22151b2e : 0x25c8d1f5),
                background(primary ? ACCENT : PANEL, radius, primary ? 0 : BORDER), null));
        return states;
    }

    private GradientDrawable background(int fill, int radius, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(radius));
        if (border != 0) shape.setStroke(dp(1), border);
        return shape;
    }

    private ImageView imagePanel() {
        ImageView view = new ImageView(this);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setBackground(background(PANEL, 20, BORDER));
        view.setClipToOutline(true);
        return view;
    }

    private void addPhotoRow(LinearLayout list, File filename, PhotoEngine.Pose pose,
                             String description, String action, Runnable click) {
        LinearLayout row = line();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(background(PANEL, 18, BORDER));
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        ImageView photo = imagePanel();
        showRendered(photo, filename, pose);
        photo.setContentDescription(description);
        row.addView(photo, new LinearLayout.LayoutParams(dp(58), dp(76)));
        TextView label = text(description, 15, INK);
        label.setPadding(dp(10), 0, dp(6), 0);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(button(action, false, click), new LinearLayout.LayoutParams(-2, dp(44)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(8);
        list.addView(row, params);
    }

    private void openFrameBaseplate(ProjectStore.Frame frame, Runnable returnTo) {
        if (frame.pose() != null && (frame.pose().anchors() != null || !PhotoEngine.usesHermes(this))) {
            previewBaseplate(frame, null);
        } else {
            File source = store.original(frame);
            chooseFace(source, null, true, returnTo, selectedPose -> previewBaseplate(null,
                    new ProjectStore.Candidate(source, "", frame.day(), frame.digest(), selectedPose, false, false)));
        }
    }

    private void chooseFrameFace(ProjectStore.Frame frame, Runnable returnTo) {
        chooseFace(store.original(frame), store.alignment(), false, returnTo,
                selectedPose -> saveFrameFace(frame, selectedPose, returnTo));
    }

    private void saveFrameFace(ProjectStore.Frame frame, PhotoEngine.Pose pose, Runnable returnTo) {
        run("Updating face", "Saving the new crop…", () -> {
            store.selectFace(frame, pose);
            return store.snapshot();
        }, updated -> {
            snapshot = updated;
            thumbnails.evictAll();
            selectDay(frame.day());
            ProjectStore.Frame replacement = updated.frames().get(selected);
            int position = draftOrder.indexOf(frame);
            if (position >= 0) draftOrder.set(position, replacement);
            returnTo.run();
        }, error -> {
            returnTo.run();
            showError(error);
        });
    }

    private record FaceOption(PhotoEngine.Pose pose, Bitmap thumbnail) {}

    private void chooseFace(File file, PhotoEngine.Pose target, boolean isBaseplate,
                            Runnable returnTo, Consumer<PhotoEngine.Pose> complete) {
        run("Choose face", "Finding faces with visible eyes…", () -> {
            try (PhotoEngine.Detector detector = PhotoEngine.detector(this)) {
                List<PhotoEngine.DetectedFace> faces = PhotoEngine.selectableFaces(PhotoEngine.detect(file, detector));
                if (faces.isEmpty()) throw new IOException("No face has two usable eye landmarks.");
                Bitmap source = PhotoEngine.decode(file, 540);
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
                if (options.stream().noneMatch(option -> option.thumbnail() == source)) source.recycle();
                return options;
            }
        }, options -> {
            returnTo.run();
            showFacePicker(file, target, isBaseplate, options, complete);
        }, error -> {
            returnTo.run();
            showError(error);
        });
    }

    private void showFacePicker(File file, PhotoEngine.Pose target, boolean isBaseplate,
                                List<FaceOption> options, Consumer<PhotoEngine.Pose> complete) {
        LinearLayout content = column();
        content.setPadding(dp(16), 0, dp(16), 0);
        ImageView preview = imagePanel();
        preview.setContentDescription("Aligned crop preview");
        content.addView(preview, new LinearLayout.LayoutParams(-1, dp(220)));
        android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
        LinearLayout faces = line();
        scroll.addView(faces);
        content.addView(scroll);

        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Choose face to align").setView(content)
                .setNegativeButton("Cancel", null).setPositiveButton("Use face", null).create();
        FaceOption[] selection = {options.get(0)};
        List<ImageView> thumbnails = new ArrayList<>();
        Consumer<FaceOption> update = option -> {
            selection[0] = option;
            for (int index = 0; index < thumbnails.size(); index++) {
                ImageView thumbnail = thumbnails.get(index);
                boolean active = options.get(index) == option;
                thumbnail.setSelected(active);
                thumbnail.setBackground(background(PANEL, 10, active ? ACCENT : BORDER));
            }
            showRendered(preview, file, option.pose(), isBaseplate ? option.pose() : target);
        };
        for (FaceOption option : options) {
            ImageView thumbnail = imagePanel();
            thumbnails.add(thumbnail);
            thumbnail.setContentDescription("Face " + thumbnails.size());
            thumbnail.setImageBitmap(option.thumbnail());
            thumbnail.setPadding(dp(3), dp(3), dp(3), dp(3));
            thumbnail.setOnClickListener(view -> update.accept(option));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(72), dp(72));
            params.setMargins(0, dp(8), dp(8), 0);
            faces.addView(thumbnail, params);
        }
        dialog.show();
        update.accept(selection[0]);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            dialog.dismiss();
            complete.accept(selection[0].pose());
        });
    }

    private void showRendered(ImageView image, File file, PhotoEngine.Pose pose) {
        showRendered(image, file, pose, store.alignment());
    }

    private void showRendered(ImageView image, File file, PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        int generation = pageGeneration;
        worker.execute(() -> {
            try {
                Bitmap bitmap = PhotoEngine.render(file, pose, target, 270, 360, 1100);
                main.post(() -> {
                    if (pageGeneration == generation && !isDestroyed()) image.setImageBitmap(bitmap);
                    else bitmap.recycle();
                });
            } catch (IOException unreadable) {
                android.util.Log.w("Facelapse", "Preview unavailable", unreadable);
            }
        });
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override protected void onStop() {
        stopPlayback();
        super.onStop();
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        clearBatch();
        clearImport();
        clearBaseplate();
        worker.shutdown();
        super.onDestroy();
    }

    private final class Guide extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Bitmap reference;
        private final RectF overlayBounds = new RectF();
        private final float[] eyes;
        private boolean showReference = true;

        Guide(Bitmap reference, PhotoEngine.Pose target) {
            super(MainActivity.this);
            this.reference = reference;
            eyes = PhotoEngine.targetEyes(target, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w == 0 || h == 0) return;
            float frameWidth = Math.min(w, h * 0.75f);
            float frameHeight = frameWidth * 4f / 3f;
            float left = (w - frameWidth) / 2f;
            float top = (h - frameHeight) / 2f;
            if (reference != null && showReference) {
                paint.setAlpha(72);
                canvas.save();
                canvas.scale(-1, 1, w / 2, h / 2);
                overlayBounds.set(left, top, left + frameWidth, top + frameHeight);
                canvas.drawBitmap(reference, null, overlayBounds, paint);
                canvas.restore();
            }
            float eye1X = left + frameWidth * (1 - eyes[0] / PhotoEngine.PREVIEW_WIDTH);
            float eye1Y = top + frameHeight * eyes[1] / PhotoEngine.PREVIEW_HEIGHT;
            float eye2X = left + frameWidth * (1 - eyes[2] / PhotoEngine.PREVIEW_WIDTH);
            float eye2Y = top + frameHeight * eyes[3] / PhotoEngine.PREVIEW_HEIGHT;
            paint.setColor(ACCENT);
            paint.setAlpha(210);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(eye1X, eye1Y, dp(9), paint);
            canvas.drawCircle(eye2X, eye2Y, dp(9), paint);
            paint.setStyle(Paint.Style.FILL);
        }
    }
}
