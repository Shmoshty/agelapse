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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Lossless local ZIP backup and restore for a Facelapse project.
 * Supports multi-year archives without an artificial 1 GiB cap by checking usable disk space,
 * validates every manifest ID/date/reference/digest before committing, and remaps restored
 * files to fresh local UUIDs using same-volume moves to avoid disk amplification or ID collisions.
 */
final class ProjectBackup {
    static final String MANIFEST_ENTRY = "facelapse-backup.json";
    private static final int FORMAT_VERSION = 1;
    private static final long MAX_MANIFEST_BYTES = 32L * 1024 * 1024;
    private static final long MAX_BACKUP_PHOTO_BYTES = 256L * 1024 * 1024;
    private static final int MAX_BACKUP_ENTRIES = 50_000;
    private static final long MIN_FREE_DISK_BYTES = 128L * 1024 * 1024;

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
            File original = snapshot.originalFile(frame);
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

        List<File> recoveredFiles = new ArrayList<>();
        List<String> recoveredArchivePaths = new ArrayList<>();
        List<File> quarantined = snapshot.quarantinedOriginals();
        if (!quarantined.isEmpty()) {
            JSONArray recoveredJson = new JSONArray();
            int recIndex = 0;
            for (File file : quarantined) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
                if (!file.isFile()) continue;
                recIndex++;
                String ext = sniffExtension(file);
                String safeName = file.getName().replaceAll("[^A-Za-z0-9._-]", "_");
                if (safeName.isEmpty() || safeName.startsWith(".")) safeName = "original-" + recIndex;
                String archivePath = "recovered/" + recIndex + "-" + safeName
                        + (safeName.toLowerCase(Locale.ROOT).endsWith("." + ext) ? "" : "." + ext);
                recoveredJson.put(new JSONObject()
                        .put("name", safeName)
                        .put("file", archivePath)
                        .put("digest", ProjectStore.sha256(file)));
                recoveredFiles.add(file);
                recoveredArchivePaths.add(archivePath);
            }
            if (recoveredJson.length() > 0) {
                manifest.put("recoveredOriginals", recoveredJson);
            }
        }

        try (ZipOutputStream zip = new ZipOutputStream(output)) {
            if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
            zip.setLevel(Deflater.DEFAULT_COMPRESSION);
            zip.putNextEntry(new ZipEntry(MANIFEST_ENTRY));
            zip.write(manifest.toString(2).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();

            // Photos are already compressed (JPEG/HEIC/PNG/WebP); skip re-deflating to speed up large backups.
            zip.setLevel(Deflater.NO_COMPRESSION);
            byte[] buffer = new byte[64 * 1024];
            int exported = 0;
            for (ProjectStore.Frame frame : uniqueFiles.values()) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
                File original = snapshot.originalFile(frame);
                if (!original.isFile()) {
                    throw new IOException("Original photo missing for " + frame.day());
                }
                if (original.length() > MAX_BACKUP_PHOTO_BYTES) {
                    throw new IOException("Original photo for " + frame.day() + " exceeds the 256 MB backup photo limit.");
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
            for (int i = 0; i < recoveredFiles.size(); i++) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Backup cancelled.");
                File recovered = recoveredFiles.get(i);
                if (recovered.length() > MAX_BACKUP_PHOTO_BYTES) {
                    throw new IOException("Recovered photo " + recovered.getName() + " exceeds the 256 MB backup photo limit.");
                }
                zip.putNextEntry(new ZipEntry(recoveredArchivePaths.get(i)));
                try (InputStream input = Files.newInputStream(recovered.toPath())) {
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
        return restoreBackup(input, stageDir, store, MIN_FREE_DISK_BYTES,
                () -> usableSpace(stageDir), progress, cancelled);
    }

    static RestoreResult restoreBackup(InputStream input, File stageDir, ProjectStore store,
                                       long minFreeDiskBytes, Consumer<Integer> progress,
                                       BooleanSupplier cancelled) throws Exception {
        return restoreBackup(input, stageDir, store, minFreeDiskBytes,
                () -> usableSpace(stageDir), progress, cancelled);
    }

    static RestoreResult restoreBackup(InputStream input, File stageDir, ProjectStore store,
                                       long minFreeDiskBytes, java.util.function.LongSupplier availableBytes,
                                       Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        return restoreBackup(input, stageDir, store, minFreeDiskBytes, availableBytes,
                status -> {}, progress, cancelled);
    }

    static RestoreResult restoreBackup(InputStream input, File stageDir, ProjectStore store,
                                       long minFreeDiskBytes, java.util.function.LongSupplier availableBytes,
                                       Consumer<String> statusProgress,
                                       Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        if (!stageDir.isDirectory() && !stageDir.mkdirs()) {
            throw new IOException("Couldn't create temporary restore folder.");
        }
        JSONObject manifest = null;
        Map<String, File> extracted = new HashMap<>();
        int entries = 0;
        long bytesSinceSpaceCheck = 0;
        byte[] buffer = new byte[64 * 1024];

        try (ZipInputStream zip = new ZipInputStream(
                new ProjectStore.BoundedCancellableInputStream(input, Long.MAX_VALUE, cancelled))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                if (++entries > MAX_BACKUP_ENTRIES) {
                    throw new IOException("Backup archive has too many entries.");
                }
                String name = entry.getName();
                if (entry.isDirectory() || name.contains("..") || name.startsWith("/") || name.contains("\\")) {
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
                } else if (name.startsWith("photos/") || name.startsWith("recovered/")) {
                    if (extracted.containsKey(name)) {
                        throw new IOException("Backup archive contains duplicate photo entry: " + name);
                    }
                    File staged = File.createTempFile("restore-", ".image", stageDir);
                    long fileBytes = 0;
                    try (FileOutputStream out = new FileOutputStream(staged)) {
                        int read;
                        while ((read = zip.read(buffer)) != -1) {
                            if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                            fileBytes += read;
                            bytesSinceSpaceCheck += read;
                            if (fileBytes > MAX_BACKUP_PHOTO_BYTES) {
                                throw new IOException("A photo in the backup exceeds the 256 MB photo limit.");
                            }
                            if (bytesSinceSpaceCheck >= 8L * 1024 * 1024) {
                                bytesSinceSpaceCheck = 0;
                                ensureDiskHeadroom(availableBytes, minFreeDiskBytes);
                            }
                            out.write(buffer, 0, read);
                        }
                    }
                    extracted.put(name, staged);
                    statusProgress.accept("Extracted " + extracted.size()
                            + (extracted.size() == 1 ? " photo…" : " photos…"));
                }
                zip.closeEntry();
            }
        }

        ensureDiskHeadroom(availableBytes, minFreeDiskBytes);

        if (manifest == null) {
            throw new IOException("This ZIP file is not a Facelapse project backup.");
        }
        int version = manifest.optInt("version", 0);
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported backup format version: " + version);
        }

        // Validate every frame ID, day uniqueness, digest, and remap to fresh local UUIDs.
        JSONArray framesArray = manifest.getJSONArray("frames");
        int totalFrames = framesArray.length();
        statusProgress.accept("Verifying " + totalFrames + (totalFrames == 1 ? " photo…" : " photos…"));
        List<ProjectStore.Frame> restoredFrames = new ArrayList<>(totalFrames);
        Map<String, String> idRemap = new HashMap<>();
        Map<String, ProjectStore.Frame> remappedByOldId = new HashMap<>();
        Map<String, File> sourceByNewId = new HashMap<>();
        Set<LocalDate> seenDays = new HashSet<>();

        for (int i = 0; i < framesArray.length(); i++) {
            if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
            JSONObject item = framesArray.getJSONObject(i);
            ProjectStore.Frame parsed = ProjectStore.readFrame(item);
            if (!seenDays.add(parsed.day())) {
                throw new IOException("Backup contains duplicate entries for " + parsed.day());
            }
            if (idRemap.containsKey(parsed.id())) {
                throw new IOException("Backup contains duplicate photo identifier.");
            }
            String path = item.getString("file");
            File file = extracted.get(path);
            if (file == null) throw new IOException("Backup is missing photo " + path);
            if (!parsed.digest().equals(ProjectStore.sha256(file))) {
                throw new IOException("Backup photo integrity check failed for " + parsed.day());
            }
            String freshId = UUID.randomUUID().toString();
            ProjectStore.Frame remapped = new ProjectStore.Frame(parsed.day(), freshId, parsed.digest(), parsed.pose());
            idRemap.put(parsed.id(), freshId);
            remappedByOldId.put(parsed.id(), remapped);
            restoredFrames.add(remapped);
            sourceByNewId.put(freshId, file);
        }

        ProjectStore.Frame restoredRef = null;
        JSONObject refJson = manifest.optJSONObject("reference");
        if (refJson != null) {
            ProjectStore.Frame parsedRef = ProjectStore.readFrame(refJson);
            String path = refJson.getString("file");
            File file = extracted.get(path);
            if (file == null) throw new IOException("Backup is missing baseplate photo " + path);
            if (!parsedRef.digest().equals(ProjectStore.sha256(file))) {
                throw new IOException("Backup baseplate integrity check failed.");
            }
            ProjectStore.Frame existingFrame = remappedByOldId.get(parsedRef.id());
            if (existingFrame != null) {
                if (!existingFrame.digest().equals(parsedRef.digest())) {
                    throw new IOException("Backup baseplate metadata does not match its timeline photo.");
                }
                restoredRef = existingFrame;
            } else {
                String freshRefId = UUID.randomUUID().toString();
                restoredRef = new ProjectStore.Frame(parsedRef.day(), freshRefId, parsedRef.digest(), parsedRef.pose());
                sourceByNewId.put(freshRefId, file);
            }
        }

        List<String> order = new ArrayList<>();
        JSONArray orderArray = manifest.optJSONArray("customOrder");
        if (orderArray != null && orderArray.length() > 0) {
            Set<String> seenOrder = new HashSet<>();
            for (int i = 0; i < orderArray.length(); i++) {
                String oldId = ProjectStore.validateFrameId(orderArray.getString(i));
                String freshId = idRemap.get(oldId);
                if (freshId == null || !seenOrder.add(freshId)) {
                    throw new IOException("Backup playback order contains invalid or duplicate photo IDs.");
                }
                order.add(freshId);
            }
            if (order.size() != restoredFrames.size()) {
                throw new IOException("Backup playback order does not match the restored photo count.");
            }
        }

        boolean restoredFramed = manifest.optBoolean("framed", false)
                && restoredRef != null && restoredRef.pose() != null;
        int restoredDayStart = manifest.optInt("dayStart", ProjectDay.DEFAULT_START);

        TimelinePresentation restoredPresentation = null;
        JSONObject presJson = manifest.optJSONObject("presentation");
        if (presJson != null) {
            restoredPresentation = new TimelinePresentation(
                    TimelinePresentation.readFraming(presJson.optString("framing", null)),
                    presJson.optInt("speed", TimelinePresentation.DEFAULT.speed()),
                    TimelineFraming.fromJson(presJson.optJSONObject("crop")));
        }

        List<File> restoredRecoveredFiles = new ArrayList<>();
        JSONArray recoveredArray = manifest.optJSONArray("recoveredOriginals");
        if (recoveredArray != null) {
            for (int i = 0; i < recoveredArray.length(); i++) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                JSONObject item = recoveredArray.getJSONObject(i);
                String path = item.getString("file");
                String expectedDigest = item.getString("digest");
                File file = extracted.get(path);
                if (file == null) throw new IOException("Backup is missing recovered photo " + path);
                if (!expectedDigest.equals(ProjectStore.sha256(file))) {
                    throw new IOException("Recovered photo integrity check failed for " + path);
                }
                restoredRecoveredFiles.add(file);
            }
        }

        store.replaceAll(restoredFrames, sourceByNewId, restoredRef, restoredFramed, restoredDayStart,
                order, restoredRecoveredFiles, count -> {
                    statusProgress.accept("Restored " + count + " of " + totalFrames + " photos…");
                    progress.accept(count);
                }, cancelled);
        return new RestoreResult(store.snapshot(), restoredPresentation);
    }

    @android.annotation.SuppressLint("UsableSpace")
    static long usableSpace(File directory) {
        return directory.getUsableSpace();
    }

    private static void ensureDiskHeadroom(java.util.function.LongSupplier availableBytes,
                                           long minFreeBytes) throws IOException {
        if (minFreeBytes <= 0) return;
        long usable = availableBytes.getAsLong();
        if (usable >= 0 && usable < minFreeBytes) {
            throw new IOException("Not enough free storage to restore this backup (need at least "
                    + (minFreeBytes / (1024 * 1024)) + " MB of free space).");
        }
    }

    static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    static String sniffExtension(File file) {
        String sniffed = sniffExtensionOrNull(file);
        return sniffed != null ? sniffed : "jpg";
    }

    static String sniffExtensionOrNull(File file) {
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
                if (header[8] == 'a' && header[9] == 'v' && header[10] == 'i'
                        && (header[11] == 'f' || header[11] == 's')) {
                    return "avif";
                }
                return "heic";
            }
            if (read >= 2 && header[0] == 'B' && header[1] == 'M') {
                return "bmp";
            }
        } catch (IOException ignored) {
            return null;
        }
        return null;
    }

    private ProjectBackup() {}
}
