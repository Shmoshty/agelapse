package com.facelapse.app;

import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Manages archive/photo import scanning, project-day grouping, separate close-winner vs quality
 * review, undated archive bypass, duplicate conflict resolution, lazy alternatives picker,
 * alignment review preserving original batch groups, and commit.
 */
final class ImportController {
    record GroupingPlan(List<ProjectStore.Candidate> queue,
                        Map<LocalDate, List<ProjectStore.Candidate>> alternativesByGroup,
                        Set<LocalDate> closeWinners,
                        Set<LocalDate> qualityFlagged,
                        int alternativesCount) {}

    private record ScanWithPlan(int unreadable, GroupingPlan plan) {}

    private final MainActivity host;
    private final ProjectSession.ImportState state;

    ImportController(MainActivity host, ProjectSession.ImportState state) {
        this.host = host;
        this.state = state;
    }

    void clear() {
        File stage = state.stage;
        state.stage = null;
        state.position = 0;
        state.unreadable = 0;
        state.skipped = 0;
        state.alternatives = 0;
        state.keepSavedOnConflict = false;
        state.acceptRemainingPicks = false;
        state.alternativesByGroup.clear();
        state.closeWinners.clear();
        state.qualityFlagged.clear();
        state.queue = List.of();
        state.incoming.clear();
        state.reviewing = null;
        state.reviewDate = null;
        state.alignmentReviewPosition = 0;
        if (stage != null) host.session().releaseStage(stage);
    }

    boolean hasActiveReview() {
        return state.reviewing != null;
    }

    boolean hasActiveSession() {
        return state.stage != null || !state.incoming.isEmpty() || !state.queue.isEmpty();
    }

    void confirmCancel() {
        new AlertDialog.Builder(host)
                .setTitle("Cancel this import?")
                .setMessage("Your existing timeline will stay as it is.")
                .setNegativeButton("Continue import", null)
                .setPositiveButton("Cancel import", (dialog, which) -> {
                    clear();
                    host.showTimeline();
                }).show();
    }

    void scan(List<Uri> uris) {
        clear();
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        state.stage = new File(appContext.getCacheDir(), "import-" + UUID.randomUUID());
        File stage = state.stage;
        session.registerStage(stage);
        ProjectStore.Snapshot snap = host.snapshot();
        int dayStart = snap.dayStart();
        PhotoEngine.Pose reference = snap.reference() == null ? null : snap.reference().pose();
        PhotoEngine.Pose alignment = snap.alignment();
        Map<String, PhotoEngine.Pose> existingDayPoses = buildExistingDayPoses(snap);
        host.runForegroundCancellable("Preparing your photos", "Reading photos and capture dates…",
                cancelled -> {
                    ProjectStore.Scan scan = ProjectStore.scan(appContext, uris, stage, dayStart,
                            existingDayPoses,
                            count -> session.updateProgress("Checked " + count + (count == 1 ? " photo…" : " photos…")),
                            cancelled);
                    session.updateProgress("Ranking candidates…");
                    GroupingPlan plan = planGrouping(scan.ready(), reference, alignment);
                    return new ScanWithPlan(scan.unreadable(), plan);
                },
                (live, result) -> live.importController().onScanComplete(result),
                (live, error) -> live.importController().onScanFailed(error));
    }

    /** Re-imports quarantined local originals from recovery storage using the standard review workflow. */
    void scanLocalFiles(List<File> files) {
        if (files == null || files.isEmpty()) return;
        clear();
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        state.stage = new File(appContext.getCacheDir(), "import-" + UUID.randomUUID());
        File stage = state.stage;
        session.registerStage(stage);
        ProjectStore.Snapshot snap = host.snapshot();
        int dayStart = snap.dayStart();
        PhotoEngine.Pose reference = snap.reference() == null ? null : snap.reference().pose();
        PhotoEngine.Pose alignment = snap.alignment();
        Map<String, PhotoEngine.Pose> existingDayPoses = buildExistingDayPoses(snap);
        List<File> copy = List.copyOf(files);
        host.runForegroundCancellable("Checking recovered photos", "Reading preserved originals…",
                cancelled -> {
                    ProjectStore.Scan scan = ProjectStore.scanLocalFiles(appContext, copy, stage, dayStart,
                            existingDayPoses,
                            count -> session.updateProgress("Checked " + count + (count == 1 ? " photo…" : " photos…")),
                            cancelled);
                    GroupingPlan plan = planGrouping(scan.ready(), reference, alignment);
                    return new ScanWithPlan(scan.unreadable(), plan);
                },
                (live, result) -> live.importController().onScanComplete(result),
                (live, error) -> live.importController().onScanFailed(error));
    }

