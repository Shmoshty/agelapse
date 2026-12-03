package com.facelapse.app;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Lossless local ZIP backup and restore for a Facelapse project.
 * Preserves all original photos, project dates, playback order, saved face poses,
 * baseplate reference, day-start setting, and timeline framing/speed settings.
 */
final class ProjectBackup {
    static final String MANIFEST_ENTRY = "facelapse-backup.json";
    private static final int FORMAT_VERSION = 1;
    private static final long MAX_MANIFEST_BYTES = 16L * 1024 * 1024;

    record RestoreResult(ProjectStore.Snapshot snapshot, TimelinePresentation presentation) {}

    static void exportBackup(ProjectStore store, TimelinePresentation presentation, OutputStream output,
                             Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        ProjectStore.Snapshot snapshot = store.snapshot();
        Map<String, ProjectStore.Frame> uniqueFiles = new LinkedHashMap<>();
        for (ProjectStore.Frame frame : snapshot.frames()) {
            uniqueFiles.put(frame.id(), frame);
        }
        ProjectStore.Frame reference = snapshot.reference();
        if (reference != null) uniqueFiles.putIfAbsent(reference.id(), reference);

        Map<String, String> archivePaths = new HashMap<>();
        int index = 0;
        for (ProjectStore.Frame frame : uniqueFiles.values()) {
            index++;
            File original = store.original(frame);
            String extension = sniffExtension(original);
            String prefix = reference != null && reference.id().equals(frame.id())
                    && snapshot.frames().stream().noneMatch(item -> item.id().equals(frame.id()))
                    ? "baseplate"
                    : ProjectDay.isOrdered(frame.day())
                    ? String.format(Locale.ROOT, "undated-%06d", ProjectDay.position(frame.day()))
                    : frame.day().toString();
            String shortId = frame.id().length() > 8 ? frame.id().substring(0, 8) : frame.id();
            archivePaths.put(frame.id(), "photos/" + prefix + "-" + shortId + "-" + index + "." + extension);
        }

        JSONObject manifest = new JSONObject();
        manifest.put("version", FORMAT_VERSION);
        manifest.put("framed", snapshot.framed());
        manifest.put("dayStart", snapshot.dayStart());

        JSONArray framesJson = new JSONArray();
        for (ProjectStore.Frame frame : snapshot.frames()) {
            JSONObject entry = ProjectStore.writeFrame(frame);
            entry.put("file", archivePaths.get(frame.id()));
            framesJson.put(entry);
        }
        manifest.put("frames", framesJson);

        if (snapshot.customOrder()) {
            JSONArray orderJson = new JSONArray();
            for (ProjectStore.Frame frame : snapshot.frames()) orderJson.put(frame.id());
            manifest.put("customOrder", orderJson);
        }
        if (reference != null) {
            JSONObject refJson = ProjectStore.writeFrame(reference);
            refJson.put("file", archivePaths.get(reference.id()));
            manifest.put("reference", refJson);
        }
        if (presentation != null) {
            JSONObject presJson = new JSONObject()
                    .put("framing", presentation.framing().name())
                    .put("speed", presentation.speed())
                    .put("crop", presentation.crop().toJson());
            manifest.put("presentation", presJson);
        }

        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
            zip.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
            zip.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();

            byte[] buffer = new byte[64 * 1024];
            int exported = 0;
            for (ProjectStore.Frame frame : uniqueFiles.values()) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
                File original = store.original(frame);
                if (!original.isFile()) {
                    throw new IOException("Original photo missing for " + frame.day());
                }
                zip.putNextEntry(new ZipEntry(archivePaths.get(frame.id())));
                try (InputStream input = Files.newInputStream(original.toPath())) {
                    int read;
                    while ((read = input.read(buffer)) != -1) {
                        if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
                        zip.write(buffer, 0, read);
                    }
                }
                zip.closeEntry();
                progress.accept(++exported);
            }
        }
    }

    static RestoreResult restoreBackup(InputStream input, File stageDir, ProjectStore store,
                                       Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        if (!stageDir.isDirectory() && !stageDir.mkdirs()) {
            throw new IOException("Couldn't create temporary restore folder.");
        }
        JSONObject manifest = null;
        Map<String, File> extracted = new HashMap<>();
        int entries = 0;
        long totalBytes = 0;
        byte[] buffer = new byte[64 * 1024];

        try (ZipInputStream zip = new ZipInputStream(input)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                if (++entries > ProjectStore.MAX_IMPORT_ENTRIES + 16) {
                    throw new IOException("Backup archive has too many entries.");
                }
                String name = entry.getName();
                if (entry.isDirectory() || name.contains("..") || name.startsWith("/")) {
                    zip.closeEntry();
                    continue;
                }
                if (MANIFEST_ENTRY.equals(name)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    int read;
                    long manifestSize = 0;
                    while ((read = zip.read(buffer)) != -1) {
                        manifestSize += read;
                        if (manifestSize > MAX_MANIFEST_BYTES) {
                            throw new IOException("Backup metadata is too large.");
                        }
                        bytes.write(buffer, 0, read);
                    }
                    manifest = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                } else if (name.startsWith("photos/")) {
                    File staged = File.createTempFile("restore-", ".image", stageDir);
                    long fileBytes = 0;
                    try (FileOutputStream out = new FileOutputStream(staged)) {
                        int read;
                        while ((read = zip.read(buffer)) != -1) {
                            if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                            fileBytes += read;
                            totalBytes += read;
                            if (fileBytes > ProjectStore.MAX_IMAGE_BYTES
                                    || totalBytes > ProjectStore.MAX_IMPORT_TOTAL_BYTES) {
                                throw new IOException("Backup archive exceeds the 1 GB restore limit.");
                            }
                            out.write(buffer, 0, read);
                        }
                    }
                    extracted.put(name, staged);
                }
                zip.closeEntry();
            }
        }

        if (manifest == null) {
            throw new IOException("This ZIP file is not a Facelapse project backup.");
        }
        int version = manifest.optInt("version", 0);
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported backup format version: " + version);
        }

        JSONArray framesArray = manifest.getJSONArray("frames");
        List<ProjectStore.Frame> restoredFrames = new ArrayList<>(framesArray.length());
        Map<String, File> sourceById = new HashMap<>();
        for (int i = 0; i < framesArray.length(); i++) {
            JSONObject item = framesArray.getJSONObject(i);
            ProjectStore.Frame frame = ProjectStore.readFrame(item);
            String path = item.getString("file");
            File file = extracted.get(path);
            if (file == null) throw new IOException("Backup is missing photo " + path);
            if (!frame.digest().equals(ProjectStore.sha256(file))) {
                throw new IOException("Backup photo integrity check failed for " + frame.day());
            }
            restoredFrames.add(frame);
            sourceById.put(frame.id(), file);
        }

        ProjectStore.Frame restoredRef = null;
        JSONObject refJson = manifest.optJSONObject("reference");
        if (refJson != null) {
            restoredRef = ProjectStore.readFrame(refJson);
            String path = refJson.getString("file");
            File file = extracted.get(path);
            if (file == null) throw new IOException("Backup is missing baseplate photo " + path);
            if (!restoredRef.digest().equals(ProjectStore.sha256(file))) {
                throw new IOException("Backup baseplate integrity check failed.");
            }
            sourceById.putIfAbsent(restoredRef.id(), file);
        }

        List<String> order = new ArrayList<>();
        JSONArray orderArray = manifest.optJSONArray("customOrder");
        if (orderArray != null) {
            for (int i = 0; i < orderArray.length(); i++) order.add(orderArray.getString(i));
        }

        boolean restoredFramed = manifest.optBoolean("framed", false);
        int restoredDayStart = manifest.optInt("dayStart", ProjectDay.DEFAULT_START);

        TimelinePresentation restoredPresentation = null;
        JSONObject presJson = manifest.optJSONObject("presentation");
        if (presJson != null) {
            restoredPresentation = new TimelinePresentation(
                    TimelinePresentation.readFraming(presJson.optString("framing", null)),
                    presJson.optInt("speed", TimelinePresentation.DEFAULT.speed()),
                    TimelineFraming.fromJson(presJson.optJSONObject("crop")));
        }

        store.replaceAll(restoredFrames, sourceById, restoredRef, restoredFramed, restoredDayStart,
                order, progress, cancelled);
        return new RestoreResult(store.snapshot(), restoredPresentation);
    }

    static String sniffExtension(File file) {
        byte[] header = new byte[12];
        try (InputStream in = Files.newInputStream(file.toPath())) {
            int read = in.read(header);
            if (read >= 3 && (header[0] & 0xff) == 0xFF && (header[1] & 0xff) == 0xD8 && (header[2] & 0xff) == 0xFF) {
                return "jpg";
            }
            if (read >= 4 && (header[0] & 0xff) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G') {
                return "png";
            }
            if (read >= 12 && header[0] == 'R' && header[1] == 'I' && header[2] == 'F' && header[3] == 'F'
                    && header[8] == 'W' && header[9] == 'E' && header[10] == 'B' && header[11] == 'P') {
                return "webp";
            }
            if (read >= 12 && header[4] == 'f' && header[5] == 't' && header[6] == 'y' && header[7] == 'p') {
                return "heic";
            }
        } catch (IOException ignored) {
            // Default to jpg below.
        }
        return "jpg";
    }

    private ProjectBackup() {}
}
