package com.facelapse.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.AtomicFile;

import androidx.exifinterface.media.ExifInterface;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class ProjectStore {
    private static final Pattern DATE = Pattern.compile("(?<![0-9])(19[0-9]{2}|20[0-9]{2})[-_:]?([0-9]{2})[-_:]?([0-9]{2})(?![0-9])");
    private static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;
    private static final Pattern IMAGE = Pattern.compile("(?i).+\\.(jpg|jpeg|png|heic|heif|webp|avif|bmp)$");

    record Frame(LocalDate day, String id, String digest, PhotoEngine.Pose pose) {}
    record Candidate(File file, String name, LocalDate day, String digest, PhotoEngine.Pose pose,
                     boolean dateOnly, boolean shifted) {
        Candidate withPose(PhotoEngine.Pose selected) {
            return new Candidate(file, name, day, digest, selected, dateOnly, shifted);
        }
    }
    record Selection(Candidate photo, LocalDate day) {}
    record Scan(List<Candidate> ready, int unreadable) {}
    record Snapshot(List<Frame> frames, Frame reference, boolean customOrder, boolean framed,
                    int dayStart) {}
    record Layout(List<Frame> frames, boolean customOrder) {}
    private record CaptureDate(LocalDate day, boolean dateOnly, boolean shifted) {}
    private static final Pattern ORDERED = Pattern.compile("^undated-([0-9]{1,6})(?:[._-].*)$");
    private static final Pattern ARCHIVE_TIME = Pattern.compile("^capture-([0-9]{8}T[0-9]{6})(?:[._-].*)$");
    private static final DateTimeFormatter ARCHIVE_FORMAT = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss");
    private static final DateTimeFormatter EXIF_FORMAT = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss");

    final File drafts;
    private final File originals;
    private final File previews;
    private final AtomicFile index;
    private final TreeMap<LocalDate, Frame> frames = new TreeMap<>();
    private Frame reference;
    private boolean framed;
    private TimelineFraming timelineFraming = TimelineFraming.DEFAULT;
    private int dayStart = ProjectDay.DEFAULT_START;
    private List<String> customOrder = List.of();
    private Layout undo;

    ProjectStore(File files) throws Exception {
        originals = directory(files, "originals");
        previews = directory(files, "previews");
        drafts = directory(files, "drafts");
        index = new AtomicFile(new File(files, "timeline.json"));

        if (index.getBaseFile().exists() || new File(index.getBaseFile() + ".bak").exists()) {
            JSONObject json = new JSONObject(new String(index.readFully(), StandardCharsets.UTF_8));
            JSONArray days = json.getJSONArray("frames");
            for (int i = 0; i < days.length(); i++) {
                Frame frame = readFrame(days.getJSONObject(i));
                frames.put(frame.day(), frame);
            }
            JSONObject savedReference = json.optJSONObject("reference");
            if (savedReference != null) reference = readFrame(savedReference);
            framed = json.optBoolean("framed", false);
            timelineFraming = TimelineFraming.fromJson(json.optJSONObject("timelineFraming"));
            dayStart = Math.max(0, Math.min(1439, json.optInt("dayStart", ProjectDay.DEFAULT_START)));
            JSONArray order = json.optJSONArray("customOrder");
            if (order != null) {
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < order.length(); i++) ids.add(order.getString(i));
                customOrder = List.copyOf(ids);
            }
        }
        removeUnusedFiles();
    }

    private static File directory(File parent, String name) throws IOException {
        File dir = new File(parent, name);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't create " + name);
        return dir;
    }

    Snapshot snapshot() {
        if (customOrder.isEmpty()) return new Snapshot(List.copyOf(frames.values()), reference, false, framed, dayStart);
        Map<String, Frame> remaining = new LinkedHashMap<>();
        for (Frame frame : frames.values()) remaining.put(frame.id(), frame);
        List<Frame> ordered = new ArrayList<>();
        for (String id : customOrder) {
            Frame frame = remaining.remove(id);
            if (frame != null) ordered.add(frame);
        }
        ordered.addAll(remaining.values());
        return new Snapshot(List.copyOf(ordered), reference, true, framed, dayStart);
    }

    File original(Frame frame) {
        return new File(originals, frame.id());
    }

    File preview(Frame frame) {
        return preview(frame, framed ? reference : null);
    }

    PhotoEngine.Pose alignment() {
        return framed && reference != null ? reference.pose() : null;
    }

    TimelineFraming timelineFraming() {
        return timelineFraming;
    }

    File timelinePreview(Frame frame) {
        return preview(frame, framed ? reference : null, timelineFraming);
    }

    private File preview(Frame frame, Frame baseplate) {
        return preview(frame, baseplate, TimelineFraming.DEFAULT);
    }

    private File preview(Frame frame, Frame baseplate, TimelineFraming view) {
        String suffix = baseplate == null ? "" : "-" + baseplate.id();
        if (!view.equals(TimelineFraming.DEFAULT)) {
            suffix += "_crop_" + view.zoom() + "_" + view.x() + "_" + view.y();
        }
        return new File(previews, frame.id() + suffix + ".jpg");
    }

    void setTimelineFraming(TimelineFraming view, Consumer<Integer> progress) throws Exception {
        if (view.equals(timelineFraming)) return;
        try {
            if (!view.equals(TimelineFraming.DEFAULT)) {
                int count = 0;
                for (Frame frame : frames.values()) {
                    savePreview(frame, framed ? reference : null, view);
                    progress.accept(++count);
                }
            }
            writeIndex(frames, reference, framed, dayStart, customOrder, view);
            timelineFraming = view;
        } finally {
            removeUnusedFiles();
        }
    }

    File newDraft() {
        return new File(drafts, UUID.randomUUID() + ".jpg");
    }

    void setDayStart(int minutes) throws Exception {
        writeIndex(frames, reference, framed, minutes, customOrder);
        dayStart = minutes;
    }

    void moveToDate(Frame moving, LocalDate day) throws Exception {
        if (moving.day().equals(day)) return;
        TreeMap<LocalDate, Frame> next = new TreeMap<>(frames);
        Frame other = next.remove(day);
        next.remove(moving.day());
        next.put(day, onDate(moving, day));
        if (other != null) next.put(moving.day(), onDate(other, moving.day()));
        saveLayout(next, customOrder);
    }

    private static Frame onDate(Frame frame, LocalDate day) {
        return new Frame(day, frame.id(), frame.digest(), frame.pose());
    }

    void saveOrder(List<String> ids) throws Exception {
        if (!ids.isEmpty()) {
            LinkedHashSet<String> expected = new LinkedHashSet<>();
            for (Frame frame : frames.values()) expected.add(frame.id());
            if (ids.size() != expected.size() || !expected.equals(new LinkedHashSet<>(ids))) {
                throw new IOException("The timeline changed. Open the editor again.");
            }
        }
        List<String> calendarOrder = new ArrayList<>();
        for (Frame frame : frames.values()) calendarOrder.add(frame.id());
        List<String> order = ids.equals(calendarOrder) ? List.of() : ids;
        if (!order.equals(customOrder)) saveLayout(new TreeMap<>(frames), order);
    }

    private void saveLayout(TreeMap<LocalDate, Frame> updated, List<String> order) throws Exception {
        Layout previous = new Layout(snapshot().frames(), !customOrder.isEmpty());
        writeIndex(updated, reference, framed, dayStart, order);
        frames.clear();
        frames.putAll(updated);
        customOrder = List.copyOf(order);
        undo = previous;
    }

    boolean canUndo() {
        return undo != null;
    }

    void undoLayout() throws Exception {
        if (undo == null) return;
        Layout previous = undo;
        TreeMap<LocalDate, Frame> updated = new TreeMap<>();
        for (Frame frame : previous.frames()) updated.put(frame.day(), frame);
        List<String> order = previous.customOrder()
                ? previous.frames().stream().map(Frame::id).collect(java.util.stream.Collectors.toList()) : List.of();
        writeIndex(updated, reference, framed, dayStart, order);
        frames.clear();
        frames.putAll(updated);
        customOrder = order;
        undo = null;
    }

    void setReference(Frame frame, Consumer<Integer> progress) throws Exception {
        if (frame.pose() == null) throw new IOException("Choose a photo with one clearly visible face.");
        try {
            int count = 0;
            for (Frame existing : frames.values()) {
                saveTimelinePreviews(existing, frame);
                progress.accept(++count);
            }
            savePreview(frame, frame, TimelineFraming.DEFAULT);
            writeIndex(frames, frame, true, dayStart, customOrder);
            reference = frame;
            framed = true;
        } finally {
            removeUnusedFiles();
        }
    }

    void setReference(Candidate photo, Consumer<Integer> progress) throws Exception {
        Frame frame = new Frame(LocalDate.now(), UUID.randomUUID().toString(), photo.digest(), photo.pose());
        try {
            Files.copy(photo.file().toPath(), original(frame).toPath());
            setReference(frame, progress);
        } finally {
            removeUnusedFiles();
        }
    }

    private void saveTimelinePreviews(Frame frame, Frame baseplate) throws IOException {
        savePreview(frame, baseplate, TimelineFraming.DEFAULT);
        if (!timelineFraming.equals(TimelineFraming.DEFAULT)) savePreview(frame, baseplate, timelineFraming);
    }

    private void savePreview(Frame frame, Frame baseplate, TimelineFraming view) throws IOException {
        File output = preview(frame, baseplate, view);
        if (output.isFile()) return;
        Bitmap bitmap = PhotoEngine.render(original(frame), frame.pose(),
                baseplate == null ? null : baseplate.pose(), PhotoEngine.PREVIEW_WIDTH,
                PhotoEngine.PREVIEW_HEIGHT, 2000, view);
        AtomicFile preview = new AtomicFile(output);
        FileOutputStream stream = null;
        try {
            stream = preview.startWrite();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 91, stream)) {
                throw new IOException("Couldn't save the aligned photo.");
            }
            preview.finishWrite(stream);
        } catch (IOException | RuntimeException error) {
            if (stream != null) preview.failWrite(stream);
            throw error;
        } finally {
            bitmap.recycle();
        }
    }

    void selectFace(Frame frame, PhotoEngine.Pose pose) throws Exception {
        if (!frame.equals(frames.get(frame.day()))) throw new IOException("This photo has changed.");
        Candidate photo = new Candidate(original(frame), "", frame.day(), frame.digest(), pose, false, false);
        save(List.of(new Selection(photo, frame.day())), count -> {});
    }

    void save(Collection<Selection> selections, Consumer<Integer> progress) throws Exception {
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        List<String> order = new ArrayList<>(customOrder);
        Frame newReference = reference;
        int count = 0;
        try {
            for (Selection selection : selections) {
                Candidate photo = selection.photo();
                Frame previous = updated.get(selection.day());
                if (previous == null || !previous.digest().equals(photo.digest())
                        || !java.util.Objects.equals(previous.pose(), photo.pose())) {
                    Frame frame = new Frame(selection.day(), UUID.randomUUID().toString(),
                            photo.digest(), photo.pose());
                    Files.copy(photo.file().toPath(), original(frame).toPath());
                    saveTimelinePreviews(frame, framed ? reference : null);
                    updated.put(frame.day(), frame);
                    if (!customOrder.isEmpty()) {
                        int slot = previous == null ? -1 : order.indexOf(previous.id());
                        if (slot < 0) order.add(frame.id());
                        else order.set(slot, frame.id());
                    }
                    if (newReference == null && frame.pose() != null
                            && PhotoEngine.score(null, frame.pose(), null).cue() == null) newReference = frame;
                }
                progress.accept(++count);
            }
            if (newReference == null) {
                newReference = updated.values().stream().filter(frame -> frame.pose() != null)
                        .findFirst().orElse(null);
            }
            writeIndex(updated, newReference, framed, dayStart, order);
            frames.clear();
            frames.putAll(updated);
            customOrder = List.copyOf(order);
            reference = newReference;
            undo = null;
        } finally {
            removeUnusedFiles();
        }
    }

    private void writeIndex(Map<LocalDate, Frame> updated, Frame newReference, boolean newFramed,
                            int newStart, List<String> order) throws Exception {
        writeIndex(updated, newReference, newFramed, newStart, order, timelineFraming);
    }

    private void writeIndex(Map<LocalDate, Frame> updated, Frame newReference, boolean newFramed,
                            int newStart, List<String> order, TimelineFraming view) throws Exception {
        JSONArray days = new JSONArray();
        for (Frame frame : updated.values()) days.put(writeFrame(frame));
        JSONObject json = new JSONObject().put("frames", days).put("framed", newFramed)
                .put("dayStart", newStart).put("customOrder", new JSONArray(order))
                .put("timelineFraming", view.toJson());
        if (newReference != null) json.put("reference", writeFrame(newReference));
        FileOutputStream output = index.startWrite();
        try {
            output.write(json.toString().getBytes(StandardCharsets.UTF_8));
            index.finishWrite(output);
        } catch (Exception error) {
            index.failWrite(output);
            throw error;
        }
    }

    private static Frame readFrame(JSONObject json) throws Exception {
        return new Frame(LocalDate.parse(json.getString("day")), json.getString("id"),
                json.getString("digest"), PhotoEngine.Pose.fromJson(json.optJSONObject("pose")));
    }

    private static JSONObject writeFrame(Frame frame) throws Exception {
        JSONObject json = new JSONObject().put("day", frame.day().toString()).put("id", frame.id())
                .put("digest", frame.digest());
        if (frame.pose() != null) json.put("pose", frame.pose().toJson());
        return json;
    }

    private void removeUnusedFiles() {
        Map<String, Frame> keep = new HashMap<>();
        for (Frame frame : frames.values()) keep.put(frame.id(), frame);
        if (reference != null) keep.put(reference.id(), reference);
        File[] rawFiles = originals.listFiles();
        if (rawFiles != null) {
            for (File file : rawFiles) if (!keep.containsKey(file.getName())) file.delete();
        }
        LinkedHashSet<String> retained = new LinkedHashSet<>();
        for (Frame frame : keep.values()) retained.add(preview(frame).getName());
        for (Frame frame : frames.values()) retained.add(timelinePreview(frame).getName());
        File[] thumbnails = previews.listFiles();
        if (thumbnails != null) {
            for (File file : thumbnails) if (!retained.contains(file.getName())) file.delete();
        }
    }

    static Scan scan(Context context, List<Uri> uris, File stage, int dayStart, Consumer<Integer> progress)
            throws IOException {
        ContentResolver resolver = context.getContentResolver();
        directory(stage.getParentFile(), stage.getName());
        List<Candidate> result = new ArrayList<>();
        int skipped = 0;
        int count = 0;
        try (PhotoEngine.Detector detector = PhotoEngine.detector(context)) {
            for (Uri uri : uris) {
                String name = displayName(resolver, uri);
                try (InputStream input = resolver.openInputStream(uri)) {
                    if (input == null) throw new IOException("Couldn't open " + name);
                    if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")
                            || "application/zip".equals(resolver.getType(uri))) {
                        try (ZipInputStream zip = new ZipInputStream(input)) {
                            ZipEntry entry;
                            while ((entry = zip.getNextEntry()) != null) {
                                String entryName = new File(entry.getName()).getName();
                                if (!entry.isDirectory() && !entry.getName().startsWith("__MACOSX/")
                                        && !entryName.startsWith(".") && IMAGE.matcher(entryName).matches()) {
                                    try {
                                        result.add(stagePhoto(zip, stage, entryName, null, dayStart, detector));
                                    } catch (Exception invalid) {
                                        skipped++;
                                    }
                                    progress.accept(++count);
                                }
                                zip.closeEntry();
                            }
                        }
                    } else {
                        result.add(stagePhoto(input, stage, name, providerDate(resolver, uri), dayStart, detector));
                        progress.accept(++count);
                    }
                } catch (Exception unreadable) {
                    skipped++;
                }
            }
        }
        return new Scan(Collections.unmodifiableList(result), skipped);
    }

    private static Candidate stagePhoto(InputStream input, File stage, String name, LocalDateTime fallback,
                                        int dayStart, PhotoEngine.Detector detector) throws Exception {
        File output = File.createTempFile("photo-", ".image", stage);
        try {
            try (FileOutputStream file = new FileOutputStream(output)) {
                byte[] buffer = new byte[64 * 1024];
                long length = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    length += read;
                    if (length > MAX_IMAGE_BYTES) throw new IOException("Image is too large");
                    file.write(buffer, 0, read);
                }
            }
            CaptureDate date = captureDate(output, name, fallback, dayStart);
            Candidate photo = candidate(output, name, date.day(), PhotoEngine.analyze(output, detector));
            return new Candidate(photo.file(), photo.name(), photo.day(), photo.digest(), photo.pose(),
                    date.dateOnly(), date.shifted());
        } catch (Exception error) {
            output.delete();
            throw error;
        }
    }

    static Candidate candidate(File file, String name, LocalDate date, PhotoEngine.Pose pose)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
        return new Candidate(file, name, date, hex.toString(), pose, true, false);
    }

    private static CaptureDate captureDate(File file, String name, LocalDateTime fallback, int start) {
        Matcher ordered = ORDERED.matcher(name);
        if (ordered.matches()) {
            int position = Integer.parseInt(ordered.group(1));
            if (position > 0 && position <= 100_000) {
                return new CaptureDate(ProjectDay.ordered(position), true, false);
            }
        }
        Matcher archiveTime = ARCHIVE_TIME.matcher(name);
        if (archiveTime.matches()) {
            try {
                return fromTimestamp(LocalDateTime.parse(archiveTime.group(1), ARCHIVE_FORMAT), start);
            } catch (java.time.DateTimeException invalid) {
                // Fall back to photo metadata and the normal filename parser.
            }
        }
        LocalDate exifDateOnly = null;
        try {
            ExifInterface exif = new ExifInterface(file);
            String original = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL);
            String date = original != null ? original : exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED);
            if (date != null) {
                exifDateOnly = parseDate(date);
                try {
                    return fromTimestamp(LocalDateTime.parse(date.trim(), EXIF_FORMAT), start);
                } catch (java.time.DateTimeException invalid) {
                    // Some exports preserve just the capture date.
                }
            }
        } catch (IOException | RuntimeException unreadable) {
            // The provider or file name can still supply the date.
        }
        if (exifDateOnly != null) return new CaptureDate(exifDateOnly, true, false);
        if (fallback != null) return fromTimestamp(fallback, start);
        return new CaptureDate(parseDate(name), true, false);
    }

    private static CaptureDate fromTimestamp(LocalDateTime capture, int start) {
        LocalDate day = ProjectDay.of(capture, start);
        return new CaptureDate(day, false, !day.equals(capture.toLocalDate()));
    }

    private static LocalDate parseDate(String value) {
        if (value == null) return null;
        Matcher match = DATE.matcher(value);
        if (!match.find()) return null;
        try {
            return LocalDate.of(Integer.parseInt(match.group(1)), Integer.parseInt(match.group(2)),
                    Integer.parseInt(match.group(3)));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static LocalDateTime providerDate(ContentResolver resolver, Uri uri) {
        try (Cursor row = resolver.query(uri, new String[]{MediaStore.Images.Media.DATE_TAKEN},
                null, null, null)) {
            if (row != null && row.moveToFirst() && row.getLong(0) > 0) {
                return Instant.ofEpochMilli(row.getLong(0)).atZone(ZoneId.systemDefault()).toLocalDateTime();
            }
        } catch (RuntimeException unsupported) {
            // Document providers can omit MediaStore-specific columns.
        }
        return null;
    }

    private static String displayName(ContentResolver resolver, Uri uri) {
        try (Cursor row = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (row != null && row.moveToFirst() && row.getString(0) != null) return row.getString(0);
        } catch (RuntimeException unsupported) {
            // Fall back to the URI when a provider doesn't expose a display name.
        }
        return uri.getLastPathSegment() == null ? "Photo" : uri.getLastPathSegment();
    }
}