    private static Map<String, PhotoEngine.Pose> buildExistingDayPoses(ProjectStore.Snapshot snap) {
        Map<String, PhotoEngine.Pose> map = new HashMap<>();
        for (ProjectStore.Frame frame : snap.frames()) {
            map.put(ProjectStore.dayDigestKey(frame.day(), frame.digest()), frame.pose());
        }
        return map;
    }

    private void onScanComplete(ScanWithPlan result) {
        state.unreadable = result.unreadable();
        GroupingPlan plan = result.plan();
        state.queue = plan.queue();
        state.alternativesByGroup.clear();
        state.alternativesByGroup.putAll(plan.alternativesByGroup());
        state.closeWinners.clear();
        state.closeWinners.addAll(plan.closeWinners());
        state.qualityFlagged.clear();
        state.qualityFlagged.addAll(plan.qualityFlagged());
        state.alternatives = plan.alternativesCount();
        advanceImport();
    }

    private void onScanFailed(Exception error) {
        clear();
        host.showTimeline();
        if (!(error instanceof CancellationException)) host.showError(error);
    }

    /** Pure grouping & confirmation-flagging logic, independently unit-tested. */
    static GroupingPlan planGrouping(List<ProjectStore.Candidate> photos,
                                     PhotoEngine.Pose reference,
                                     PhotoEngine.Pose alignmentTarget) {
        List<ProjectStore.Candidate> unknown = new ArrayList<>();
        TreeMap<LocalDate, List<ProjectStore.Candidate>> days = new TreeMap<>();
        for (ProjectStore.Candidate photo : photos) {
            if (photo.day() == null) unknown.add(photo);
            else days.computeIfAbsent(photo.day(), day -> new ArrayList<>()).add(photo);
        }
        List<ProjectStore.Candidate> queue = new ArrayList<>();
        Map<LocalDate, List<ProjectStore.Candidate>> alternativesByGroup = new HashMap<>();
        LinkedHashSet<LocalDate> closeWinners = new LinkedHashSet<>();
        LinkedHashSet<LocalDate> qualityFlagged = new LinkedHashSet<>();
        int alternativesCount = 0;

        for (var entry : days.entrySet()) {
            LocalDate day = entry.getKey();
            boolean ordered = ProjectDay.isOrdered(day);
            List<ProjectStore.Candidate> group = entry.getValue();
            Map<ProjectStore.Candidate, PhotoEngine.Choice> scores = new HashMap<>();
            for (ProjectStore.Candidate photo : group) {
                scores.put(photo, PhotoEngine.score(photo.file(), photo.pose(), reference, alignmentTarget, photo.fallback()));
            }
            group.sort(PhotoEngine.bestFirst(photo -> scores.get(photo).score()));
            alternativesByGroup.put(day, group);
            alternativesCount += group.size() - 1;

            boolean ambiguous = group.stream().anyMatch(ProjectStore.Candidate::dateOnly)
                    && group.stream().anyMatch(ProjectStore.Candidate::shifted);
            if (ambiguous) {
                List<ProjectStore.Candidate> regular = group.stream()
                        .filter(photo -> !photo.shifted()).collect(Collectors.toList());
                List<ProjectStore.Candidate> lateNight = group.stream()
                        .filter(ProjectStore.Candidate::shifted).collect(Collectors.toList());
                if (!ordered && (hasCloseWinner(regular, scores) || hasCloseWinner(lateNight, scores))) {
                    closeWinners.add(day);
                }
                queue.add(regular.get(0));
                queue.add(lateNight.get(0));
                alternativesCount--;
            } else {
                ProjectStore.Candidate first = group.get(0);
                PhotoEngine.Choice topScore = scores.get(first);
                if (!ordered) {
                    if (hasCloseWinner(group, scores)) {
                        closeWinners.add(day);
                    } else if (first.pose() != null && topScore.cue() != null) {
                        qualityFlagged.add(day);
                    }
                }
                queue.add(first);
            }
        }
        queue.addAll(unknown);
        return new GroupingPlan(queue, alternativesByGroup, closeWinners, qualityFlagged, alternativesCount);
    }

