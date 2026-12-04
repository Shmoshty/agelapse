package com.facelapse.app;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.LinearSnapHelper;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Scalable filmstrip editor backed by RecyclerView + ItemTouchHelper + LinearSnapHelper.
 * Reuses a single FaceLandmarker session, caches face detections, decodes each photo once,
 * guards unsaved order edits, centers tapped tiles cleanly, and preserves position across edits.
 */
final class TimelineEditorController {
    private final MainActivity host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<ProjectStore.Frame> draftOrder;
    private final int generation;
    private final int tileWidth;
    private final RecyclerView strip;
    private final LinearLayoutManager layoutManager;
    private final LinearSnapHelper snapHelper = new LinearSnapHelper();
    private final StripAdapter adapter;
    private final FrameLayout stage;
    private final FrameLayout faceTargets;
    private final LinearLayout faceChoices;
    private final ImageView photo;
    private final TextView title;
    private final TextView hint;
    private final Button cropToggle;

    private int editorPosition;
    private List<PhotoEngine.DetectedFace> faces = List.of();
    private int activeFace = -1;
    private Bitmap source;
    private Bitmap cropped;
    private boolean showingFaces;
    private boolean loading;
    private boolean stripReady;
    private int request;
    private int loadedRequest = -1;
    private PhotoEngine.Detector sessionDetector;
    private volatile boolean disposed;
    private final Runnable settleStrip = this::settle;

    TimelineEditorController(MainActivity host, List<ProjectStore.Frame> draftOrder, int initialPosition) {
        this.host = host;
        this.draftOrder = draftOrder;
        this.editorPosition = Math.max(0, Math.min(initialPosition, draftOrder.size() - 1));
        this.generation = host.pageGeneration();
        this.tileWidth = UiKit.dp(host, 73);
        this.strip = new RecyclerView(host);
        this.layoutManager = new LinearLayoutManager(host, RecyclerView.HORIZONTAL, false);
        this.adapter = new StripAdapter();
        this.stage = new FrameLayout(host);
        this.faceTargets = new FrameLayout(host);
        this.faceChoices = UiKit.line(host);
        this.photo = new ImageView(host);
        this.title = UiKit.text(host, "", 18, UiKit.INK);
        this.hint = UiKit.text(host, "", 13, UiKit.MUTED);
        this.cropToggle = UiKit.button(host, host.getString(R.string.show_crop), false, this::toggleCrop);
    }

    int editorPosition() {
        return editorPosition;
    }

    boolean hasUnsavedOrderChanges() {
        List<ProjectStore.Frame> committed = host.snapshot().frames();
        if (committed.size() != draftOrder.size()) return false;
        for (int i = 0; i < committed.size(); i++) {
            if (!committed.get(i).id().equals(draftOrder.get(i).id())) return true;
        }
        return false;
    }

    void confirmLeave(Consumer<MainActivity> onLeave) {
        if (!hasUnsavedOrderChanges()) {
            onLeave.accept(host);
            return;
        }
        new AlertDialog.Builder(host)
                .setTitle("Discard order changes?")
                .setMessage("You reordered the timeline without saving.")
                .setNegativeButton("Keep editing", null)
                .setNeutralButton("Save order", (d, w) -> saveOrder(onLeave))
                .setPositiveButton("Discard", (d, w) -> {
                    host.session().editorState().draftOrder = new ArrayList<>(host.snapshot().frames());
                    onLeave.accept(host);
                })
                .show();
    }

    void dispose() {
        if (disposed) return;
        disposed = true;
        main.removeCallbacks(settleStrip);
        photo.setImageDrawable(null);
        Bitmap oldSource = source;
        source = null;
        if (oldSource != null && !oldSource.isRecycled()) oldSource.recycle();
        host.session().detectionPool().execute(() -> {
            PhotoEngine.Detector detector = sessionDetector;
            sessionDetector = null;
            if (detector != null) detector.close();
        });
    }

    void show(LinearLayout root) {
        UiKit.bar(host, root, "Edit", () -> confirmLeave(MainActivity::showTimeline), "Options",
                () -> rowOptions(draftOrder.get(editorPosition)), null);

        stage.setBackground(UiKit.background(host, UiKit.PANEL, 20, UiKit.BORDER));
        stage.setClipToOutline(true);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        stage.addView(photo, new FrameLayout.LayoutParams(-1, -1));
        stage.addView(faceTargets, new FrameLayout.LayoutParams(-1, -1));
        stage.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> layoutFaces());

