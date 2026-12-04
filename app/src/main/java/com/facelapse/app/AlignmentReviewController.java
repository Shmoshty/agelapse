package com.facelapse.app;

import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Shared opacity-blend alignment preview used before saving a camera batch or committing an import.
 * Supports overriding auto-selected multi-shot import winners directly from the review screen.
 */
final class AlignmentReviewController {
    record Candidate(File source, PhotoEngine.Pose pose, LocalDate day, LocalDate sourceGroupDay) {
        Candidate(File source, PhotoEngine.Pose pose, LocalDate day) {
            this(source, pose, day, day);
        }
    }

    private final MainActivity host;
    private final List<Candidate> candidates;
    private final Runnable back;
    private final String backLabel;
    private final String confirmLabel;
    private final Runnable confirm;
    private final Function<Candidate, Integer> alternativeCount;
    private final Consumer<Candidate> pickAlternative;
    private final Consumer<Candidate> chooseFace;
    private final Consumer<Candidate> skipCandidate;
    private final IntConsumer onPositionChanged;
    private final int generation;
    private final PhotoEngine.Pose target;
    private final ImageView candidateImage;
    private TextView frameLabel;
    private Button confirmButton;
    private Button switchShotButton;
    private Button chooseFaceButton;
    private int position;
    private boolean loading;

    AlignmentReviewController(MainActivity host, List<Candidate> candidates, Runnable back,
                              String backLabel, String confirmLabel, Runnable confirm,
                              Function<Candidate, Integer> alternativeCount,
                              Consumer<Candidate> pickAlternative,
                              IntConsumer onPositionChanged) {
        this(host, candidates, back, backLabel, confirmLabel, confirm,
                alternativeCount, pickAlternative, null, onPositionChanged);
    }

    AlignmentReviewController(MainActivity host, List<Candidate> candidates, Runnable back,
                              String backLabel, String confirmLabel, Runnable confirm,
                              Function<Candidate, Integer> alternativeCount,
                              Consumer<Candidate> pickAlternative,
                              Consumer<Candidate> chooseFace,
                              IntConsumer onPositionChanged) {
        this(host, candidates, back, backLabel, confirmLabel, confirm,
                alternativeCount, pickAlternative, chooseFace, null, onPositionChanged);
    }

    AlignmentReviewController(MainActivity host, List<Candidate> candidates, Runnable back,
                              String backLabel, String confirmLabel, Runnable confirm,
                              Function<Candidate, Integer> alternativeCount,
                              Consumer<Candidate> pickAlternative,
                              Consumer<Candidate> chooseFace,
                              Consumer<Candidate> skipCandidate,
                              IntConsumer onPositionChanged) {
        this.host = host;
        this.candidates = candidates;
        this.back = back;
        this.backLabel = backLabel;
        this.confirmLabel = confirmLabel;
        this.confirm = confirm;
        this.alternativeCount = alternativeCount;
        this.pickAlternative = pickAlternative;
        this.chooseFace = chooseFace;
        this.skipCandidate = skipCandidate;
        this.onPositionChanged = onPositionChanged;
        this.generation = host.pageGeneration();
        this.target = host.snapshot().alignment();
        this.candidateImage = new ImageView(host);
    }