    private static boolean hasCloseWinner(List<ProjectStore.Candidate> candidates,
                                          Map<ProjectStore.Candidate, PhotoEngine.Choice> scores) {
        if (candidates.size() < 2) return false;
        ProjectStore.Candidate first = candidates.get(0);
        return candidates.stream()
                .filter(photo -> !first.digest().equals(photo.digest()))
                .findFirst()
                .map(second -> {
                    PhotoEngine.Choice c1 = scores.get(first);
                    PhotoEngine.Choice c2 = scores.get(second);
                    return PhotoEngine.needsWinnerConfirmation(c1, c2) || c1.needsBaseplateUpgrade();
                })
                .orElse(false);
    }

    private void advanceImport() {
        while (state.position < state.queue.size()) {
            ProjectStore.Candidate photo = state.queue.get(state.position);
            LocalDate day = photo.day();
            if (state.keepSavedOnConflict && host.existingFrame(day) != null) {
                state.skipped++;
                state.position++;
                continue;
            }
            if (identicalOn(day, photo)) {
                // If the group contains a distinct alternate shot for the same day, keep it reviewable
                // rather than silently discarding the entire group because the top pick matched the saved photo.
                ProjectStore.Candidate distinctAlt = firstDistinctAlternative(day, photo.digest());
                if (distinctAlt == null) {
                    state.skipped++;
                    state.position++;
                    continue;
                }
                photo = distinctAlt;
            }
            boolean needsReview = day == null
                    || occupied(day)
                    || (photo.pose() == null && !ProjectDay.isOrdered(day))
                    || (!state.acceptRemainingPicks && (state.closeWinners.contains(day)
                            || state.qualityFlagged.contains(day)));
            if (needsReview) {
                state.reviewing = photo;
                state.reviewDate = day;
                showImportReview();
                return;
            }
            state.incoming.put(day, new ProjectSession.ImportState.StagedPick(photo, day));
            state.position++;
        }
        state.reviewing = null;
        showImportSummary();
    }

    private ProjectStore.Candidate firstDistinctAlternative(LocalDate day, String existingDigest) {
        if (day == null || existingDigest == null) return null;
        List<ProjectStore.Candidate> group = state.alternativesByGroup.getOrDefault(day, List.of());
        for (ProjectStore.Candidate candidate : group) {
            if (!existingDigest.equals(candidate.digest())) return candidate;
        }
        return null;
    }

    private boolean occupied(LocalDate date) {
        return date != null && (state.incoming.containsKey(date) || host.existingFrame(date) != null);
    }

    private boolean identicalOn(LocalDate date, ProjectStore.Candidate photo) {
        if (date == null) return false;
        ProjectSession.ImportState.StagedPick staged = state.incoming.get(date);
        if (staged != null) return staged.photo().digest().equals(photo.digest());
        ProjectStore.Frame existing = host.existingFrame(date);
        return existing != null && existing.digest().equals(photo.digest());
    }

