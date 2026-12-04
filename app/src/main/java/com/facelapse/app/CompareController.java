package com.facelapse.app;

import android.graphics.Bitmap;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/** Side-by-side and adjustable-opacity overlay comparison between any two timeline frames. */
final class CompareController {
    private final MainActivity host;
    private final ProjectSession.CompareState state;
    private final int generation;
    private final List<ProjectStore.Frame> frames;
    private final FrameLayout stage;
    private final CompareFrame first;
    private final CompareFrame second;
    private LinearLayout overlayControls;
    private Button sideBySide;
    private Button overlay;

    CompareController(MainActivity host, List<ProjectStore.Frame> frames) {
        this.host = host;
        this.state = host.session().compareState();
        this.generation = host.pageGeneration();
        this.frames = frames;
        this.stage = new FrameLayout(host);
        this.first = new CompareFrame("First photo", pos -> state.firstIndex = pos);
        this.second = new CompareFrame("Second photo", pos -> state.secondIndex = pos);
    }

    void show(LinearLayout root, int initialSelected) {
        UiKit.bar(host, root, "Compare", () -> {
            state.reset();
            host.showTimeline();
        }, "Swap", this::swap, null);
        LinearLayout modes = UiKit.line(host);
        sideBySide = UiKit.button(host, "Side by side", false, () -> setMode(false));
        overlay = UiKit.button(host, "Overlay", false, () -> setMode(true));
        modes.addView(sideBySide, new LinearLayout.LayoutParams(0, UiKit.dp(host, 46), 1));
        LinearLayout.LayoutParams overlayParams = new LinearLayout.LayoutParams(0, UiKit.dp(host, 46), 1);
        overlayParams.leftMargin = UiKit.dp(host, 8);
        modes.addView(overlay, overlayParams);

        stage.setBackground(UiKit.background(host, UiKit.PANEL, 20, UiKit.BORDER));
        stage.setClipToOutline(true);

        overlayControls = UiKit.line(host);
        overlayControls.setGravity(Gravity.CENTER_VERTICAL);
        TextView opacityLabel = UiKit.text(host, host.getString(R.string.compare_opacity, state.opacity), 14, UiKit.MUTED);
        overlayControls.addView(opacityLabel);
        SeekBar alpha = UiKit.slider(host, 100, "Second photo opacity", false, value -> {
            state.opacity = value;
            opacityLabel.setText(host.getString(R.string.compare_opacity, value));
            second.image.setAlpha(value / 100f);
        });
        alpha.setProgress(state.opacity);
        overlayControls.addView(alpha, new LinearLayout.LayoutParams(0, UiKit.dp(host, 46), 1));

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(stage, new LinearLayout.LayoutParams(0, -1, 1.3f));
            LinearLayout sidebar = UiKit.column(host);
            sidebar.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            sidebar.addView(modes);
            sidebar.addView(overlayControls);
            sidebar.addView(first.controls());
            sidebar.addView(second.controls());
            android.widget.ScrollView scroll = new android.widget.ScrollView(host);
            scroll.addView(sidebar);
            split.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(modes);
            LinearLayout.LayoutParams stageParams = new LinearLayout.LayoutParams(-1, 0, 1);
            stageParams.topMargin = UiKit.dp(host, 8);
            root.addView(stage, stageParams);
            root.addView(overlayControls);
            root.addView(first.controls());
            root.addView(second.controls());
        }

