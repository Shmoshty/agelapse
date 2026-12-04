package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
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
 * hardware-accelerated matrix preview (zero per-drag bitmap allocations) and either a baseplate
 * ghost overlay or eye-target guide rings when adjusting the active baseplate itself.
 */
final class AlignmentAdjustController {
    private static final int SHIFT_STEPS = 100;     // -25.0% .. +25.0% in 0.5% steps
    private static final int ZOOM_MIN = 65;         // 65% .. 150% in 1% steps
    private static final int ZOOM_MAX = 150;
    private static final int TILT_STEPS = 60;       // -15.0 deg .. +15.0 deg in 0.5 deg steps

    private final MainActivity host;
    private final ProjectSession.AdjustState state;
    private final int generation;
    private final AdjustedPhotoView previewView;
    private Bitmap sourceBitmap;
    private PhotoEngine.Pose basePose;
    private PhotoEngine.Pose targetPose;
    private boolean editingActiveBaseplate;
    private SeekBar dxBar;
    private SeekBar dyBar;
    private SeekBar zoomBar;
    private SeekBar tiltBar;
    private boolean disposed;

    AlignmentAdjustController(MainActivity host, ProjectSession.AdjustState state) {
        this.host = host;
        this.state = state;
        this.generation = host.pageGeneration();
        this.previewView = new AdjustedPhotoView(host);
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        // Clear references without calling recycle() synchronously on the UI thread while RenderThread may still draw.
        sourceBitmap = null;
        previewView.clear();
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
        boolean isReferenceFrame = reference != null && reference.id().equals(frame.id());
        editingActiveBaseplate = isReferenceFrame && snapshot.framed();
        boolean showGhost = reference != null && !isReferenceFrame;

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
            previewView.setAlpha(0.55f);
        } else {
            previewView.setAlpha(1f);
            previewView.setGuideTarget(PhotoEngine.targetEyes(targetPose,
                    PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT));
        }
        previewView.setContentDescription("Adjusted photo preview");
        stage.addView(previewView, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controls = UiKit.column(host);
        if (showGhost) {
            LinearLayout blendRow = UiKit.line(host);
            UiKit.addAction(host, blendRow, "Baseplate", () -> previewView.setAlpha(0f));
            UiKit.addAction(host, blendRow, "Blend", () -> previewView.setAlpha(0.55f));
            UiKit.addAction(host, blendRow, "Photo", () -> previewView.setAlpha(1f));
            controls.addView(blendRow);
        } else {
            String caption = editingActiveBaseplate
                    ? UiKit.dayLabel(frame.day()) + " · Rings mark the new timeline eye position"
                    : isReferenceFrame
                    ? UiKit.dayLabel(frame.day()) + " · Align eyes to the guide rings"
                    : UiKit.dayLabel(frame.day());
            UiKit.paddedText(host, controls, caption);
        }

        TextView dxLabel = UiKit.text(host, formatShift("Horizontal", state.dxSteps), 13, UiKit.MUTED);
        dxBar = UiKit.slider(host, SHIFT_STEPS, "Horizontal shift", true, progress -> {
            state.dxSteps = progress - SHIFT_STEPS / 2;
            dxLabel.setText(formatShift("Horizontal", state.dxSteps));
            updateLiveMatrix();
        });
        dxBar.setProgress(state.dxSteps + SHIFT_STEPS / 2);
        addSliderRow(controls, dxLabel, dxBar);

        TextView dyLabel = UiKit.text(host, formatShift("Vertical", state.dySteps), 13, UiKit.MUTED);
        dyBar = UiKit.slider(host, SHIFT_STEPS, "Vertical shift", true, progress -> {
            state.dySteps = progress - SHIFT_STEPS / 2;
            dyLabel.setText(formatShift("Vertical", state.dySteps));
            updateLiveMatrix();
        });
        dyBar.setProgress(state.dySteps + SHIFT_STEPS / 2);
        addSliderRow(controls, dyLabel, dyBar);

        TextView zoomLabel = UiKit.text(host, host.getString(R.string.timeline_zoom, state.zoomPercent), 13, UiKit.MUTED);
        zoomBar = UiKit.slider(host, ZOOM_MAX - ZOOM_MIN, "Zoom", true, progress -> {
            state.zoomPercent = ZOOM_MIN + progress;
            zoomLabel.setText(host.getString(R.string.timeline_zoom, state.zoomPercent));
            updateLiveMatrix();
        });
        zoomBar.setProgress(Math.max(0, Math.min(ZOOM_MAX - ZOOM_MIN, state.zoomPercent - ZOOM_MIN)));
        addSliderRow(controls, zoomLabel, zoomBar);

        TextView tiltLabel = UiKit.text(host, formatTilt(state.tiltSteps), 13, UiKit.MUTED);
        tiltBar = UiKit.slider(host, TILT_STEPS, "Tilt rotation", true, progress -> {
            state.tiltSteps = progress - TILT_STEPS / 2;
            tiltLabel.setText(formatTilt(state.tiltSteps));
            updateLiveMatrix();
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
                    updateLiveMatrix();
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

    private void updateLiveMatrix() {
        if (disposed || sourceBitmap == null || sourceBitmap.isRecycled() || basePose == null) return;
        PhotoEngine.Pose adjusted = currentPose();
        PhotoEngine.Pose effectiveTarget = editingActiveBaseplate ? adjusted : targetPose;
        Matrix alignment = PhotoEngine.transform(adjusted, effectiveTarget,
                sourceBitmap.getWidth(), sourceBitmap.getHeight(),
                PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
        if (editingActiveBaseplate) {
            previewView.setGuideTarget(PhotoEngine.targetEyes(adjusted,
                    PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT));
        }
        previewView.setFrame(sourceBitmap, alignment);
    }

    private void resetSliders() {
        state.resetAdjustments();
        if (dxBar != null) dxBar.setProgress(SHIFT_STEPS / 2);
        if (dyBar != null) dyBar.setProgress(SHIFT_STEPS / 2);
        if (zoomBar != null) zoomBar.setProgress(100 - ZOOM_MIN);
        if (tiltBar != null) tiltBar.setProgress(TILT_STEPS / 2);
        updateLiveMatrix();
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

    /** Hardware-accelerated matrix preview View with optional eye-target rings; zero allocations per drag. */
    private static final class AdjustedPhotoView extends View {
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix alignmentMatrix = new Matrix();
        private final Matrix drawMatrix = new Matrix();
        private final RectF frameRect = new RectF();
        private Bitmap bitmap;
        private float[] guideEyes;

        AdjustedPhotoView(Context context) {
            super(context);
            ringPaint.setColor(UiKit.ACCENT);
            ringPaint.setAlpha(210);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(Math.round(2 * context.getResources().getDisplayMetrics().density));
        }

        void setGuideTarget(float[] eyes) {
            this.guideEyes = eyes;
            invalidate();
        }

        void setFrame(Bitmap source, Matrix alignment) {
            this.bitmap = source;
            this.alignmentMatrix.set(alignment);
            invalidate();
        }

        void clear() {
            this.bitmap = null;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float scale = Math.min(w / (float) PhotoEngine.PREVIEW_WIDTH,
                    h / (float) PhotoEngine.PREVIEW_HEIGHT);
            float drawW = PhotoEngine.PREVIEW_WIDTH * scale;
            float drawH = PhotoEngine.PREVIEW_HEIGHT * scale;
            float left = (w - drawW) * 0.5f;
            float top = (h - drawH) * 0.5f;
            frameRect.set(left, top, left + drawW, top + drawH);

            if (bitmap != null && !bitmap.isRecycled()) {
                canvas.save();
                canvas.clipRect(frameRect);
                drawMatrix.set(alignmentMatrix);
                drawMatrix.postScale(scale, scale);
                drawMatrix.postTranslate(left, top);
                canvas.drawBitmap(bitmap, drawMatrix, bitmapPaint);
                canvas.restore();
            }

            if (guideEyes != null) {
                float r = 9f * getResources().getDisplayMetrics().density;
                canvas.drawCircle(left + guideEyes[0] * scale, top + guideEyes[1] * scale, r, ringPaint);
                canvas.drawCircle(left + guideEyes[2] * scale, top + guideEyes[3] * scale, r, ringPaint);
            }
        }
    }
}