    void showImportReview() {
        if (state.reviewing == null) {
            showImportSummary();
            return;
        }
        LinearLayout root = host.openPage("importReview");
        ProjectStore.Candidate reviewing = state.reviewing;
        LocalDate reviewDate = state.reviewDate;
        boolean conflict = occupied(reviewDate);
        List<ProjectStore.Candidate> group = state.alternativesByGroup.getOrDefault(reviewing.day(), List.of());
        boolean closeWinner = group.size() > 1 && state.closeWinners.contains(reviewing.day());
        boolean qualityWarning = state.qualityFlagged.contains(reviewing.day());
        PhotoEngine.Pose reference = host.snapshot().reference() == null ? null : host.snapshot().reference().pose();
        PhotoEngine.Choice evaluated = PhotoEngine.score(reviewing.file(), reviewing.pose(),
                reference, host.snapshot().alignment(), reviewing.fallback());

        String heading = reviewDate == null ? "Choose a date"
                : conflict ? "Review duplicate date"
                : closeWinner ? "Confirm batch photo" : "Review photo";
        UiKit.bar(host, root, heading, this::confirmCancel, null, null, null);

        String message = reviewDate == null ? "We couldn’t find a capture date for this photo."
                : conflict ? (reviewing.shifted() && state.incoming.containsKey(reviewDate)
                        ? "A late-night batch overlaps a photo with no capture time. Keep one or change its date."
                        : "There’s already a photo for this date.")
                : closeWinner ? (evaluated.cue() != null ? evaluated.cue()
                        : "The top shots scored closely. Review the crops and choose a photo.")
                : qualityWarning && evaluated.cue() != null ? evaluated.cue()
                : reviewing.pose() == null ? ("multiple_faces".equals(reviewing.fallback())
                        ? "Multiple faces found. Tap Choose face or keep this photo centered."
                        : "Choose a face or keep this photo centered.")
                : "Review the updated crop before using this photo.";

        LinearLayout previewSection = UiKit.column(host);
        LinearLayout previewRow = UiKit.line(host);
        previewRow.setBaselineAligned(false);
        if (conflict) {
            LinearLayout compareLabels = UiKit.line(host);
            compareLabels.addView(UiKit.text(host, "Current photo", 13, UiKit.MUTED),
                    new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.addView(UiKit.text(host, "Imported photo", 13, UiKit.MUTED),
                    new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.setPadding(0, 0, 0, UiKit.dp(host, 6));
            previewSection.addView(compareLabels);
            ProjectSession.ImportState.StagedPick staged = state.incoming.get(reviewDate);
            ProjectStore.Frame existing = host.existingFrame(reviewDate);
            ImageView current = UiKit.imagePanel(host);
            if (staged != null) {
                host.showRendered(current, staged.photo().file(), staged.photo().pose());
            } else if (existing != null) {
                int generation = host.pageGeneration();
                host.session().loadPreviewAsync(host.snapshot(), existing,
                        () -> !host.isDestroyed() && host.pageGeneration() == generation,
                        bundle -> {
                            if (bundle != null) current.setImageBitmap(bundle.preview());
                        });
            }
            current.setContentDescription("Current photo for " + UiKit.dayLabel(reviewDate));
            LinearLayout.LayoutParams left = new LinearLayout.LayoutParams(0, -1, 1);
            left.rightMargin = UiKit.dp(host, 6);
            previewRow.addView(current, left);
        }
        ImageView candidate = UiKit.imagePanel(host);
        host.showRendered(candidate, reviewing.file(), reviewing.pose());
        candidate.setContentDescription("Incoming photo, " + reviewing.name());
        previewRow.addView(candidate, new LinearLayout.LayoutParams(0, -1, 1));
        previewSection.addView(previewRow, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout controlsColumn = UiKit.column(host);
        controlsColumn.addView(UiKit.text(host, message, 15, UiKit.MUTED));
        TextView fileName = UiKit.text(host, reviewing.name(), 13, UiKit.MUTED);
        fileName.setMaxLines(1);
        fileName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileName.setPadding(0, UiKit.dp(host, 4), 0, UiKit.dp(host, 8));
        controlsColumn.addView(fileName);

        if (group.size() > 1) {
            UiKit.addButton(host, controlsColumn, host.getString(R.string.compare_batch_photos, group.size()), false,
                    () -> showAlternativesDialog(group, chosen -> {
                        state.reviewing = chosen;
                        showImportReview();
                    }), 8);
        }
        UiKit.addButton(host, controlsColumn, reviewing.pose() == null ? "Choose face" : "Change face", false,
                () -> host.chooseFace(
                        reviewing.file(), host.snapshot().alignment(), false,
                        live -> live.importController().showImportReview(),
                        (live, selectedPose) -> live.importController().onFaceChosenForReview(reviewing, selectedPose)), 8);

        UiKit.addButton(host, controlsColumn,
                reviewDate == null ? "Set photo date" : UiKit.dayLabel(reviewDate) + " · Change date",
                false, () -> host.pickDate(reviewDate == null ? LocalDate.now() : reviewDate, date -> {
                    state.reviewDate = date;
                    showImportReview();
                }), 10);

        if (conflict) {
            UiKit.addButton(host, controlsColumn, "Keep existing photo", true, () -> {
                state.skipped++;
                state.position++;
                advanceImport();
            }, 8);
            Button replace = UiKit.addButton(host, controlsColumn, "Replace photo", false, () -> {
                state.incoming.put(reviewDate, new ProjectSession.ImportState.StagedPick(reviewing, reviewing.day()));
                state.position++;
                advanceImport();
            }, 8);
            replace.setEnabled(reviewDate != null);
        } else {
            Button accept = UiKit.addButton(host, controlsColumn, "Use photo", true, () -> {
                state.incoming.put(reviewDate, new ProjectSession.ImportState.StagedPick(reviewing, reviewing.day()));
                state.position++;
                advanceImport();
            }, 8);
            accept.setEnabled(reviewDate != null);
            if (reviewDate == null) {
                UiKit.addButton(host, controlsColumn, "Keep in order without dates", false,
                        this::keepRemainingUndatedInOrder, 8);
            }
            UiKit.addButton(host, controlsColumn, "Skip photo", false, () -> {
                state.skipped++;
                state.position++;
                advanceImport();
            }, 8);
            if (reviewDate != null && hasRemainingAutoPicksToReview()) {
                UiKit.addButton(host, controlsColumn, "Accept remaining picks", false, () -> {
                    state.acceptRemainingPicks = true;
                    state.incoming.put(reviewDate, new ProjectSession.ImportState.StagedPick(reviewing, reviewing.day()));
                    state.position++;
                    advanceImport();
                }, 8);
            }
        }
        if (host.existingFrame(reviewDate) != null && state.position + 1 < state.queue.size()) {
            UiKit.addButton(host, controlsColumn, "Keep all saved photos", false, () -> {
                state.keepSavedOnConflict = true;
                state.skipped++;
                state.position++;
                advanceImport();
            }, 8);
        }
        if (state.position + 1 < state.queue.size()) {
            TextView remaining = UiKit.text(host, "Photo " + (state.position + 1) + " of " + state.queue.size(),
                    13, UiKit.MUTED);
            remaining.setGravity(Gravity.CENTER);
            remaining.setPadding(0, UiKit.dp(host, 6), 0, 0);
            controlsColumn.addView(remaining);
        }

        android.widget.ScrollView controlsScroll = new android.widget.ScrollView(host);
        controlsScroll.addView(controlsColumn);

        if (UiKit.isCompactLandscape(host)) {
            LinearLayout split = UiKit.line(host);
            split.setBaselineAligned(false);
            split.addView(previewSection, new LinearLayout.LayoutParams(0, -1, 1.15f));
            controlsScroll.setPadding(UiKit.dp(host, 12), 0, 0, 0);
            split.addView(controlsScroll, new LinearLayout.LayoutParams(0, -1, 1f));
            root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            root.addView(previewSection, new LinearLayout.LayoutParams(-1, 0, 1.1f));
            LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, 0, 1f);
            scrollParams.topMargin = UiKit.dp(host, 8);
            root.addView(controlsScroll, scrollParams);
        }
    }

    private boolean hasRemainingAutoPicksToReview() {
        for (int i = state.position + 1; i < state.queue.size(); i++) {
            LocalDate day = state.queue.get(i).day();
            if (day != null && (state.closeWinners.contains(day) || state.qualityFlagged.contains(day))) {
                return true;
            }
        }
        return false;
    }

    private void keepRemainingUndatedInOrder() {
        List<ProjectStore.Candidate> undated = new ArrayList<>();
        int cursor = state.position;
        if (state.reviewing != null && state.reviewDate == null) {
            undated.add(state.reviewing);
            cursor++;
        }
        while (cursor < state.queue.size()) {
            ProjectStore.Candidate candidate = state.queue.get(cursor);
            if (candidate.day() != null) break;
            undated.add(candidate);
            cursor++;
        }
        if (undated.isEmpty()) {
            advanceImport();
            return;
        }
        List<LocalDate> slots = allocateUndatedAppendSlots(host.snapshot().frames(),
                state.incoming.keySet(), undated.size());
        if (slots == null) {
            host.message("Can’t append " + undated.size()
                    + (undated.size() == 1 ? " undated photo" : " undated photos")
                    + ": sequence position would exceed " + ProjectDay.MAX_ORDERED_POSITION
                    + ". Choose a calendar date instead.");
            return;
        }
        for (int i = 0; i < undated.size(); i++) {
            state.incoming.put(slots.get(i), new ProjectSession.ImportState.StagedPick(undated.get(i), null));
        }
        state.position += undated.size();
        advanceImport();
    }

    /** Returns sequential undated slots if capacity permits, or null if appending would exceed MAX_ORDERED_POSITION. */
    static List<LocalDate> allocateUndatedAppendSlots(List<ProjectStore.Frame> existingFrames,
                                                      Set<LocalDate> incomingDays, int count) {
        if (count <= 0) return List.of();
        int nextPos = nextUndatedSequencePosition(existingFrames, incomingDays);
        if (nextPos <= 0 || (long) nextPos + count - 1 > ProjectDay.MAX_ORDERED_POSITION) {
            return null;
        }
        List<LocalDate> slots = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            slots.add(ProjectDay.ordered(nextPos + i));
        }
        return slots;
    }

    static int nextUndatedSequencePosition(List<ProjectStore.Frame> existingFrames, Set<LocalDate> incomingDays) {
        int max = 0;
        for (ProjectStore.Frame frame : existingFrames) {
            if (ProjectDay.isOrdered(frame.day())) max = Math.max(max, ProjectDay.position(frame.day()));
        }
        for (LocalDate day : incomingDays) {
            if (ProjectDay.isOrdered(day)) max = Math.max(max, ProjectDay.position(day));
        }
        return max + 1;
    }

    private void onFaceChosenForReview(ProjectStore.Candidate reviewing, PhotoEngine.Pose selectedPose) {
        state.reviewing = reviewing.withPose(selectedPose);
        showImportReview();
    }

    /** Lazy-loaded RecyclerView dialog so large batches only decode/render visible thumbnails. */
    private void showAlternativesDialog(List<ProjectStore.Candidate> group,
                                        Consumer<ProjectStore.Candidate> onPick) {
        PhotoEngine.Pose reference = host.snapshot().reference() == null ? null : host.snapshot().reference().pose();
        PhotoEngine.Pose alignment = host.snapshot().alignment();
        RecyclerView list = new RecyclerView(host);
        list.setLayoutManager(new LinearLayoutManager(host));
        int pad = UiKit.dp(host, 12);
        list.setPadding(pad, pad, pad, pad);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Choose a shot")
                .setView(list).setNegativeButton("Cancel", null).create();
        list.setAdapter(new RecyclerView.Adapter<AlternativeHolder>() {
            @NonNull @Override public AlternativeHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
                LinearLayout row = UiKit.line(host);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setBackground(UiKit.background(host, UiKit.PANEL, 18, UiKit.BORDER));
                int inner = UiKit.dp(host, 8);
                row.setPadding(inner, inner, inner, inner);
                RecyclerView.LayoutParams params = new RecyclerView.LayoutParams(-1, -2);
                params.bottomMargin = UiKit.dp(host, 8);
                row.setLayoutParams(params);

                ImageView photo = UiKit.imagePanel(host);
                row.addView(photo, new LinearLayout.LayoutParams(UiKit.dp(host, 58), UiKit.dp(host, 76)));
                TextView label = UiKit.text(host, "", 15, UiKit.INK);
                label.setPadding(UiKit.dp(host, 10), 0, UiKit.dp(host, 6), 0);
                row.addView(label, new LinearLayout.LayoutParams(0, -2, 1));
                Button use = UiKit.button(host, "Use", false, () -> {});
                row.addView(use, new LinearLayout.LayoutParams(-2, UiKit.dp(host, 44)));
                return new AlternativeHolder(row, photo, label, use);
            }

            @Override public void onBindViewHolder(@NonNull AlternativeHolder holder, int position) {
                ProjectStore.Candidate photo = group.get(position);
                PhotoEngine.Choice evaluated = PhotoEngine.score(photo.file(), photo.pose(), reference, alignment, photo.fallback());
                String cueSuffix = evaluated.cue() != null ? " · " + evaluated.cue() : "";
                String text = (position == 0 ? "Top pick · " : "") + photo.name() + cueSuffix;
                holder.label.setText(text);
                holder.photo.setImageDrawable(null);
                holder.photo.setContentDescription(text);
                host.showRendered(holder.photo, photo.file(), photo.pose());
                holder.action.setOnClickListener(v -> {
                    dialog.dismiss();
                    onPick.accept(photo);
                });
            }

            @Override public void onViewRecycled(@NonNull AlternativeHolder holder) {
                MainActivity.cancelRendered(holder.photo);
            }

            @Override public int getItemCount() {
                return group.size();
            }
        });
        dialog.show();
    }