        LinearLayout faceControls = UiKit.line(host);
        HorizontalScrollView choicesScroll = new HorizontalScrollView(host);
        choicesScroll.setHorizontalScrollBarEnabled(false);
        choicesScroll.addView(faceChoices, new FrameLayout.LayoutParams(-2, -1));
        faceControls.addView(choicesScroll, new LinearLayout.LayoutParams(0, -1, 1));
        cropToggle.setVisibility(View.INVISIBLE);
        faceControls.addView(cropToggle, new LinearLayout.LayoutParams(-2, -1));

        strip.setContentDescription("Slide the filmstrip to select a frame");
        strip.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setClipToPadding(false);
        strip.setLayoutManager(layoutManager);
        strip.setAdapter(adapter);
        strip.setItemAnimator(null);
        snapHelper.attachToRecyclerView(strip);

        ItemTouchHelper dragHelper = new ItemTouchHelper(new ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.LEFT | ItemTouchHelper.RIGHT, 0) {
            @Override public boolean onMove(@NonNull RecyclerView rv, @NonNull RecyclerView.ViewHolder vh,
                                            @NonNull RecyclerView.ViewHolder target) {
                int from = vh.getBindingAdapterPosition();
                int to = target.getBindingAdapterPosition();
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false;
                if (from < to) {
                    for (int i = from; i < to; i++) Collections.swap(draftOrder, i, i + 1);
                } else {
                    for (int i = from; i > to; i--) Collections.swap(draftOrder, i, i - 1);
                }
                adapter.notifyItemMoved(from, to);
                editorPosition = to;
                host.setEditorPosition(editorPosition);
                updateHeaderText();
                return true;
            }

            @Override public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {}

            @Override public void clearView(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
                super.clearView(recyclerView, viewHolder);
                if (!isCurrent()) return;
                int snapped = centerPosition();
                if (snapped >= 0) select(snapped);
                queueSettle();
            }
        });
        dragHelper.attachToRecyclerView(strip);

        strip.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView recyclerView, int dx, int dy) {
                if (!stripReady) return;
                int center = centerPosition();
                if (center >= 0 && center != editorPosition) {
                    select(center);
                }
            }

            @Override public void onScrollStateChanged(@NonNull RecyclerView recyclerView, int newState) {
                if (!stripReady) return;
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    int center = centerPosition();
                    if (center >= 0 && center != editorPosition) select(center);
                    queueSettle();
                } else {
                    main.removeCallbacks(settleStrip);
                }
            }
        });

        strip.addOnLayoutChangeListener((view, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int width = r - l;
            if (width <= 0 || width == oldR - oldL) return;
            int pad = Math.max(0, (width - tileWidth) / 2);
            strip.setPadding(pad, 0, pad, 0);
            stripReady = false;
            strip.post(() -> {
                if (!isCurrent()) return;
                layoutManager.scrollToPositionWithOffset(editorPosition, 0);
                stripReady = true;
                queueSettle();
            });
        });

        FrameLayout filmstrip = new FrameLayout(host);
        filmstrip.addView(strip, new FrameLayout.LayoutParams(-1, -1));
        View slot = new View(host);
        slot.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        GradientDrawable highlight = UiKit.background(host, Color.TRANSPARENT, 11, UiKit.ACCENT);
        highlight.setStroke(UiKit.dp(host, 2), UiKit.ACCENT);
        slot.setBackground(highlight);
        FrameLayout.LayoutParams slotLayout = new FrameLayout.LayoutParams(tileWidth, -1, Gravity.CENTER);
        slotLayout.topMargin = UiKit.dp(host, 1);
        slotLayout.bottomMargin = UiKit.dp(host, 1);
        filmstrip.addView(slot, slotLayout);

        LinearLayout actions = UiKit.line(host);
        if (host.snapshot().customOrder()) {
            UiKit.addAction(host, actions, "Use date order", () -> {
                ProjectStore targetStore = host.store();
                host.updateProject("Restoring date order", () -> targetStore.saveOrder(List.of()),
                        MainActivity::showTimeline);
            });
        }
        UiKit.addAction(host, actions, "Save order", () -> saveOrder(MainActivity::showTimeline));

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(stage, new LinearLayout.LayoutParams(0, -1, 1.2f));
            LinearLayout sidebar = UiKit.column(host);
            sidebar.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            sidebar.addView(title);
            sidebar.addView(hint);
            sidebar.addView(faceControls, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 44)));
            LinearLayout.LayoutParams stripParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 114));
            stripParams.topMargin = UiKit.dp(host, 6);
            sidebar.addView(filmstrip, stripParams);
            sidebar.addView(new View(host), new LinearLayout.LayoutParams(-1, 0, 1));
            sidebar.addView(actions);
            split.addView(sidebar, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(title);
            root.addView(hint);
            LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(-1, 0, 1);
            previewParams.topMargin = UiKit.dp(host, 8);
            root.addView(stage, previewParams);
            root.addView(faceControls, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 44)));
            root.addView(filmstrip, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 114)));
            root.addView(actions);
        }

        select(editorPosition);
    }

    private void saveOrder(Consumer<MainActivity> afterSave) {
        List<String> ids = draftOrder.stream().map(ProjectStore.Frame::id).collect(Collectors.toList());
        ProjectStore targetStore = host.store();
        host.updateProject("Saving playback order", () -> targetStore.saveOrder(ids), afterSave);
    }

    private int centerPosition() {
        View snapView = snapHelper.findSnapView(layoutManager);
        if (snapView == null) return -1;
        return layoutManager.getPosition(snapView);
    }

    private void centerOnTile(View tileView, int targetPosition) {
        int[] distance = snapHelper.calculateDistanceToFinalSnap(layoutManager, tileView);
        if (distance != null && distance[0] != 0) {
            strip.smoothScrollBy(distance[0], 0);
        } else {
            layoutManager.scrollToPositionWithOffset(targetPosition, 0);
        }
        select(targetPosition);
        queueSettle();
    }

    private void queueSettle() {
        main.removeCallbacks(settleStrip);
        if (stripReady && !disposed) main.postDelayed(settleStrip, 90);
    }

    private void settle() {
        if (!isCurrent()) return;
        int center = centerPosition();
        if (center >= 0 && center != editorPosition) select(center);
        if (!loading && loadedRequest != request) {
            loadFrame();
        }
    }

    private void updateHeaderText() {
        ProjectStore.Frame frame = draftOrder.get(editorPosition);
        title.setText(host.getString(R.string.editor_frame_title,
                UiKit.dayLabel(frame.day()), editorPosition + 1, draftOrder.size()));
    }

    private void select(int index) {
        editorPosition = Math.max(0, Math.min(index, draftOrder.size() - 1));
        host.setEditorPosition(editorPosition);
        request++;
        ProjectStore.Frame frame = draftOrder.get(editorPosition);
        updateHeaderText();
        hint.setText(host.getString(R.string.editor_hint_default));
        photo.setContentDescription("Photo for " + UiKit.dayLabel(frame.day()));
        faceTargets.removeAllViews();
        faceChoices.removeAllViews();
        cropToggle.setVisibility(View.INVISIBLE);
        Bitmap oldSource = source;
        source = null;
        cropped = null;
        ProjectSession.PreviewBundle cached = host.session().cachedPreview(host.snapshot().previewFile(frame));
        if (cached != null) {
            cropped = cached.preview();
            photo.setImageBitmap(cached.preview());
        } else {
            photo.setImageDrawable(null);
        }
        if (oldSource != null && !oldSource.isRecycled()) oldSource.recycle();
    }

    private void loadFrame() {
        loading = true;
        hint.setText(host.getString(R.string.editor_hint_checking));
        int requested = request;
        ProjectStore.Frame frame = draftOrder.get(editorPosition);
        ProjectStore.Snapshot snapshot = host.snapshot();
        File original = snapshot.originalFile(frame);

        host.session().loadPreviewAsync(snapshot, frame,
                () -> isCurrent() && requested == request,
                bundle -> {
                    if (bundle != null) {
                        cropped = bundle.preview();
                        if (!showingFaces || source == null) photo.setImageBitmap(bundle.preview());
                    }
                });

        Context appContext = host.getApplicationContext();
        host.session().detectionPool().execute(() -> {
            if (disposed || !isCurrent()) return;
            boolean usesHermes = PhotoEngine.usesHermes(appContext);
            List<PhotoEngine.DetectedFace> detected = host.session().cachedDetections(frame, usesHermes);
            Bitmap displayPhoto = null;
            if (detected != null) {
                if (frame.pose() != null || !detected.isEmpty()) {
                    try {
                        displayPhoto = PhotoEngine.decode(original, 1200);
                    } catch (IOException unavailable) {
                        android.util.Log.w("Facelapse", "Face selection preview unavailable", unavailable);
                    }
                }
            } else {
                try {
                    if (sessionDetector == null) {
                        PhotoEngine.Detector created = PhotoEngine.detector(appContext);
                        if (disposed) {
                            created.close();
                            return;
                        }
                        sessionDetector = created;
                    }
                    PhotoEngine.DetectionWithBitmap result =
                            PhotoEngine.detectWithBitmap(original, sessionDetector, 1200);
                    detected = PhotoEngine.selectableFaces(result.detection());
                    host.session().putDetections(frame, usesHermes, detected);
                    if (frame.pose() != null || !detected.isEmpty()) {
                        displayPhoto = result.bitmap();
                    } else if (result.bitmap() != null) {
                        result.bitmap().recycle();
                    }
                } catch (Exception unavailable) {
                    android.util.Log.w("Facelapse", "Face detection unavailable", unavailable);
                    detected = List.of();
                }
            }
            Bitmap facePhoto = displayPhoto;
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
                cropToggle.setText(host.getString(R.string.show_crop));
                cropToggle.setVisibility(showingFaces && frame.pose() != null ? View.VISIBLE : View.INVISIBLE);
                if (faces.isEmpty()) {
                    hint.setText(host.getString(R.string.editor_hint_no_face));
                } else if (activeFace < 0) {
                    hint.setText(host.getString(R.string.editor_hint_tap_face));
                } else if (faces.size() == 1) {
                    hint.setText(host.getString(R.string.editor_hint_single_face));
                } else {
                    hint.setText(host.getString(R.string.editor_hint_multi_face, activeFace + 1));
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
        cropToggle.setText(host.getString(showingFaces ? R.string.show_crop : R.string.show_faces));
        layoutFaces();
    }

    private void buildFaceChoices(ProjectStore.Frame frame) {
        faceChoices.removeAllViews();
        for (int index = 0; index < faces.size(); index++) {
            boolean active = index == activeFace;
            PhotoEngine.Pose pose = faces.get(index).pose();
            Button choice = UiKit.button(host, (active ? "✓ " : "") + "Face " + (index + 1), active, () -> {
                if (!active) {
                    dispose();
                    host.saveFrameFace(frame, pose, "editor");
                }
            });
            choice.setSelected(active);
            choice.setContentDescription("Face " + (index + 1) + (active ? ", active" : ", use for alignment"));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -1);
            params.rightMargin = UiKit.dp(host, 4);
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
            TextView target = UiKit.text(host, active ? "✓ " + (i + 1) : String.valueOf(i + 1), 13, UiKit.INK);
            target.setPadding(UiKit.dp(host, 5), UiKit.dp(host, 3), 0, 0);
            target.setShadowLayer(UiKit.dp(host, 2), 0, UiKit.dp(host, 1), Color.BLACK);
            GradientDrawable outline = UiKit.background(host, active ? 0x30C8D1F5 : 0x20000000,
                    8, active ? UiKit.ACCENT : Color.WHITE);
            outline.setStroke(UiKit.dp(host, active ? 3 : 2), active ? UiKit.ACCENT : Color.WHITE);
            target.setBackground(outline);
            target.setContentDescription("Face " + (i + 1) + (active ? ", active" : ", use for alignment"));
            target.setSelected(active);
            target.setOnClickListener(view -> {
                if (!active) {
                    dispose();
                    host.saveFrameFace(frame, face.pose(), "editor");
                }
            });
            FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(right - x, bottom - y);
            bounds.leftMargin = x;
            bounds.topMargin = y;
            faceTargets.addView(target, bounds);
        }
    }

    private void rowOptions(ProjectStore.Frame frame) {
        new AlertDialog.Builder(host).setTitle(UiKit.dayLabel(frame.day()))
                .setItems(new String[]{"Move to position", "Move to date", "Adjust alignment",
                        "Use as baseplate", "Choose face", "Delete photo"}, (dialog, which) -> {
                    if (which == 0) moveToPosition(frame);
                    else if (which == 1) {
                        if (hasUnsavedOrderChanges()) {
                            confirmLeave(live -> {
                                live.showEditor();
                                live.moveToDate(frame);
                            });
                        } else {
                            host.moveToDate(frame);
                        }
                    } else if (which == 2) {
                        host.openAdjustAlignment(frame, "editor");
                    } else if (which == 3) {
                        confirmLeave(live -> live.openFrameBaseplate(frame, "editor"));
                    } else if (which == 4) {
                        host.chooseFrameFace(frame, "editor");
                    } else {
                        confirmDeleteFromEditor(frame);
                    }
                }).show();
    }

    private void confirmDeleteFromEditor(ProjectStore.Frame frame) {
        host.confirmDeleteFrame(frame,
                live -> live.onEditorFrameDeleted(frame),
                MainActivity::showEditor);
    }

    private void moveToPosition(ProjectStore.Frame frame) {
        EditText number = new EditText(host);
        number.setInputType(InputType.TYPE_CLASS_NUMBER);
        number.setText(String.valueOf(draftOrder.indexOf(frame) + 1));
        number.setSelectAllOnFocus(true);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Move to position")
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
            int from = draftOrder.indexOf(frame);
            if (from >= 0) {
                draftOrder.remove(from);
                draftOrder.add(position - 1, frame);
                editorPosition = position - 1;
                adapter.notifyItemMoved(from, editorPosition);
                layoutManager.scrollToPositionWithOffset(editorPosition, 0);
                select(editorPosition);
                queueSettle();
            }
            dialog.dismiss();
        }));
        dialog.show();
    }

    private boolean isCurrent() {
        return !disposed && !host.isDestroyed() && host.pageGeneration() == generation;
    }

    private final class StripAdapter extends RecyclerView.Adapter<StripAdapter.TileHolder> {
        @NonNull @Override public TileHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout tile = UiKit.column(host);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(UiKit.dp(host, 4), UiKit.dp(host, 5), UiKit.dp(host, 4), UiKit.dp(host, 4));
            tile.setBackground(UiKit.background(host, UiKit.PANEL, 11, UiKit.BORDER));
            tile.setLayoutParams(new RecyclerView.LayoutParams(tileWidth, ViewGroup.LayoutParams.MATCH_PARENT));

            ImageView thumbnail = UiKit.imagePanel(host);
            thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            tile.addView(thumbnail, new LinearLayout.LayoutParams(UiKit.dp(host, 56), UiKit.dp(host, 74)));

            TextView day = UiKit.text(host, "", 11, UiKit.INK);
            day.setGravity(Gravity.CENTER);
            day.setMaxLines(1);
            day.setEllipsize(TextUtils.TruncateAt.END);
            tile.addView(day, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 25)));
            return new TileHolder(tile, thumbnail, day);
        }

        @Override public void onBindViewHolder(@NonNull TileHolder holder, int position) {
            ProjectStore.Frame frame = draftOrder.get(position);
            String label = UiKit.dayLabel(frame.day());
            holder.day.setText(label);
            holder.itemView.setContentDescription("Scroll to " + label);
            holder.itemView.setOnClickListener(view -> {
                int current = holder.getBindingAdapterPosition();
                if (current != RecyclerView.NO_POSITION) {
                    centerOnTile(holder.itemView, current);
                }
            });

            ProjectStore.Snapshot snap = host.snapshot();
            File file = snap.previewFile(frame);
            holder.thumbnail.setTag(file);
            holder.thumbnail.setImageDrawable(null);
            host.session().loadEditorThumbAsync(snap, frame,
                    () -> isCurrent() && holder.thumbnail.getTag() == file,
                    bitmap -> {
                        if (bitmap != null) holder.thumbnail.setImageBitmap(bitmap);
                    });
        }

        @Override public void onViewRecycled(@NonNull TileHolder holder) {
            holder.thumbnail.setTag(null);
            holder.thumbnail.setImageDrawable(null);
        }

        @Override public int getItemCount() {
            return draftOrder.size();
        }

        final class TileHolder extends RecyclerView.ViewHolder {
            final ImageView thumbnail;
            final TextView day;

            TileHolder(View itemView, ImageView thumbnail, TextView day) {
                super(itemView);
                this.thumbnail = thumbnail;
                this.day = day;
            }
        }
    }
}
