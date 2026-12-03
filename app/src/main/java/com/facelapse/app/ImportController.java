package com.facelapse.app;

import android.app.AlertDialog;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;

/**
 * Manages archive/photo import scanning, project-day grouping, close-winner & quality review,
 * duplicate conflict resolution, alignment review with alternative overrides, and commit.
 */
final class ImportController {
    private final MainActivity host;
    private File importStage;
    private List<ProjectStore.Candidate> importQueue = List.of();
    private final TreeMap<LocalDate, ProjectStore.Candidate> incoming = new TreeMap<>();
    private final Map<LocalDate, List<ProjectStore.Candidate>> importAlternatives = new HashMap<>();
    private final LinkedHashSet<LocalDate> closeImportWinners = new LinkedHashSet<>();
    private int importPosition;
    private int unreadable;
    private int alternatives;
    private int skipped;
    private boolean keepSavedOnConflict;
    private ProjectStore.Candidate reviewing;
    private LocalDate reviewDate;

    ImportController(MainActivity host) {
        this.host = host;
    }

    void clear() {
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
        if (stage != null) host.session().releaseStage(stage);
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
        importStage = new File(host.getCacheDir(), "import-" + UUID.randomUUID());
        File stage = importStage;
        host.session().registerStage(stage);
        host.runCancellable("Preparing your photos", "Reading photos and capture dates…",
                cancelled -> ProjectStore.scan(host, uris, stage, host.snapshot().dayStart(),
                        count -> host.progress("Checked " + count + (count == 1 ? " photo…" : " photos…")),
                        cancelled),
                scan -> {
                    unreadable = scan.unreadable();
                    groupImport(scan.ready());
                    advanceImport();
                }, error -> {
                    clear();
                    host.showTimeline();
                    if (!(error instanceof CancellationException)) host.showError(error);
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
        PhotoEngine.Pose reference = host.snapshot().reference() == null ? null : host.snapshot().reference().pose();
        PhotoEngine.Pose target = host.store().alignment();
        for (var entry : days.entrySet()) {
            LocalDate day = entry.getKey();
            List<ProjectStore.Candidate> group = entry.getValue();
            Map<ProjectStore.Candidate, PhotoEngine.Choice> scores = new HashMap<>();
            for (ProjectStore.Candidate photo : group) {
                scores.put(photo, PhotoEngine.score(photo.file(), photo.pose(), reference, target));
            }
            group.sort(PhotoEngine.bestFirst(photo -> scores.get(photo).score()));
            importAlternatives.put(day, group);
            alternatives += group.size() - 1;
            boolean ambiguous = group.stream().anyMatch(ProjectStore.Candidate::dateOnly)
                    && group.stream().anyMatch(ProjectStore.Candidate::shifted);
            if (ambiguous) {
                List<ProjectStore.Candidate> regular = group.stream()
                        .filter(photo -> !photo.shifted()).collect(java.util.stream.Collectors.toList());
                List<ProjectStore.Candidate> lateNight = group.stream()
                        .filter(ProjectStore.Candidate::shifted).collect(java.util.stream.Collectors.toList());
                if (hasCloseWinner(regular, scores) || hasCloseWinner(lateNight, scores)) {
                    closeImportWinners.add(day);
                }
                queue.add(regular.get(0));
                queue.add(lateNight.get(0));
                alternatives--;
            } else {
                ProjectStore.Candidate first = group.get(0);
                if (hasCloseWinner(group, scores) || scores.get(first).cue() != null) {
                    closeImportWinners.add(day);
                }
                queue.add(first);
            }
        }
        queue.addAll(unknown);
        importQueue = queue;
    }

    private static boolean hasCloseWinner(List<ProjectStore.Candidate> candidates,
                                          Map<ProjectStore.Candidate, PhotoEngine.Choice> scores) {
        if (candidates.size() < 2) return false;
        ProjectStore.Candidate first = candidates.get(0);
        return candidates.stream()
                .filter(photo -> !first.digest().equals(photo.digest()))
                .findFirst()
                .map(second -> PhotoEngine.needsWinnerConfirmation(scores.get(first), scores.get(second)))
                .orElse(false);
    }

    private void advanceImport() {
        while (importPosition < importQueue.size()) {
            ProjectStore.Candidate photo = importQueue.get(importPosition);
            LocalDate day = photo.day();
            if (identicalOn(day, photo) || keepSavedOnConflict && host.existingFrame(day) != null) {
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

    private boolean occupied(LocalDate date) {
        return date != null && (incoming.containsKey(date) || host.existingFrame(date) != null);
    }

    private boolean identicalOn(LocalDate date, ProjectStore.Candidate photo) {
        if (date == null) return false;
        ProjectStore.Candidate staged = incoming.get(date);
        if (staged != null) return staged.digest().equals(photo.digest());
        ProjectStore.Frame existing = host.existingFrame(date);
        return existing != null && existing.digest().equals(photo.digest());
    }

    private void showImportReview() {
        LinearLayout root = host.openPage("importReview");
        boolean conflict = occupied(reviewDate);
        boolean closeWinner = closeImportWinners.contains(reviewing.day());
        PhotoEngine.Pose reference = host.snapshot().reference() == null ? null : host.snapshot().reference().pose();
        PhotoEngine.Choice evaluated = PhotoEngine.score(reviewing.file(), reviewing.pose(),
                reference, host.store().alignment());

        UiKit.bar(host, root, reviewDate == null ? "Choose a date"
                : conflict ? "Review duplicate date"
                : closeWinner ? "Confirm batch photo" : "Review photo", null, null, null, null);

        String message = reviewDate == null ? "We couldn’t find a capture date for this photo."
                : conflict ? (reviewing.shifted() && incoming.containsKey(reviewDate)
                        ? "A late-night batch overlaps a photo with no capture time. Keep one or change its date."
                        : "There’s already a photo for this date.")
                : closeWinner ? (evaluated.cue() != null ? evaluated.cue()
                        : "The top shots scored closely. Review the crops and choose a photo.")
                : reviewing.pose() == null ? "Choose a face or keep this photo centered."
                : "Review the updated crop before using this photo.";
        root.addView(UiKit.text(host, message, 15, UiKit.MUTED));

        TextView fileName = UiKit.text(host, reviewing.name(), 13, UiKit.MUTED);
        fileName.setMaxLines(1);
        fileName.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        fileName.setPadding(0, UiKit.dp(host, 4), 0, UiKit.dp(host, 12));
        root.addView(fileName);

        LinearLayout previewRow = UiKit.line(host);
        previewRow.setBaselineAligned(false);
        if (conflict) {
            LinearLayout compareLabels = UiKit.line(host);
            compareLabels.addView(UiKit.text(host, "Current photo", 13, UiKit.MUTED),
                    new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.addView(UiKit.text(host, "Imported photo", 13, UiKit.MUTED),
                    new LinearLayout.LayoutParams(0, -2, 1));
            compareLabels.setPadding(0, 0, 0, UiKit.dp(host, 6));
            root.addView(compareLabels);
            ProjectStore.Candidate staged = incoming.get(reviewDate);
            ProjectStore.Frame existing = host.existingFrame(reviewDate);
            ImageView current = UiKit.imagePanel(host);
            if (staged != null) {
                host.showRendered(current, staged.file(), staged.pose());
            } else if (existing != null) {
                int generation = host.pageGeneration();
                host.session().loadPreviewAsync(host.store().preview(existing), bundle -> {
                    if (!host.isDestroyed() && host.pageGeneration() == generation && bundle != null) {
                        current.setImageBitmap(bundle.preview());
                    }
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
        root.addView(previewRow, new LinearLayout.LayoutParams(-1, 0, 1));

        List<ProjectStore.Candidate> group = importAlternatives.getOrDefault(reviewing.day(), List.of());
        if (group.size() > 1) {
            UiKit.addButton(host, root, "Compare batch photos (" + group.size() + ")", false,
                    () -> showAlternativesDialog(group, chosen -> {
                        reviewing = chosen;
                        showImportReview();
                    }), 8);
        }
        if (reviewing.pose() == null) {
            UiKit.addButton(host, root, "Choose face", false, () -> host.chooseFace(
                    reviewing.file(), host.store().alignment(), false,
                    this::showImportReview, selectedPose -> {
                        reviewing = reviewing.withPose(selectedPose);
                        showImportReview();
                    }), 8);
        }

        UiKit.addButton(host, root,
                reviewDate == null ? "Set photo date" : UiKit.dayLabel(reviewDate) + " · Change date",
                false, () -> host.pickDate(reviewDate == null ? LocalDate.now() : reviewDate, date -> {
                    reviewDate = date;
                    showImportReview();
                }), 10);

        if (conflict) {
            UiKit.addButton(host, root, "Keep existing photo", true, () -> {
                skipped++;
                importPosition++;
                advanceImport();
            }, 8);
            Button replace = UiKit.addButton(host, root, "Replace photo", false, () -> {
                incoming.put(reviewDate, reviewing);
                importPosition++;
                advanceImport();
            }, 8);
            replace.setEnabled(reviewDate != null);
        } else {
            Button accept = UiKit.addButton(host, root, "Use photo", true, () -> {
                incoming.put(reviewDate, reviewing);
                importPosition++;
                advanceImport();
            }, 8);
            accept.setEnabled(reviewDate != null);
            UiKit.addButton(host, root, "Skip photo", false, () -> {
                skipped++;
                importPosition++;
                advanceImport();
            }, 8);
        }
        if (host.existingFrame(reviewDate) != null && importPosition + 1 < importQueue.size()) {
            UiKit.addButton(host, root, "Keep all saved photos", false, () -> {
                keepSavedOnConflict = true;
                skipped++;
                importPosition++;
                advanceImport();
            }, 8);
        }
        if (importPosition + 1 < importQueue.size()) {
            TextView remaining = UiKit.text(host, "Photo " + (importPosition + 1) + " of " + importQueue.size(),
                    13, UiKit.MUTED);
            remaining.setGravity(Gravity.CENTER);
            root.addView(remaining);
        }
    }

    private void showAlternativesDialog(List<ProjectStore.Candidate> group,
                                        java.util.function.Consumer<ProjectStore.Candidate> onPick) {
        ScrollView scroll = new ScrollView(host);
        LinearLayout list = UiKit.column(host);
        scroll.addView(list);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("Choose a shot")
                .setView(scroll).setNegativeButton("Cancel", null).create();
        for (int i = 0; i < group.size(); i++) {
            ProjectStore.Candidate photo = group.get(i);
            String label = (i == 0 ? "Top pick · " : "") + photo.name();
            host.addPhotoRow(list, photo.file(), photo.pose(), label, "Use", () -> {
                dialog.dismiss();
                onPick.accept(photo);
            });
        }
        dialog.show();
    }

    void showImportSummary() {
        LinearLayout root = host.openPage("importSummary");
        UiKit.bar(host, root, "Review import", null, null, null, null);
        LinearLayout summary = UiKit.card(host);
        summary.addView(UiKit.text(host, incoming.isEmpty() ? "No new photos"
                : incoming.size() + (incoming.size() == 1 ? " photo ready" : " photos ready"), 26, UiKit.INK));
        if (!incoming.isEmpty()) {
            long undated = incoming.keySet().stream().filter(ProjectDay::isOrdered).count();
            if (undated > 0) UiKit.paddedText(host, summary, undated + " in the undated sequence");
            LocalDate firstDated = incoming.keySet().stream().filter(date -> !ProjectDay.isOrdered(date))
                    .findFirst().orElse(null);
            if (firstDated != null) {
                UiKit.paddedText(host, summary, UiKit.dayLabel(firstDated) + " – " + UiKit.dayLabel(incoming.lastKey()));
            }
        }
        if (alternatives > 0) {
            UiKit.paddedText(host, summary, alternatives == 1
                    ? "Picked the best shot from one batch (you can change picks during alignment review)"
                    : "Best matches picked from " + alternatives + " extra shots (you can change picks during alignment review)");
        }
        if (skipped > 0) {
            UiKit.paddedText(host, summary, skipped + (skipped == 1 ? " photo skipped" : " photos skipped"));
        }
        if (unreadable > 0) {
            UiKit.paddedText(host, summary, "Couldn’t read " + unreadable + (unreadable == 1 ? " item" : " items"));
        }
        root.addView(summary);
        root.addView(new View(host), new LinearLayout.LayoutParams(-1, 0, 1));
        if (incoming.isEmpty()) {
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

    private void reviewImportAlignment(int startIndex) {
        List<AlignmentReviewController.Candidate> candidates = new ArrayList<>();
        incoming.forEach((date, photo) -> candidates.add(
                new AlignmentReviewController.Candidate(photo.file(), photo.pose(), date)));
        LinearLayout root = host.openPage("importAlignment");
        String action = candidates.size() == 1 ? "Add to timeline" : "Add " + candidates.size() + " photos";
        new AlignmentReviewController(host, candidates, this::showImportSummary, "Back to import",
                action, this::commitImport,
                day -> importAlternatives.getOrDefault(day, List.of()).size(),
                day -> {
                    List<ProjectStore.Candidate> group = importAlternatives.getOrDefault(day, List.of());
                    if (group.size() <= 1) return;
                    showAlternativesDialog(group, chosen -> {
                        incoming.put(day, chosen);
                        int index = 0;
                        for (LocalDate key : incoming.keySet()) {
                            if (key.equals(day)) break;
                            index++;
                        }
                        reviewImportAlignment(index);
                    });
                }).show(root, startIndex);
    }

    private void commitImport() {
        List<ProjectStore.Selection> photos = new ArrayList<>();
        incoming.forEach((date, photo) -> photos.add(new ProjectStore.Selection(photo, date)));
        host.runCancellable("Adding photos", "Saving aligned previews…", cancelled -> {
            host.store().save(photos, count -> host.progress("Saved " + count + " of " + photos.size() + " photos…"),
                    cancelled);
            return host.store().snapshot();
        }, updated -> {
            host.onImportCommitted(updated, photos.get(photos.size() - 1).day(), photos.size());
            clear();
        }, error -> {
            showImportSummary();
            if (!(error instanceof CancellationException)) host.showError(error);
        });
    }
}