    private static final class AlternativeHolder extends RecyclerView.ViewHolder {
        final ImageView photo;
        final TextView label;
        final Button action;

        AlternativeHolder(View itemView, ImageView photo, TextView label, Button action) {
            super(itemView);
            this.photo = photo;
            this.label = label;
            this.action = action;
        }
    }

    void showImportSummary() {
        LinearLayout root = host.openPage("importSummary");
        UiKit.bar(host, root, "Review import", null, null, null, null);
        LinearLayout summary = UiKit.card(host);
        summary.addView(UiKit.text(host, state.incoming.isEmpty() ? "No new photos"
                : state.incoming.size() + (state.incoming.size() == 1 ? " photo ready" : " photos ready"),
                26, UiKit.INK));
        if (!state.incoming.isEmpty()) {
            long undated = state.incoming.keySet().stream().filter(ProjectDay::isOrdered).count();
            if (undated > 0) UiKit.paddedText(host, summary, undated + " in the undated sequence");
            LocalDate firstDated = state.incoming.keySet().stream().filter(date -> !ProjectDay.isOrdered(date))
                    .findFirst().orElse(null);
            if (firstDated != null) {
                UiKit.paddedText(host, summary,
                        UiKit.dayLabel(firstDated) + " – " + UiKit.dayLabel(state.incoming.lastKey()));
            }
        }
        if (state.alternatives > 0) {
            UiKit.paddedText(host, summary, state.alternatives == 1
                    ? "Picked the best shot from one batch (you can change picks during alignment review)"
                    : "Best matches picked from " + state.alternatives + " extra shots (you can change picks during alignment review)");
        }
        if (state.skipped > 0) {
            UiKit.paddedText(host, summary, state.skipped + (state.skipped == 1 ? " photo skipped" : " photos skipped"));
        }
        if (state.unreadable > 0) {
            UiKit.paddedText(host, summary, "Couldn’t read " + state.unreadable
                    + (state.unreadable == 1 ? " item" : " items"));
        }
        root.addView(summary);
        root.addView(new View(host), new LinearLayout.LayoutParams(-1, 0, 1));
        if (state.incoming.isEmpty()) {
            UiKit.addButton(host, root, "Back to timeline", true, () -> {
                clear();
                host.showTimeline();
            }, 12);
        } else {
            UiKit.addButton(host, root, "Review alignment", true, () -> reviewImportAlignment(0), 12);
            UiKit.addButton(host, root, "Cancel import", false, () -> {
                clear();
                host.showTimeline();
            }, 8);
        }
    }

