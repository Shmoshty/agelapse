package com.facelapse.app;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Handles date/sequence range selection, cancellable MP4 encoding & destination copy, and retry. */
final class ExportController {
    record Spec(LocalDate from, LocalDate through, TimelinePresentation presentation) {}

    private final MainActivity host;
    private final ProjectSession.ExportState state;

    ExportController(MainActivity host, ProjectSession.ExportState state) {
        this.host = host;
        this.state = state;
    }

    Spec pendingSpec() {
        return state.pendingSpec;
    }

    void restorePendingSpec(Spec spec) {
        state.pendingSpec = spec;
    }

    void clearPending() {
        state.pendingSpec = null;
        clearRetryFile();
    }

    void clearRetryFile() {
        File stale = state.renderedRetryFile;
        state.renderedRetryFile = null;
        if (stale != null) host.session().releaseStage(stale);
    }

    void show(LinearLayout root) {
        List<ProjectStore.Frame> available = host.snapshot().frames();
        if (available.isEmpty()) return;
        UiKit.bar(host, root, "Export video", host::showTimeline, null, null, null);
        if (state.renderedRetryFile != null && state.renderedRetryFile.isFile()) {
            LinearLayout retryCard = UiKit.card(host);
            retryCard.addView(UiKit.text(host, "Rendered video ready to save", 16, UiKit.ACCENT));
            UiKit.paddedText(host, retryCard,
                    "Your last rendered MP4 is still available. Choose a destination to save it without re-encoding.");
            LinearLayout retryActions = UiKit.line(host);
            UiKit.addAction(host, retryActions, "Choose location", () ->
                    host.launchVideoDestination("Facelapse-" + LocalDate.now() + ".mp4"));
            UiKit.addAction(host, retryActions, "Discard", () -> {
                clearRetryFile();
                host.showExport();
            });
            retryCard.addView(retryActions);
            LinearLayout.LayoutParams retryParams = new LinearLayout.LayoutParams(-1, -2);
            retryParams.bottomMargin = UiKit.dp(host, 10);
            root.addView(retryCard, retryParams);
        }
        LinearLayout settings = UiKit.card(host);
        LocalDate minDay = available.stream().map(ProjectStore.Frame::day).min(LocalDate::compareTo).orElseThrow();
        LocalDate maxDay = available.stream().map(ProjectStore.Frame::day).max(LocalDate::compareTo).orElseThrow();
        LocalDate initialFrom = state.selectedFrom != null && !state.selectedFrom.isBefore(minDay)
                && !state.selectedFrom.isAfter(maxDay) ? state.selectedFrom : minDay;
        LocalDate initialThrough = state.selectedThrough != null && !state.selectedThrough.isBefore(minDay)
                && !state.selectedThrough.isAfter(maxDay) ? state.selectedThrough : maxDay;
        LocalDate[] dates = {initialFrom, initialThrough};
        state.selectedFrom = dates[0];
        state.selectedThrough = dates[1];
        boolean hasDated = available.stream().anyMatch(f -> !ProjectDay.isOrdered(f.day()));
        boolean hasUndated = available.stream().anyMatch(f -> ProjectDay.isOrdered(f.day()));
        UiKit.paddedText(host, settings, !hasDated ? "Frame range"
                : hasUndated ? "Range (dated and undated)" : "Date range");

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
        from.setOnClickListener(view -> host.pickTimelineDay(dates[0], day -> {
            dates[0] = day;
            state.selectedFrom = day;
            from.setText(host.getString(R.string.export_from, UiKit.dayLabel(day)));
            updateSummary.run();
        }));
        to.setOnClickListener(view -> host.pickTimelineDay(dates[1], day -> {
            dates[1] = day;
            state.selectedThrough = day;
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
        LinearLayout.LayoutParams adjustParams = new LinearLayout.LayoutParams(-1, UiKit.dp(host, 46));
        adjustParams.topMargin = UiKit.dp(host, 8);
        settings.addView(UiKit.button(host, "Adjust framing & speed", false, host::openTimelineCustomize), adjustParams);

        ScrollView scroll = new ScrollView(host);
        scroll.addView(settings);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        UiKit.addButton(host, root, "Save MP4", true, () -> {
            if (photosInRange(dates[0], dates[1]).isEmpty()) {
                host.message(!hasDated ? "Choose a frame range that contains photos."
                        : "Choose a range that contains photos.");
                return;
            }
            clearRetryFile();
            state.pendingSpec = new Spec(dates[0], dates[1], presentation);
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
            if (state.renderedRetryFile == null) state.pendingSpec = null;
            return;
        }
        if (state.renderedRetryFile != null && state.renderedRetryFile.isFile()) {
            copyRenderedToDestination(state.renderedRetryFile, destination);
            return;
        }
        if (state.pendingSpec == null) return;
        Spec spec = state.pendingSpec;
        state.pendingSpec = null;
        List<ProjectStore.Frame> photos = photosInRange(spec.from(), spec.through());
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        ProjectStore targetStore = host.store();
        ProjectSession.ExportState exportState = state;
        host.runForegroundCancellable("Exporting video", "Preparing the video…", cancelled -> {
            long needed = VideoExporter.estimatedRequiredBytes(photos.size(), spec.presentation());
            long usable = ProjectBackup.usableSpace(appContext.getCacheDir());
            if (usable >= 0 && usable < needed) {
                throw new IOException("Not enough free storage to render this video (need at least "
                        + Math.max(1, needed / (1024 * 1024)) + " MB of free space).");
            }
            File output = File.createTempFile("facelapse-", ".mp4", appContext.getCacheDir());
            session.registerStage(output);
            try {
                VideoExporter.export(targetStore, photos, spec.presentation(), output,
                        count -> session.updateProgress("Rendered " + count + " of " + photos.size() + " photos…"),
                        cancelled);
            } catch (Exception error) {
                session.releaseStage(output);
                throw error;
            }
            try {
                session.updateProgress("Saving MP4 to the chosen location…");
                copyToUri(appContext, output, destination, cancelled);
                session.releaseStage(output);
                return destination;
            } catch (CancellationException cancelledCopy) {
                deletePartialDocument(appContext, destination);
                session.releaseStage(output);
                throw cancelledCopy;
            } catch (Exception copyError) {
                deletePartialDocument(appContext, destination);
                exportState.renderedRetryFile = output;
                throw new DestinationCopyException("Couldn’t save the video to that location. You can retry without re-rendering.", copyError);
            }
        }, (live, uri) -> live.exportController().onExportSuccess(uri),
                (live, error) -> live.exportController().onExportFailure(error, false));
    }

    private void copyRenderedToDestination(File rendered, Uri destination) {
        Context appContext = host.getApplicationContext();
        ProjectSession session = host.session();
        ProjectSession.ExportState exportState = state;
        host.runCancellable("Saving video", "Copying MP4 to the chosen location…", cancelled -> {
            try {
                copyToUri(appContext, rendered, destination, cancelled);
                File stale = exportState.renderedRetryFile;
                exportState.renderedRetryFile = null;
                if (stale != null) session.releaseStage(stale);
                return destination;
            } catch (CancellationException cancelledCopy) {
                deletePartialDocument(appContext, destination);
                throw cancelledCopy;
            } catch (Exception copyError) {
                deletePartialDocument(appContext, destination);
                throw new DestinationCopyException("Couldn’t save the video to that location.", copyError);
            }
        }, (live, uri) -> live.exportController().onExportSuccess(uri),
                (live, error) -> live.exportController().onExportFailure(error, true));
    }

    private static void copyToUri(Context appContext, File source, Uri destination, BooleanSupplier cancelled)
            throws IOException {
        try (InputStream in = Files.newInputStream(source.toPath());
             OutputStream stream = appContext.getContentResolver().openOutputStream(destination, "wt")) {
            if (stream == null) throw new IOException("Couldn’t open the selected location.");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Video save cancelled.");
                stream.write(buffer, 0, read);
            }
            stream.flush();
        }
    }

    private static void deletePartialDocument(Context appContext, Uri uri) {
        try {
            DocumentsContract.deleteDocument(appContext.getContentResolver(), uri);
        } catch (Exception ignored) {
            // Best-effort cleanup of partial SAF document.
        }
    }

    private void onExportFailure(Exception error, boolean retryCopy) {
        host.showExport();
        if (error instanceof CancellationException) {
            return;
        }
        if (error instanceof DestinationCopyException) {
            String message = retryCopy
                    ? "Saving to that location failed. Choose another location or discard the rendered video."
                    : "The video finished rendering, but saving to the selected location failed. Choose another location to save it without re-encoding.";
            new AlertDialog.Builder(host)
                    .setTitle("Couldn’t save video")
                    .setMessage(message)
                    .setNegativeButton("Discard", (d, w) -> clearRetryFile())
                    .setPositiveButton("Choose location", (d, w) ->
                            host.launchVideoDestination("Facelapse-" + LocalDate.now() + ".mp4"))
                    .show();
        } else {
            host.showError(error);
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
