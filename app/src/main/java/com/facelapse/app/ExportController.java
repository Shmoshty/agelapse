package com.facelapse.app;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;

/** Handles date/sequence range selection, MP4 encoding, cancellation, and destination-copy retry. */
final class ExportController {
    record Spec(LocalDate from, LocalDate through, TimelinePresentation presentation) {}

    private final MainActivity host;
    private Spec pendingSpec;
    private File renderedRetryFile;

    ExportController(MainActivity host) {
        this.host = host;
    }

    Spec pendingSpec() {
        return pendingSpec;
    }

    void restorePendingSpec(Spec spec) {
        this.pendingSpec = spec;
    }

    void clearPending() {
        pendingSpec = null;
        clearRetryFile();
    }

    void clearRetryFile() {
        File stale = renderedRetryFile;
        renderedRetryFile = null;
        if (stale != null) host.session().releaseStage(stale);
    }

    void show(LinearLayout root) {
        List<ProjectStore.Frame> available = host.snapshot().frames();
        if (available.isEmpty()) return;
        UiKit.bar(host, root, "Export video", host::showTimeline, null, null, null);
        LinearLayout settings = UiKit.card(host);
        LocalDate[] dates = {
                available.stream().map(ProjectStore.Frame::day).min(LocalDate::compareTo).orElseThrow(),
                available.stream().map(ProjectStore.Frame::day).max(LocalDate::compareTo).orElseThrow()
        };
        boolean allUndated = available.stream().allMatch(f -> ProjectDay.isOrdered(f.day()));
        UiKit.paddedText(host, settings, allUndated ? "Frame range" : "Date range");

        TextView rangeSummary = UiKit.text(host, "", 14, UiKit.ACCENT);
        rangeSummary.setPadding(0, UiKit.dp(host, 8), 0, UiKit.dp(host, 4));
        TimelinePresentation presentation = host.presentation();

        Runnable updateSummary = () -> {
            int count = photosInRange(dates[0], dates[1]).size();
            if (count == 0) {
                rangeSummary.setText(host.getString(R.string.export_range_empty));
            } else {
                rangeSummary.setText(host.getResources().getQuantityString(R.plurals.export_summary,
                        count, count, count / (double) presentation.speed(), presentation.speed()));
            }
        };

        Button from = UiKit.button(host, host.getString(R.string.export_from, UiKit.dayLabel(dates[0])), false, () -> {});
        Button to = UiKit.button(host, host.getString(R.string.export_through, UiKit.dayLabel(dates[1])), false, () -> {});
        from.setOnClickListener(view -> host.pickDateOrSequence(dates[0], day -> {
            dates[0] = day;
            from.setText(host.getString(R.string.export_from, UiKit.dayLabel(day)));
            updateSummary.run();
        }));
        to.setOnClickListener(view -> host.pickDateOrSequence(dates[1], day -> {
            dates[1] = day;
            to.setText(host.getString(R.string.export_through, UiKit.dayLabel(day)));
            updateSummary.run();
        }));
        settings.addView(from, new LinearLayout.LayoutParams(-1, UiKit.dp(host, 48)));
        LinearLayout.LayoutParams toParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 48));
        toParams.topMargin = UiKit.dp(host, 6);
        settings.addView(to, toParams);
        settings.addView(rangeSummary);
        updateSummary.run();

        UiKit.paddedText(host, settings, "Timeline settings");
        UiKit.paddedText(host, settings, host.getString(R.string.export_settings_summary,
                presentation.framing().label,
                host.getString(R.string.timeline_zoom, presentation.zoom()),
                host.offsetLabel(true, presentation.crop().x()),
                host.offsetLabel(false, presentation.crop().y()),
                host.getResources().getQuantityString(R.plurals.timeline_speed,
                        presentation.speed(), presentation.speed())));

        ScrollView scroll = new ScrollView(host);
        scroll.addView(settings);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        UiKit.addButton(host, root, "Save MP4", true, () -> {
            if (photosInRange(dates[0], dates[1]).isEmpty()) {
                host.message(allUndated ? "Choose a frame range that contains photos."
                        : "Choose a date range that contains photos.");
                return;
            }
            clearRetryFile();
            pendingSpec = new Spec(dates[0], dates[1], presentation);
            host.launchVideoDestination("Facelapse-" + LocalDate.now() + ".mp4");
        }, 12);
    }

    List<ProjectStore.Frame> photosInRange(LocalDate from, LocalDate through) {
        List<ProjectStore.Frame> photos = new ArrayList<>();
        for (ProjectStore.Frame photo : host.snapshot().frames()) {
            if (!photo.day().isBefore(from) && !photo.day().isAfter(through)) photos.add(photo);
        }
        return photos;
    }

    void onDestinationChosen(Uri destination) {
        if (destination == null) {
            if (renderedRetryFile == null) pendingSpec = null;
            return;
        }
        if (renderedRetryFile != null && renderedRetryFile.isFile()) {
            copyRenderedToDestination(renderedRetryFile, destination);
            return;
        }
        if (pendingSpec == null) return;
        Spec spec = pendingSpec;
        pendingSpec = null;
        List<ProjectStore.Frame> photos = photosInRange(spec.from(), spec.through());
        host.runCancellable("Exporting video", "Preparing the video…", cancelled -> {
            File output = File.createTempFile("facelapse-", ".mp4", host.getCacheDir());
            host.session().registerStage(output);
            try {
                VideoExporter.export(host.store(), photos, spec.presentation(), output,
                        count -> host.progress("Rendered " + count + " of " + photos.size() + " photos…"),
                        cancelled);
            } catch (Exception error) {
                host.session().releaseStage(output);
                throw error;
            }
            try {
                host.progress("Saving MP4 to the chosen location…");
                copyToUri(output, destination);
                host.session().releaseStage(output);
                return destination;
            } catch (Exception copyError) {
                deletePartialDocument(destination);
                renderedRetryFile = output;
                throw new DestinationCopyException("Couldn’t save the video to that location. You can retry without re-rendering.", copyError);
            }
        }, this::onExportSuccess, error -> {
            if (error instanceof CancellationException) {
                host.showExport();
            } else if (error instanceof DestinationCopyException) {
                host.showExport();
                new AlertDialog.Builder(host)
                        .setTitle("Couldn’t save video")
                        .setMessage("The video finished rendering, but saving to the selected location failed. Choose another location to save it without re-encoding.")
                        .setNegativeButton("Discard", (d, w) -> clearRetryFile())
                        .setPositiveButton("Choose location", (d, w) ->
                                host.launchVideoDestination("Facelapse-" + LocalDate.now() + ".mp4"))
                        .show();
            } else {
                host.showExport();
                host.showError(error);
            }
        });
    }

    private void copyRenderedToDestination(File rendered, Uri destination) {
        host.runCancellable("Saving video", "Copying MP4 to the chosen location…", cancelled -> {
            try {
                copyToUri(rendered, destination);
                clearRetryFile();
                return destination;
            } catch (Exception copyError) {
                deletePartialDocument(destination);
                throw new DestinationCopyException("Couldn’t save the video to that location.", copyError);
            }
        }, this::onExportSuccess, error -> {
            host.showExport();
            if (error instanceof DestinationCopyException) {
                new AlertDialog.Builder(host)
                        .setTitle("Couldn’t save video")
                        .setMessage("Saving to that location failed. Choose another location or discard the rendered video.")
                        .setNegativeButton("Discard", (d, w) -> clearRetryFile())
                        .setPositiveButton("Choose location", (d, w) ->
                                host.launchVideoDestination("Facelapse-" + LocalDate.now() + ".mp4"))
                        .show();
            } else {
                host.showError(error);
            }
        });
    }

    private void copyToUri(File source, Uri destination) throws IOException {
        try (OutputStream stream = host.getContentResolver().openOutputStream(destination, "wt")) {
            if (stream == null) throw new IOException("Couldn’t open the selected location.");
            Files.copy(source.toPath(), stream);
            stream.flush();
        }
    }

    private void deletePartialDocument(Uri uri) {
        try {
            DocumentsContract.deleteDocument(host.getContentResolver(), uri);
        } catch (Exception ignored) {
            // Best-effort cleanup of partial SAF document.
        }
    }

    private void onExportSuccess(Uri uri) {
        host.setNotice("Video saved");
        host.showTimeline();
        new AlertDialog.Builder(host).setTitle("Video saved")
                .setNegativeButton("Done", null)
                .setPositiveButton("Open video", (dialog, which) -> {
                    Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        host.startActivity(view);
                    } catch (ActivityNotFoundException error) {
                        host.message("You can open your saved video from the Files app.");
                    }
                }).show();
    }

    private static final class DestinationCopyException extends IOException {
        DestinationCopyException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