    void reviewImportAlignment(int startIndex) {
        if (state.incoming.isEmpty()) {
            showImportSummary();
            return;
        }
        List<AlignmentReviewController.Candidate> candidates = orderedAlignmentCandidates();
        LinearLayout root = host.openPage("importAlignment");
        String action = candidates.size() == 1 ? "Add to timeline" : "Add " + candidates.size() + " photos";
        new AlignmentReviewController(host, candidates, this::showImportSummary, "Back to import",
                action, this::commitImport,
                candidate -> {
                    LocalDate groupDay = candidate.sourceGroupDay();
                    return groupDay == null ? 0 : state.alternativesByGroup.getOrDefault(groupDay, List.of()).size();
                },
                candidate -> {
                    LocalDate groupDay = candidate.sourceGroupDay();
                    List<ProjectStore.Candidate> group = groupDay == null
                            ? List.of() : state.alternativesByGroup.getOrDefault(groupDay, List.of());
                    if (group.size() <= 1) return;
                    showAlternativesDialog(group, chosen -> {
                        state.incoming.put(candidate.day(),
                                new ProjectSession.ImportState.StagedPick(chosen, groupDay));
                        reviewImportAlignment(indexOfAlignmentCandidate(candidate.day()));
                    });
                },
                candidate -> {
                    int idx = indexOfAlignmentCandidate(candidate.day());
                    host.chooseFace(candidate.source(), host.snapshot().alignment(), false,
                            live -> live.importController().reviewImportAlignment(idx),
                            (live, selectedPose) -> live.importController().onFaceChosenInAlignmentReview(
                                    candidate.day(), selectedPose, idx));
                },
                candidate -> {
                    int idx = indexOfAlignmentCandidate(candidate.day());
                    state.incoming.remove(candidate.day());
                    state.skipped++;
                    if (state.incoming.isEmpty()) showImportSummary();
                    else reviewImportAlignment(Math.min(idx, state.incoming.size() - 1));
                },
                pos -> state.alignmentReviewPosition = pos).show(root, startIndex);
    }

