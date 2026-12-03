package com.facelapse.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.function.IntConsumer;

/** Shared visual tokens and view builders used across all Facelapse screens. */
final class UiKit {
    static final int BACKGROUND = Color.BLACK;
    static final int PANEL = Color.rgb(24, 24, 26);
    static final int BORDER = Color.rgb(52, 52, 57);
    static final int INK = Color.rgb(247, 244, 239);
    static final int MUTED = Color.rgb(176, 175, 181);
    static final int ACCENT = Color.rgb(200, 209, 245);
    static final int DANGER = Color.rgb(236, 128, 128);
    static final int DARK_INK = Color.rgb(21, 27, 46);
    static final DateTimeFormatter DATE = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM);

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static String dayLabel(LocalDate day) {
        return ProjectDay.isOrdered(day) ? "Undated · " + ProjectDay.position(day) : DATE.format(day);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static LinearLayout line(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    static LinearLayout card(Context context) {
        LinearLayout card = column(context);
        card.setBackground(background(context, PANEL, 24, BORDER));
        int pad = dp(context, 18);
        card.setPadding(pad, pad, pad, pad);
        return card;
    }

    static TextView text(Context context, CharSequence value, int size, int color) {
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(color);
        return label;
    }

    static void paddedText(Context context, LinearLayout container, CharSequence value) {
        TextView label = text(context, value, 15, MUTED);
        label.setPadding(0, dp(context, 12), 0, dp(context, 3));
        container.addView(label);
    }

    static Button button(Context context, CharSequence label, boolean primary, Runnable click) {
        Button button = new Button(context);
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
        button.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        button.setBackground(buttonBackground(context, primary, 16));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    static ImageButton iconButton(Context context, int drawableRes, String contentDescription,
                                  boolean primary, int radiusDp, Runnable click) {
        ImageButton button = new ImageButton(context);
        button.setImageResource(drawableRes);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setImageTintList(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{MUTED, primary ? DARK_INK : INK}));
        button.setContentDescription(contentDescription);
        button.setStateListAnimator(null);
        button.setBackground(buttonBackground(context, primary, radiusDp));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    static void addAction(Context context, LinearLayout row, CharSequence label, Runnable action) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(context, 50), 1);
        if (row.getChildCount() > 0) params.leftMargin = dp(context, 8);
        row.addView(button(context, label, false, action), params);
    }

    static Button addButton(Context context, LinearLayout root, CharSequence label, boolean primary,
                            Runnable click, int marginTopDp) {
        Button button = button(context, label, primary, click);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(context, 52));
        params.topMargin = dp(context, marginTopDp);
        root.addView(button, params);
        return button;
    }

    static Drawable buttonBackground(Context context, boolean primary, int radius) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, background(context, PANEL, radius, BORDER));
        states.addState(new int[]{}, new RippleDrawable(
                ColorStateList.valueOf(primary ? 0x22151b2e : 0x25c8d1f5),
                background(context, primary ? ACCENT : PANEL, radius, primary ? 0 : BORDER), null));
        return states;
    }

    static GradientDrawable background(Context context, int fill, int radius, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(context, radius));
        if (border != 0) shape.setStroke(dp(context, 1), border);
        return shape;
    }

    static ImageView imagePanel(Context context) {
        ImageView view = new ImageView(context);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setBackground(background(context, PANEL, 20, BORDER));
        view.setClipToOutline(true);
        return view;
    }

    static SeekBar slider(Context context, int max, String contentDescription,
                          boolean includeProgrammaticChanges, IntConsumer onSelect) {
        SeekBar slider = new SeekBar(context);
        slider.setMax(max);
        slider.setContentDescription(contentDescription);
        slider.setProgressTintList(ColorStateList.valueOf(ACCENT));
        slider.setThumbTintList(ColorStateList.valueOf(ACCENT));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser || includeProgrammaticChanges) onSelect.accept(value);
            }
        });
        return slider;
    }

    static void bar(Context context, LinearLayout root, String title, Runnable back,
                    String action, Runnable onAction, View.OnClickListener menuAction) {
        LinearLayout header = line(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(context, 10));
        if (back != null) {
            ImageButton up = iconButton(context, R.drawable.ic_back, "Back", false, 16, back);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(context, 44), dp(context, 44));
            params.rightMargin = dp(context, 10);
            header.addView(up, params);
        }
        TextView heading = text(context, title, title.equals("Facelapse") ? 32 : 25, INK);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setLetterSpacing(-0.025f);
        heading.setAccessibilityHeading(true);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        if (action != null) {
            header.addView(button(context, action, false, onAction),
                    new LinearLayout.LayoutParams(-2, dp(context, 44)));
        }
        if (menuAction != null) {
            ImageButton settings = iconButton(context, R.drawable.ic_settings, "Main menu", false, 16, () -> {});
            settings.setOnClickListener(menuAction);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(context, 48), dp(context, 44));
            if (action != null) params.leftMargin = dp(context, 6);
            header.addView(settings, params);
        }
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
    }

    static boolean isCompactLandscape(Context context) {
        android.content.res.Configuration cfg = context.getResources().getConfiguration();
        return cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                && cfg.screenHeightDp < 540;
    }

    private UiKit() {}
}