        if (!state.initialized) {
            state.firstIndex = initialSelected == 0 ? frames.size() - 1 : 0;
            state.secondIndex = initialSelected;
            state.initialized = true;
        }
        first.select(state.firstIndex);
        second.select(state.secondIndex);
        setMode(state.overlayMode);
    }

    private void setMode(boolean useOverlay) {
        state.overlayMode = useOverlay;
        if (first.image.getParent() instanceof ViewGroup parent) parent.removeView(first.image);
        if (second.image.getParent() instanceof ViewGroup parent) parent.removeView(second.image);
        stage.removeAllViews();
        styleMode(sideBySide, !useOverlay);
        styleMode(overlay, useOverlay);
        overlayControls.setVisibility(useOverlay ? View.VISIBLE : View.GONE);
        second.image.setAlpha(useOverlay ? state.opacity / 100f : 1f);
        if (useOverlay) {
            stage.addView(first.image, new FrameLayout.LayoutParams(-1, -1));
            stage.addView(second.image, new FrameLayout.LayoutParams(-1, -1));
        } else {
            LinearLayout columns = UiKit.line(host);
            columns.addView(first.image, new LinearLayout.LayoutParams(0, -1, 1));
            LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -1, 1);
            right.leftMargin = UiKit.dp(host, 3);
            columns.addView(second.image, right);
            stage.addView(columns, new FrameLayout.LayoutParams(-1, -1));
        }
    }

    private void styleMode(Button control, boolean active) {
        control.setSelected(active);
        control.setBackground(UiKit.buttonBackground(host, active, 16));
        control.setTextColor(active ? UiKit.DARK_INK : UiKit.INK);
    }

    private void swap() {
        int before = first.position;
        first.select(second.position);
        second.select(before);
    }

    private final class CompareFrame {
        private final ImageView image = new ImageView(host);
        private final String label;
        private final java.util.function.IntConsumer onSelected;
        private Button date;
        private SeekBar slider;
        private ImageButton previous;
        private ImageButton next;
        private int position;
        private int request;

        CompareFrame(String label, java.util.function.IntConsumer onSelected) {
            this.label = label;
            this.onSelected = onSelected;
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        }

        LinearLayout controls() {
            LinearLayout panel = UiKit.column(host);
            LinearLayout row = UiKit.line(host);
            date = UiKit.button(host, label, false, () -> host.pickTimelineDay(frames.get(position).day(), day -> {
                int target = host.nearestDay(day);
                if (target >= 0) select(target);
            }));
            previous = UiKit.iconButton(host, R.drawable.ic_chevron_left,
                    "Previous " + label.toLowerCase(Locale.ROOT), false, 16, () -> select(position - 1));
            next = UiKit.iconButton(host, R.drawable.ic_chevron_right,
                    "Next " + label.toLowerCase(Locale.ROOT), false, 16, () -> select(position + 1));
            row.addView(previous, new LinearLayout.LayoutParams(UiKit.dp(host, 46), UiKit.dp(host, 42)));
            LinearLayout.LayoutParams dateParams = new LinearLayout.LayoutParams(0, UiKit.dp(host, 42), 1);
            dateParams.setMargins(UiKit.dp(host, 4), 0, UiKit.dp(host, 4), 0);
            row.addView(date, dateParams);
            row.addView(next, new LinearLayout.LayoutParams(UiKit.dp(host, 46), UiKit.dp(host, 42)));
            panel.addView(row);
            slider = UiKit.slider(host, frames.size() - 1,
                    "Scrub " + label.toLowerCase(Locale.ROOT), false, this::select);
            panel.addView(slider, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 48)));
            panel.setPadding(0, UiKit.dp(host, 6), 0, 0);
            return panel;
        }

        void select(int index) {
            position = Math.max(0, Math.min(index, frames.size() - 1));
            onSelected.accept(position);
            ProjectStore.Frame frame = frames.get(position);
            String day = UiKit.dayLabel(frame.day());
            date.setText(host.getString(R.string.compare_frame_label, label, day));
            date.setContentDescription("Choose date for " + label.toLowerCase(Locale.ROOT) + ", " + day);
            previous.setEnabled(position > 0);
            next.setEnabled(position + 1 < frames.size());
            slider.setProgress(position);
            int token = ++request;
            host.session().loadPreviewAsync(host.snapshot(), frame,
                    () -> !host.isDestroyed() && host.pageGeneration() == generation && token == request,
                    bundle -> {
                        Bitmap bitmap = bundle == null ? null : bundle.preview();
                        image.setImageBitmap(bitmap);
                        image.setContentDescription(host.getString(R.string.compare_frame_label, label, day));
                    });
        }
    }
}