    /** Orders alignment-review candidates with flagged / no-face / close-winner shots first. */
    private List<AlignmentReviewController.Candidate> orderedAlignmentCandidates() {
        List<AlignmentReviewController.Candidate> flagged = new ArrayList<>();
        List<AlignmentReviewController.Candidate> regular = new ArrayList<>();
        state.incoming.forEach((date, pick) -> {
            LocalDate groupDay = pick.sourceGroupDay();
            boolean needsAttention = pick.photo().pose() == null
                    || (groupDay != null && (state.closeWinners.contains(groupDay)
                    || state.qualityFlagged.contains(groupDay)));
            AlignmentReviewController.Candidate item = new AlignmentReviewController.Candidate(
                    pick.photo().file(), pick.photo().pose(), date, groupDay);
            if (needsAttention) flagged.add(item);
            else regular.add(item);
        });
        flagged.addAll(regular);
        return flagged;
    }

    private int indexOfAlignmentCandidate(LocalDate day) {
        List<AlignmentReviewController.Candidate> ordered = orderedAlignmentCandidates();
        for (int i = 0; i < ordered.size(); i++) {
            if (ordered.get(i).day().equals(day)) return i;
        }
        return 0;
    }

    private void onFaceChosenInAlignmentReview(LocalDate day, PhotoEngine.Pose selectedPose, int index) {
        ProjectSession.ImportState.StagedPick existing = state.incoming.get(day);
        if (existing != null) {
            state.incoming.put(day, new ProjectSession.ImportState.StagedPick(
                    existing.photo().withPose(selectedPose), existing.sourceGroupDay()));
        }
        reviewImportAlignment(indexOfAlignmentCandidate(day));
    }

