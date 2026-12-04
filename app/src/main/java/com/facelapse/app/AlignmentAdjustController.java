package com.facelapse.app;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.Locale;

/**
 * Interactive per-frame manual alignment screen (horizontal, vertical, zoom, tilt) with
 * optional baseplate ghost overlay so users can correct imperfect landmark detections or
 * salvage photos where automatic detection failed.
 */
final class AlignmentAdjustController {
    private static final int SHIFT_STEPS = 60;      // -15.0% .. +15.0% in 0.5% steps
    private static final int ZOOM_MIN = 80;         // 80% .. 125% in 1% steps
    private static final int ZOOM_MAX = 125;
    private static final int TILT_STEPS = 60;       // -15.0 deg .. +15.0 deg in 0.5 deg steps

    private final MainActivity host;
    private final ProjectSession.AdjustState state;
    private final int generation;
    private final ImageView previewImage;
    private Bitmap sourceBitmap;
    private Bitmap renderedBitmap;
    private PhotoEngine.Pose basePose;
    private PhotoEngine.Pose targetPose;
    private boolean disposed;

    AlignmentAdjustController(MainActivity host, ProjectSession.AdjustState state) {
        this.host = host;
        this.state = state;
        this.generation = host.pageGeneration();
        this.previewImage = new ImageView(host);
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        previewImage.setImageDrawable(null);
        if (renderedBitmap != null && !renderedBitmap.isRecycled()) {
            renderedBitmap.recycle();
        }
        renderedBitmap = null;
        if (sourceBitmap != null && !sourceBitmap.isRecycled()) {
            sourceBitmap.recycle();
        }
        sourceBitmap = null;
    }

    void show(LinearLayout root) {
        ProjectStore.Frame frame = state.frame;
        if (frame == null) {
            host.returnToScreen(state.returnScreen);
            return;
        }
        ProjectStore.Snapshot snapshot = host.snapshot();
        targetPose = snapshot.alignment();
        ProjectStore.Frame reference = snapshot.reference();
        boolean showGhost = reference != null && !reference.id().equals(frame.id());

        UiKit.bar(host, root, "Adjust alignment", this::cancel, "Reset", this::resetSliders, null);

        FrameLayout stage = new FrameLayout(host);
        stage.setBackground(UiKit.background(host, UiKit.PANEL, 24, UiKit.BORDER));
        stage.setClipToOutline(true);
        if (showGhost) {
            ImageView ghost = new ImageView(host);
            ghost.setScaleType(ImageView.ScaleType.FIT_CENTER);
            ghost.setContentDescription("Baseplate");
            stage.addView(ghost, new FrameLayout.LayoutParams(-1, -1));
            host.showRendered(ghost, snapshot.originalFile(reference), reference.pose(), targetPose);
            previewImage.setAlpha(0.55f);
        } else {
            previewImage.setAlpha(1f);
        }
        previewImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewImage.setContentDescription("Adjusted photo preview");
        stage.addView(previewImage, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controls = UiKit.column(host);
        if (showGhost) {
            LinearLayout blendRow = UiKit.line(host);
            UiKit.addAction(host, blendRow, "Baseplate", () -> previewImage.setAlpha(0f));
            UiKit.addAction(host, blendRow, "Blend", () -> previewImage.setAlpha(0.55f));
            UiKit.addAction(host, blendRow, "Photo", () -> previewImage.setAlpha(1f));
            controls.addView(blendRow);
        } else {
            UiKit.paddedText(host, controls, UiKit.dayLabel(frame.day()));
        }

        TextView dxLabel = UiKit.text(host, formatShift("Horizontal", state.dxSteps), 13, UiKit.MUTED);
        SeekBar dxBar = UiKit.slider(host, SHIFT_STEPS, "Horizontal shift", true, progress -> {
            state.dxSteps = progress - SHIFT_STEPS / 2;
            dxLabel.setText(formatShift("Horizontal", state.dxSteps));
            renderLive();
        });
        dxBar.setProgress(state.dxSteps + SHIFT_STEPS / 2);
        addSliderRow(controls, dxLabel, dxBar);

        TextView dyLabel = UiKit.text(host, formatShift("Vertical", state.dySteps), 13, UiKit.MUTED);
        SeekBar dyBar = UiKit.slider(host, SHIFT_STEPS, "Vertical shift", true, progress -> {
            state.dySteps = progress - SHIFT_STEPS / 2;
            dyLabel.setText(formatShift("Vertical", state.dySteps));
            renderLive();
        });
        dyBar.setProgress(state.dySteps + SHIFT_STEPS / 2);
        addSliderRow(controls, dyLabel, dyBar);

        TextView zoomLabel = UiKit.text(host, host.getString(R.string.timeline_zoom, state.zoomPercent), 13, UiKit.MUTED);
        SeekBar zoomBar = UiKit.slider(host, ZOOM_MAX - ZOOM_MIN, "Zoom", true, progress -> {
            state.zoomPercent = ZOOM_MIN + progress;
            zoomLabel.setText(host.getString(R.string.timeline_zoom, state.zoomPercent));
            renderLive();
        });
        zoomBar.setProgress(Math.max(0, Math.min(ZOOM_MAX - ZOOM_MIN, state.zoomPercent - ZOOM_MIN)));
        addSliderRow(controls, zoomLabel, zoomBar);

        TextView tiltLabel = UiKit.text(host, formatTilt(state.tiltSteps), 13, UiKit.MUTED);
        SeekBar tiltBar = UiKit.slider(host, TILT_STEPS, "Tilt rotation", true, progress -> {
            state.tiltSteps = progress - TILT_STEPS / 2;
            tiltLabel.setText(formatTilt(state.tiltSteps));
            renderLive();
        });
        tiltBar.setProgress(state.tiltSteps + TILT_STEPS / 2);
        addSliderRow(controls, tiltLabel, tiltBar);

        Button saveButton = UiKit.addButton(host, controls, "Save alignment", true, this::save, 8);
        saveButton.setEnabled(false);
        UiKit.addButton(host, controls, "Cancel", false, this::cancel, 6);

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(stage, new LinearLayout.LayoutParams(0, -1, 1.2f));
            controls.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            ScrollView scroll = new ScrollView(host);
            scroll.addView(controls);
            split.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
            ScrollView scroll = new ScrollView(host);
            scroll.addView(controls);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        }

        File original = snapshot.originalFile(frame);
        host.session().decodePool().execute(() -> {
            try {
                Bitmap decoded = PhotoEngine.decode(original, 1200);
                host.runOnUiThread(() -> {
                    if (disposed || host.isDestroyed() || host.pageGeneration() != generation) {
                        decoded.recycle();
                        return;
                    }
                    sourceBitmap = decoded;
                    basePose = frame.pose() != null ? frame.pose()
                            : PhotoEngine.defaultManualPose(decoded.getWidth() / (float) decoded.getHeight());
                    saveButton.setEnabled(true);
                    renderLive();
                });
            } catch (IOException error) {
                host.runOnUiThread(() -> {
                    if (disposed || host.isDestroyed() || host.pageGeneration() != generation) return;
                    cancel();
                    host.showError(error);
                });
            }
        });
    }