    void show(LinearLayout root, int initialPosition) {
        UiKit.bar(host, root, "Review alignment", back, null, null, null);
        FrameLayout stage = new FrameLayout(host);
        stage.setBackground(UiKit.background(host, UiKit.PANEL, 24, UiKit.BORDER));
        stage.setClipToOutline(true);
        ProjectStore.Snapshot snapshot = host.snapshot();
        ProjectStore.Frame reference = snapshot.reference();
        if (reference != null) {
            ImageView baseplate = new ImageView(host);
            baseplate.setScaleType(ImageView.ScaleType.FIT_CENTER);
            baseplate.setContentDescription("Baseplate");
            stage.addView(baseplate, new FrameLayout.LayoutParams(-1, -1));
            host.showRendered(baseplate, snapshot.originalFile(reference), reference.pose(), target);
            candidateImage.setAlpha(0.5f);
        }
        candidateImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        stage.addView(candidateImage, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout controlsHost = UiKit.isCompactLandscape(host) ? UiKit.column(host) : root;
        if (!UiKit.isCompactLandscape(host)) {
            root.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        if (reference != null) {
            addOpacityControls(controlsHost, candidateImage);
        } else {
            UiKit.paddedText(host, controlsHost, "No baseplate yet. This is the crop that will be saved.");
        }

        frameLabel = UiKit.text(host, "", 14, UiKit.INK);
        frameLabel.setPadding(0, UiKit.dp(host, 8), 0, UiKit.dp(host, 4));
        controlsHost.addView(frameLabel);
        int clampedInitial = Math.max(0, Math.min(initialPosition, candidates.size() - 1));
        if (candidates.size() > 1) {
            LinearLayout navRow = UiKit.line(host);
            navRow.setGravity(Gravity.CENTER_VERTICAL);
            SeekBar photos = UiKit.slider(host, candidates.size() - 1, "Choose a photo to preview",
                    false, this::select);
            photos.setProgress(clampedInitial);
            navRow.addView(UiKit.iconButton(host, R.drawable.ic_chevron_left, "Previous photo", false, 16,
                    () -> {
                        if (position > 0) photos.setProgress(position - 1);
                    }), new LinearLayout.LayoutParams(UiKit.dp(host, 44), UiKit.dp(host, 44)));
            navRow.addView(photos, new LinearLayout.LayoutParams(0, UiKit.dp(host, 44), 1));
            navRow.addView(UiKit.iconButton(host, R.drawable.ic_chevron_right, "Next photo", false, 16,
                    () -> {
                        if (position + 1 < candidates.size()) photos.setProgress(position + 1);
                    }), new LinearLayout.LayoutParams(UiKit.dp(host, 44), UiKit.dp(host, 44)));
            controlsHost.addView(navRow);
        }
        if (alternativeCount != null && pickAlternative != null) {
            switchShotButton = UiKit.addButton(host, controlsHost, "Compare batch photos", false,
                    () -> pickAlternative.accept(candidates.get(position)), 6);
            switchShotButton.setVisibility(View.GONE);
        }
        if (chooseFace != null) {
            chooseFaceButton = UiKit.addButton(host, controlsHost, "Choose face", false,
                    () -> chooseFace.accept(candidates.get(position)), 6);
        }
        if (skipCandidate != null) {
            UiKit.addButton(host, controlsHost, "Skip this photo", false,
                    () -> skipCandidate.accept(candidates.get(position)), 6);
        }
        confirmButton = UiKit.addButton(host, controlsHost, confirmLabel, true, confirm, 8);
        UiKit.addButton(host, controlsHost, backLabel, false, back, 8);

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(stage, new LinearLayout.LayoutParams(0, -1, 1.3f));
            controlsHost.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            android.widget.ScrollView scroll = new android.widget.ScrollView(host);
            scroll.addView(controlsHost);
            split.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        select(clampedInitial);
    }

    private void addOpacityControls(LinearLayout root, ImageView photo) {
        LinearLayout sliderRow = UiKit.line(host);
        sliderRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView opacity = UiKit.text(host, host.getString(R.string.compare_opacity, 50), 14, UiKit.MUTED);
        sliderRow.addView(opacity);
        SeekBar blend = UiKit.slider(host, 100, "New photo opacity", true, value -> {
            photo.setAlpha(value / 100f);
            opacity.setText(host.getString(R.string.compare_opacity, value));
        });
        blend.setProgress(50);
        sliderRow.addView(blend, new LinearLayout.LayoutParams(0, UiKit.dp(host, 44), 1));
        root.addView(sliderRow);

        LinearLayout presets = UiKit.line(host);
        UiKit.addAction(host, presets, "Baseplate", () -> blend.setProgress(0));
        UiKit.addAction(host, presets, "Blend", () -> blend.setProgress(50));
        UiKit.addAction(host, presets, "New photo", () -> blend.setProgress(100));
        root.addView(presets);
    }

    private void select(int index) {
        position = index;
        if (onPositionChanged != null) onPositionChanged.accept(index);
        Candidate current = candidates.get(index);
        if (candidates.size() > 1) {
            frameLabel.setText(host.getString(R.string.review_frame_indexed,
                    UiKit.dayLabel(current.day()), index + 1, candidates.size()));
        } else {
            frameLabel.setText(UiKit.dayLabel(current.day()));
        }
        if (switchShotButton != null) {
            int count = alternativeCount.apply(current);
            if (count > 1) {
                switchShotButton.setText(host.getString(R.string.compare_batch_photos, count));
                switchShotButton.setVisibility(View.VISIBLE);
            } else {
                switchShotButton.setVisibility(View.GONE);
            }
        }
        if (chooseFaceButton != null) {
            chooseFaceButton.setText(current.pose() == null ? "Choose face" : "Change face");
        }
        confirmButton.setEnabled(false);
        if (!loading) load();
    }

    private void load() {
        loading = true;
        int requested = position;
        Candidate photo = candidates.get(requested);
        host.session().decodePool().execute(() -> {
            Bitmap rendered = null;
            try {
                rendered = PhotoEngine.render(photo.source(), photo.pose(), target,
                        PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT, 2000);
            } catch (IOException | RuntimeException error) {
                android.util.Log.w("Facelapse", "Review preview unavailable", error);
            }
            Bitmap bitmap = rendered;
            host.runOnUiThread(() -> {
                if (host.isDestroyed() || host.pageGeneration() != generation || requested != position) {
                    if (bitmap != null) bitmap.recycle();
                    if (!host.isDestroyed() && host.pageGeneration() == generation) load();
                    return;
                }
                loading = false;
                candidateImage.setImageBitmap(bitmap);
                candidateImage.setContentDescription("New photo for " + UiKit.dayLabel(photo.day()));
                if (bitmap != null) {
                    confirmButton.setEnabled(true);
                } else {
                    frameLabel.setText(host.getString(R.string.review_preview_unavailable));
                }
            });
        });
    }
}