    void resumeAlignmentReview() {
        reviewImportAlignment(state.alignmentReviewPosition);
    }

    private void commitImport() {
        List<ProjectStore.Selection> photos = new ArrayList<>();
        Set<String> committedDigests = new LinkedHashSet<>();
        state.incoming.forEach((date, pick) -> {
            photos.add(new ProjectStore.Selection(pick.photo(), date));
            committedDigests.add(pick.photo().digest());
        });
        ProjectSession session = host.session();
        ProjectStore targetStore = host.store();
        LocalDate lastDay = photos.get(photos.size() - 1).day();
        int countTotal = photos.size();
        host.runForegroundCancellable("Adding photos", "Saving aligned previews…", cancelled -> {
            targetStore.save(photos, count -> session.updateProgress("Saved " + count + " of " + countTotal + " photos…"),
                    cancelled);
            // If any imported photo came from recovery quarantine, remove its duplicate quarantined copy now.
            targetStore.removeQuarantinedDigests(committedDigests);
            ProjectStore.Snapshot updated = targetStore.snapshot();
            session.publishSnapshot(updated);
            return updated;
        }, (live, updated) -> {
            live.onImportCommitted(updated, lastDay, countTotal);
            live.importController().clear();
        }, (live, error) -> {
            live.importController().showImportSummary();
            if (!(error instanceof CancellationException)) live.showError(error);
        });
    }
}