    private void addSliderRow(LinearLayout parent, TextView label, SeekBar bar) {
        LinearLayout row = UiKit.line(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(label, new LinearLayout.LayoutParams(UiKit.dp(host, 126), -2));
        row.addView(bar, new LinearLayout.LayoutParams(0, UiKit.dp(host, 38), 1));
        parent.addView(row);
    }

    private PhotoEngine.Pose currentPose() {
        if (basePose == null) return null;
        return PhotoEngine.adjustPose(basePose,
                state.dxSteps * 0.005f,
                state.dySteps * 0.005f,
                state.zoomPercent / 100f,
                state.tiltSteps * 0.5f);
    }

    private void renderLive() {
        if (disposed || sourceBitmap == null || sourceBitmap.isRecycled() || basePose == null) return;
        PhotoEngine.Pose adjusted = currentPose();
        Matrix alignment = PhotoEngine.transform(adjusted, targetPose,
                sourceBitmap.getWidth(), sourceBitmap.getHeight(),
                PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
        Bitmap next = PhotoEngine.render(sourceBitmap, alignment,
                PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
        Bitmap previous = renderedBitmap;
        renderedBitmap = next;
        previewImage.setImageBitmap(next);
        if (previous != null && !previous.isRecycled()) previous.recycle();
    }

    private void resetSliders() {
        state.resetAdjustments();
        host.showAdjustAlignment();
    }

    private void save() {
        PhotoEngine.Pose adjusted = currentPose();
        ProjectStore.Frame frame = state.frame;
        String returnScreen = state.returnScreen;
        if (adjusted == null || frame == null) return;
        dispose();
        state.clear();
        if (adjusted.equals(frame.pose())) {
            host.returnToScreen(returnScreen);
            return;
        }
        host.saveFrameFace(frame, adjusted, returnScreen);
    }

    void cancel() {
        String returnScreen = state.returnScreen;
        dispose();
        state.clear();
        host.returnToScreen(returnScreen);
    }

    private static String formatShift(String name, int halfPercentSteps) {
        double pct = halfPercentSteps * 0.5;
        return String.format(Locale.US, "%s: %+.1f%%", name, pct);
    }

    private static String formatTilt(int halfDegreeSteps) {
        double deg = halfDegreeSteps * 0.5;
        return String.format(Locale.US, "Tilt: %+.1f°", deg);
    }
}
