package com.facelapse.app;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import androidx.exifinterface.media.ExifInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

final class ProjectStore {
    private static final Pattern DATE = Pattern.compile("(?<![0-9])(19[0-9]{2}|20[0-9]{2})[-_:]?([0-9]{2})[-_:]?([0-9]{2})(?![0-9]{1,5}(?![0-9]))");
    private static final Pattern DRAFT_DATE = Pattern.compile("^draft-([0-9]{4}-[0-9]{2}-[0-9]{2})-.*");
    private static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    static final long MAX_IMAGE_BYTES = 64L * 1024 * 1024;
    static final int MAX_IMPORT_ENTRIES = 5_000;
    static final long MAX_IMPORT_TOTAL_BYTES = 1024L * 1024 * 1024;
    private static final Pattern IMAGE = Pattern.compile("(?i).+\\.(jpg|jpeg|png|heic|heif|webp|avif|bmp)$");

    @FunctionalInterface
    interface PreviewWriter {
        void write(File original, PhotoEngine.Pose pose, PhotoEngine.Pose target, File output) throws IOException;
    }

    record Frame(LocalDate day, String id, String digest, PhotoEngine.Pose pose) {}
    record Candidate(File file, String name, LocalDate day, String digest, PhotoEngine.Pose pose,
                     boolean dateOnly, boolean shifted, String fallback) {
        Candidate(File file, String name, LocalDate day, String digest, PhotoEngine.Pose pose,
                  boolean dateOnly, boolean shifted) {
            this(file, name, day, digest, pose, dateOnly, shifted, null);
        }

        Candidate withPose(PhotoEngine.Pose selected) {
            return new Candidate(file, name, day, digest, selected, dateOnly, shifted, null);
        }
    }
    record Selection(Candidate photo, LocalDate day) {}
    record Scan(List<Candidate> ready, int unreadable) {}

    /**
     * Immutable point-in-time snapshot that derives original/preview paths, alignment target,
     * and undo/recovery state without acquiring ProjectStore's monitor or touching disk on the UI thread.
     */
    record Snapshot(List<Frame> frames, Frame reference, boolean customOrder, boolean framed,
                    int dayStart, File originalsDir, File previewsDir,
                    boolean canUndo, String undoLabel, boolean recoveredFromBackup,
                    int quarantinedCount, List<File> quarantinedOriginals) {
        File originalFile(Frame frame) {
            return new File(originalsDir, frame.id());
        }

        File previewFile(Frame frame) {
            return new File(previewsDir, previewFilename(frame, framed ? reference : null));
        }

        File backdropFile(Frame frame) {
            return backdropFileFor(previewFile(frame));
        }

        PhotoEngine.Pose alignment() {
            return framed && reference != null ? reference.pose() : null;
        }
    }

    private static String previewFilename(Frame frame, Frame baseplate) {
        String suffix = baseplate == null ? "" : "-" + baseplate.id();
        return frame.id() + suffix + "-p2.jpg";
    }

    static File backdropFileFor(File previewFile) {
        String name = previewFile.getName();
        String base = name.endsWith(".jpg") ? name.substring(0, name.length() - 4) : name;
        return new File(previewFile.getParentFile(), base + "-bg.jpg");
    }

    private record UndoState(List<Frame> frames, Frame reference, boolean framed,
                             List<String> customOrder, String label) {}
    private record CaptureDate(LocalDate day, boolean dateOnly, boolean shifted) {}
    private record LoadedIndex(TreeMap<LocalDate, Frame> frames, Frame reference, boolean framed,
                               TimelineFraming legacyFraming, int dayStart, List<String> customOrder) {}

    private static final Pattern ORDERED = Pattern.compile("^undated-([0-9]{1,6})(?:[._-].*)$");
    private static final Pattern ARCHIVE_TIME = Pattern.compile("^capture-([0-9]{8}T[0-9]{6})(?:[._-].*)$");
    private static final DateTimeFormatter ARCHIVE_FORMAT = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss");
    private static final DateTimeFormatter EXIF_FORMAT = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss");

    private final File rootDir;
    private final File drafts;
    private final File originals;
    private final File previews;
    private final File recoveredOriginals;
    private final File protectedInventoryFile;
    private final File indexFile;
    private final File indexPrevFile;
    private final File indexBackupFile;
    private final PreviewWriter previewWriter;
    private final TreeMap<LocalDate, Frame> frames = new TreeMap<>();
    private Frame reference;
    private boolean framed;
    private TimelineFraming legacyTimelineFraming = TimelineFraming.DEFAULT;
    private int dayStart = ProjectDay.DEFAULT_START;
    private List<String> customOrder = List.of();
    private UndoState undo;
    private boolean recoveredFromBackup;
    private int quarantinedOriginalsCount;
    // Durable inventory of unindexed originals that could not be moved into recovered-originals/.
    private final LinkedHashSet<String> protectedOriginals = new LinkedHashSet<>();
    // Fails safe: if durable recovery bookkeeping ever fails or is unreadable, never delete originals.
    private boolean originalCleanupBlocked;

    ProjectStore(File files) throws Exception {
        this(files, ProjectStore::renderAndWritePreview, true);
    }

    ProjectStore(File files, PreviewWriter previewWriter) throws Exception {
        this(files, previewWriter, true);
    }

    /** Creates an empty recovery store shell (used only when restoring a backup over a corrupt index). */
    static ProjectStore openForRecovery(File files) throws Exception {
        return openForRecovery(files, ProjectStore::renderAndWritePreview);
    }

    static ProjectStore openForRecovery(File files, PreviewWriter previewWriter) throws Exception {
        return new ProjectStore(files, previewWriter, false);
    }

    /**
     * Recovers surviving local originals when no valid timeline index exists (e.g., an interrupted first save).
     * Quarantines or durably protects every file in originals/ BEFORE removing unreadable index files,
     * then initializes a clean store with quarantinedOriginals ready for re-import.
     */
    static ProjectStore recoverOrphanedOriginals(File files) throws Exception {
        return recoverOrphanedOriginals(files, ProjectStore::renderAndWritePreview);
    }

    static ProjectStore recoverOrphanedOriginals(File files, PreviewWriter previewWriter) throws Exception {
        ProjectStore shell = new ProjectStore(files, previewWriter, false);
        int preserved = shell.quarantineUnreferencedOriginals(Set.of(), null);
        if (shell.indexFile.exists() && !shell.indexFile.delete()) {
            throw new IOException("Couldn't clear the unreadable timeline index.");
        }
        if (shell.indexPrevFile.exists()) shell.indexPrevFile.delete();
        if (shell.indexBackupFile.exists()) shell.indexBackupFile.delete();
        shell.quarantinedOriginalsCount = preserved;
        shell.recoveredFromBackup = preserved > 0;
        return shell;
    }

    private ProjectStore(File files, PreviewWriter previewWriter, boolean loadExisting) throws Exception {
        this.rootDir = files;
        this.previewWriter = previewWriter;
        originals = directory(files, "originals");
        previews = directory(files, "previews");
        drafts = directory(files, "drafts");
        recoveredOriginals = new File(files, "recovered-originals");
        protectedInventoryFile = new File(files, "recovered-originals.json");
        indexFile = new File(files, "timeline.json");
        indexPrevFile = new File(files, "timeline.json.prev");
        indexBackupFile = new File(files, "timeline.json.bak");

        if (loadExisting) {
            loadValidatedIndex();
        }
        // Always load protected inventory AFTER validating the active index so a failed pre-commit
        // restore never quarantines an original still referenced by timeline.json.
        loadProtectedOriginals(loadExisting);
    }

    synchronized boolean recoveredFromBackup() {
        return recoveredFromBackup;
    }

    synchronized int quarantinedOriginalsCount() {
        return quarantinedOriginalsCount;
    }

    synchronized void clearRecoveryNotice() {
        recoveredFromBackup = false;
        quarantinedOriginalsCount = 0;
    }

    synchronized List<File> quarantinedOriginals() {
        List<File> preserved = new ArrayList<>();
        File[] files = recoveredOriginals.listFiles(File::isFile);
        if (files != null) {
            Collections.addAll(preserved, files);
        }
        for (String name : protectedOriginals) {
            File inPlace = new File(originals, name);
            if (inPlace.isFile()) preserved.add(inPlace);
        }
        preserved.sort(Comparator.comparingLong(File::lastModified));
        return List.copyOf(preserved);
    }

    synchronized void discardQuarantinedOriginals() {
        File[] files = recoveredOriginals.listFiles(File::isFile);
        if (files != null) {
            for (File file : files) file.delete();
        }
        if (!protectedOriginals.isEmpty() || protectedInventoryFile.exists()) {
            protectedOriginals.clear();
            if (!protectedInventoryFile.exists() || protectedInventoryFile.delete()) {
                originalCleanupBlocked = false;
                removeUnusedFiles();
            }
        }
        quarantinedOriginalsCount = 0;
        recoveredFromBackup = false;
    }

    /** Removes any quarantined original whose SHA-256 digest is now safely stored in the timeline. */
    synchronized void removeQuarantinedDigests(Set<String> importedDigests) {
        if (importedDigests == null || importedDigests.isEmpty()) return;
        File[] files = recoveredOriginals.listFiles(File::isFile);
        if (files != null) {
            for (File file : files) {
                try {
                    if (importedDigests.contains(sha256(file))) file.delete();
                } catch (Exception ignored) {
                    // Keep file if digest cannot be verified.
                }
            }
        }
        if (!protectedOriginals.isEmpty()) {
            boolean changed = false;
            List<String> copy = new ArrayList<>(protectedOriginals);
            for (String name : copy) {
                File inPlace = new File(originals, name);
                if (!inPlace.isFile()) {
                    protectedOriginals.remove(name);
                    changed = true;
                    continue;
                }
                try {
                    if (importedDigests.contains(sha256(inPlace))) {
                        protectedOriginals.remove(name);
                        changed = true;
                    }
                } catch (Exception ignored) {}
            }
            if (changed) {
                try {
                    saveProtectedOriginals();
                } catch (IOException ignored) {
                    originalCleanupBlocked = true;
                }
                removeUnusedFiles();
            }
        }
    }

    private void loadProtectedOriginals(boolean allowQuarantineMove) {
        if (!protectedInventoryFile.exists()) return;
        if (!protectedInventoryFile.isFile()) {
            originalCleanupBlocked = true;
            return;
        }
        LinkedHashSet<String> activeReferenced = new LinkedHashSet<>();
        for (Frame frame : frames.values()) activeReferenced.add(frame.id());
        if (reference != null) activeReferenced.add(reference.id());
        boolean changed = false;
        try {
            JSONArray entries = new JSONArray(new String(Files.readAllBytes(protectedInventoryFile.toPath()),
                    StandardCharsets.UTF_8));
            for (int i = 0; i < entries.length(); i++) {
                String name = entries.optString(i, "");
                if (name.isEmpty() || name.contains("/") || name.contains("\\") || "..".equals(name)) {
                    changed = true;
                    continue;
                }
                // Never quarantine an original that is still actively referenced by the validated index.
                if (activeReferenced.contains(name)) {
                    changed = true;
                    continue;
                }
                File inPlace = new File(originals, name);
                if (!inPlace.isFile()) {
                    changed = true;
                    continue;
                }
                // Retry moving into recovered-originals/ on startup; keep protected in-place if move still fails.
                if (allowQuarantineMove && tryMoveToQuarantine(inPlace)) {
                    changed = true;
                } else {
                    protectedOriginals.add(name);
                }
            }
        } catch (Exception unreadable) {
            // Corrupt or unreadable recovery inventory: block all original cleanup until resolved.
            originalCleanupBlocked = true;
            return;
        }
        if (changed) {
            try {
                saveProtectedOriginals();
            } catch (IOException writeFailed) {
                originalCleanupBlocked = true;
            }
        }
    }

    private void saveProtectedOriginals() throws IOException {
        if (protectedOriginals.isEmpty()) {
            if (protectedInventoryFile.exists() && !protectedInventoryFile.delete()) {
                throw new IOException("Couldn't clear recovery inventory.");
            }
            return;
        }
        JSONArray array = new JSONArray();
        for (String name : protectedOriginals) array.put(name);
        byte[] bytes = array.toString().getBytes(StandardCharsets.UTF_8);
        writeAtomically(protectedInventoryFile, stream -> stream.write(bytes));
    }

    private boolean tryMoveToQuarantine(File file) {
        return tryPlaceInQuarantine(file) != null;
    }

    private File tryPlaceInQuarantine(File file) {
        try {
            if (!recoveredOriginals.isDirectory() && !recoveredOriginals.mkdirs()) {
                return null;
            }
            File target = new File(recoveredOriginals, file.getName());
            if (target.exists()) {
                target = new File(recoveredOriginals, file.getName() + "-" + UUID.randomUUID().toString().substring(0, 8));
            }
            Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException moveFailed) {
            return null;
        }
    }

    /**
     * Validates candidate index files before touching any live files on disk. Every candidate
     * (including primary timeline.json) must reference existing originals on disk; if primary has
     * missing originals while .prev is intact, startup falls back to .prev. Never treats a missing
     * index as empty when originals exist, and quarantines (or protects in-place) unexplained
     * originals on rollback so future writes never delete them.
     */
    private void loadValidatedIndex() throws Exception {
        File[] candidates = {indexFile, indexPrevFile, indexBackupFile};
        boolean sawAnyIndex = false;
        Exception primaryError = null;
        LoadedIndex loaded = null;
        File loadedFrom = null;
        for (File candidate : candidates) {
            if (!candidate.isFile()) continue;
            sawAnyIndex = true;
            try {
                LoadedIndex parsed = parseIndexFile(candidate);
                verifyReferencedOriginalsExist(parsed);
                loaded = parsed;
                loadedFrom = candidate;
                break;
            } catch (Exception error) {
                if (primaryError == null) primaryError = error;
            }
        }
        if (loaded != null) {
            frames.putAll(loaded.frames());
            reference = loaded.reference();
            framed = loaded.framed();
            legacyTimelineFraming = loaded.legacyFraming();
            dayStart = loaded.dayStart();
            customOrder = loaded.customOrder();
            if (loadedFrom != indexFile) {
                recoveredFromBackup = true;
                quarantinedOriginalsCount = quarantineUnreferencedOriginals(loaded);
                byte[] bytes = Files.readAllBytes(loadedFrom.toPath());
                writeAtomically(indexFile, stream -> stream.write(bytes));
            }
            if (indexBackupFile.isFile() && loadedFrom != indexBackupFile) {
                indexBackupFile.delete();
            }
            return;
        }
        if (sawAnyIndex) {
            throw primaryError != null ? primaryError : new IOException("Timeline index could not be read.");
        }
        // No index files exist at all: only treat as empty if no original photos exist on disk.
        File[] existingOriginals = originals.listFiles(File::isFile);
        if (existingOriginals != null && existingOriginals.length > 0) {
            throw new IOException("Timeline index is missing while " + existingOriginals.length
                    + (existingOriginals.length == 1 ? " original photo is" : " original photos are")
                    + " still present. Restore a backup to recover your timeline.");
        }
    }

    private void verifyReferencedOriginalsExist(LoadedIndex parsed) throws IOException {
        for (Frame frame : parsed.frames().values()) {
            if (!original(frame).isFile()) {
                throw new IOException("Timeline index references missing photo " + frame.id());
            }
        }
        if (parsed.reference() != null && !original(parsed.reference()).isFile()) {
            throw new IOException("Timeline index references missing baseplate " + parsed.reference().id());
        }
    }

    private int quarantineUnreferencedOriginals(LoadedIndex loaded) throws IOException {
        LinkedHashSet<String> referenced = new LinkedHashSet<>();
        for (Frame frame : loaded.frames().values()) referenced.add(frame.id());
        if (loaded.reference() != null) referenced.add(loaded.reference().id());
        return quarantineUnreferencedOriginals(referenced, null);
    }

    private int quarantineUnreferencedOriginals(Set<String> referencedIds, Set<String> restoredDigests)
            throws IOException {
        File[] existing = originals.listFiles(File::isFile);
        if (existing == null || existing.length == 0) return 0;
        int preserved = 0;
        boolean protectedChanged = false;
        for (File file : existing) {
            String name = file.getName();
            if (referencedIds.contains(name)) continue;
            if (restoredDigests != null && !protectedOriginals.contains(name)) {
                try {
                    if (restoredDigests.contains(sha256(file))) {
                        // Already restored under a new ID in the backup; safe for cleanup.
                        continue;
                    }
                } catch (Exception ignored) {
                    // If hashing fails, err on the side of preserving the original.
                }
            }
            if (tryMoveToQuarantine(file)) {
                if (protectedOriginals.remove(name)) protectedChanged = true;
                preserved++;
            } else {
                // Quarantine move failed: require durable inventory persistence so restarts never lose it.
                if (protectedOriginals.add(name)) protectedChanged = true;
                preserved++;
            }
        }
        if (protectedChanged) {
            try {
                saveProtectedOriginals();
            } catch (IOException writeFailed) {
                originalCleanupBlocked = true;
                throw new IOException("Couldn't record preserved originals durably during recovery.", writeFailed);
            }
        }
        return preserved;
    }

    private static LoadedIndex parseIndexFile(File file) throws Exception {
        JSONObject json = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        JSONArray days = json.getJSONArray("frames");
        TreeMap<LocalDate, Frame> parsedFrames = new TreeMap<>();
        LinkedHashSet<String> seenIds = new LinkedHashSet<>();
        for (int i = 0; i < days.length(); i++) {
            Frame frame = readFrame(days.getJSONObject(i));
            if (parsedFrames.containsKey(frame.day())) {
                throw new IOException("Duplicate photo date in timeline index: " + frame.day());
            }
            if (!seenIds.add(frame.id())) {
                throw new IOException("Duplicate photo ID in timeline index: " + frame.id());
            }
            parsedFrames.put(frame.day(), frame);
        }
        Frame parsedReference = null;
        JSONObject savedReference = json.optJSONObject("reference");
        if (savedReference != null) parsedReference = readFrame(savedReference);
        boolean parsedFramed = json.optBoolean("framed", false)
                && parsedReference != null && parsedReference.pose() != null;
        TimelineFraming parsedLegacyFraming = TimelineFraming.fromJson(json.optJSONObject("timelineFraming"));
        int parsedDayStart = Math.max(0, Math.min(1439, json.optInt("dayStart", ProjectDay.DEFAULT_START)));
        List<String> parsedOrder = List.of();
        JSONArray order = json.optJSONArray("customOrder");
        if (order != null) {
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < order.length(); i++) ids.add(validateFrameId(order.getString(i)));
            parsedOrder = List.copyOf(ids);
        }
        return new LoadedIndex(parsedFrames, parsedReference, parsedFramed,
                parsedLegacyFraming, parsedDayStart, parsedOrder);
    }

    static String validateFrameId(String id) throws IOException {
        if (id == null || !SAFE_ID.matcher(id).matches()) {
            throw new IOException("Invalid photo identifier in project metadata.");
        }
        return id;
    }

    File rootDirectory() {
        return rootDir;
    }

    File newRestoreStageDir() throws IOException {
        File stage = new File(rootDir, "restore-stage-" + UUID.randomUUID());
        if (!stage.mkdirs()) throw new IOException("Couldn't create restore staging directory.");
        return stage;
    }

    List<File> recoveredDrafts() {
        File[] files = drafts.listFiles(File::isFile);
        if (files == null || files.length == 0) return List.of();
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        return List.of(files);
    }

    static void discardDrafts(Collection<File> files) {
        for (File file : files) {
            if (!file.delete() && file.exists()) {
                android.util.Log.w("Facelapse", "Couldn’t delete camera draft " + file.getName());
            }
        }
    }

    private static File directory(File parent, String name) throws IOException {
        File dir = new File(parent, name);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't create " + name);
        return dir;
    }

    synchronized Snapshot snapshot() {
        List<File> quarantined = quarantinedOriginals();
        boolean undoAvailable = undo != null;
        String undoText = undo == null ? null : undo.label();
        if (customOrder.isEmpty()) {
            return new Snapshot(List.copyOf(frames.values()), reference, false, framed, dayStart,
                    originals, previews, undoAvailable, undoText, recoveredFromBackup,
                    quarantinedOriginalsCount, quarantined);
        }
        Map<String, Frame> remaining = new LinkedHashMap<>();
        for (Frame frame : frames.values()) remaining.put(frame.id(), frame);
        List<Frame> ordered = new ArrayList<>();
        for (String id : customOrder) {
            Frame frame = remaining.remove(id);
            if (frame != null) ordered.add(frame);
        }
        ordered.addAll(remaining.values());
        return new Snapshot(List.copyOf(ordered), reference, true, framed, dayStart,
                originals, previews, undoAvailable, undoText, recoveredFromBackup,
                quarantinedOriginalsCount, quarantined);
    }

    synchronized long projectSizeBytes() {
        long total = indexFile.isFile() ? indexFile.length() : 0L;
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Frame frame : frames.values()) ids.add(frame.id());
        if (reference != null) ids.add(reference.id());
        ids.addAll(protectedOriginals);
        for (String id : ids) {
            File file = new File(originals, id);
            if (file.isFile()) total += file.length();
        }
        File[] quarantined = recoveredOriginals.listFiles(File::isFile);
        if (quarantined != null) {
            for (File file : quarantined) total += file.length();
        }
        return total;
    }

    File original(Frame frame) {
        return new File(originals, frame.id());
    }

    synchronized File preview(Frame frame) {
        return preview(frame, framed ? reference : null);
    }

    synchronized PhotoEngine.Pose alignment() {
        return framed && reference != null ? reference.pose() : null;
    }

    synchronized TimelineFraming timelineFraming() {
        return legacyTimelineFraming;
    }

    private File preview(Frame frame, Frame baseplate) {
        return new File(previews, previewFilename(frame, baseplate));
    }

    File newDraft() {
        return newDraft(null);
    }

    File newDraft(LocalDate projectDay) {
        String prefix = projectDay != null && !ProjectDay.isOrdered(projectDay)
                ? "draft-" + projectDay + "-" : "draft-";
        return new File(drafts, prefix + UUID.randomUUID() + ".jpg");
    }

    /** Infers the original project day for a recovered camera draft (filename -> EXIF -> lastModified). */
    static LocalDate draftDay(File draft, int dayStart) {
        if (draft == null) return ProjectDay.of(LocalDateTime.now(), dayStart);
        Matcher match = DRAFT_DATE.matcher(draft.getName());
        if (match.matches()) {
            try {
                return LocalDate.parse(match.group(1));
            } catch (RuntimeException ignored) {}
        }
        CaptureDate fromExif = captureDate(draft, draft.getName(), draft.getName(), null, dayStart);
        if (fromExif.day() != null) return fromExif.day();
        long mod = draft.lastModified();
        if (mod > 0) {
            LocalDateTime ts = Instant.ofEpochMilli(mod).atZone(ZoneId.systemDefault()).toLocalDateTime();
            return ProjectDay.of(ts, dayStart);
        }
        return ProjectDay.of(LocalDateTime.now(), dayStart);
    }

    synchronized void setDayStart(int minutes) throws Exception {
        int clamped = Math.max(0, Math.min(1439, minutes));
        writeIndex(frames, reference, framed, clamped, customOrder);
        dayStart = clamped;
    }

    synchronized void moveToDate(Frame moving, LocalDate day) throws Exception {
        if (moving.day().equals(day)) return;
        TreeMap<LocalDate, Frame> next = new TreeMap<>(frames);
        Frame other = next.remove(day);
        next.remove(moving.day());
        next.put(day, onDate(moving, day));
        if (other != null) next.put(moving.day(), onDate(other, moving.day()));
        Frame nextRef = reference;
        if (nextRef != null && nextRef.id().equals(moving.id())) nextRef = onDate(nextRef, day);
        else if (nextRef != null && other != null && nextRef.id().equals(other.id())) nextRef = onDate(nextRef, moving.day());
        UndoState previous = captureUndo(other == null ? "Photo moved" : "Photos swapped");
        writeIndex(next, nextRef, framed, dayStart, customOrder);
        frames.clear();
        frames.putAll(next);
        reference = nextRef;
        undo = previous;
    }

    private static Frame onDate(Frame frame, LocalDate day) {
        return new Frame(day, frame.id(), frame.digest(), frame.pose());
    }

    synchronized void saveOrder(List<String> ids) throws Exception {
        if (!ids.isEmpty()) {
            LinkedHashSet<String> expected = new LinkedHashSet<>();
            for (Frame frame : frames.values()) expected.add(frame.id());
            if (ids.size() != expected.size() || !expected.equals(new LinkedHashSet<>(ids))) {
                throw new IOException("The timeline changed. Open the editor again.");
            }
        }
        List<String> calendarOrder = new ArrayList<>();
        for (Frame frame : frames.values()) calendarOrder.add(frame.id());
        List<String> order = ids.equals(calendarOrder) ? List.of() : List.copyOf(ids);
        if (!order.equals(customOrder)) {
            UndoState previous = captureUndo("Playback order updated");
            writeIndex(frames, reference, framed, dayStart, order);
            customOrder = order;
            undo = previous;
        }
    }

    void deleteFrame(Frame target) throws Exception {
        deleteFrame(target, count -> {}, () -> false);
    }

    synchronized void deleteFrame(Frame target, Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        Frame existing = frames.get(target.day());
        if (existing == null || !existing.id().equals(target.id())) {
            throw new IOException("This photo is no longer in the timeline.");
        }
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        updated.remove(target.day());
        List<String> order = new ArrayList<>(customOrder);
        order.remove(target.id());
        if (order.size() <= 1) order.clear();

        Frame nextRef = reference;
        boolean nextFramed = framed;
        List<File> created = new ArrayList<>();
        boolean committed = false;
        try {
            if (nextRef != null && nextRef.id().equals(target.id())) {
                nextRef = chooseFallbackReference(updated.values());
                if (nextRef == null) nextFramed = false;
                if (cancelled.getAsBoolean()) throw new CancellationException("Delete cancelled.");
                if (nextRef != null) savePreview(nextRef, nextFramed ? nextRef : null, created);
                progress.accept(Math.max(1, updated.size()));
            }
            UndoState previous = captureUndo("Photo removed");
            writeIndex(updated, nextRef, nextFramed, dayStart, order);
            frames.clear();
            frames.putAll(updated);
            customOrder = List.copyOf(order);
            reference = nextRef;
            framed = nextFramed;
            undo = previous;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    private static Frame chooseFallbackReference(Collection<Frame> available) {
        for (Frame candidate : available) {
            if (candidate.pose() != null && candidate.pose().anchors() != null) return candidate;
        }
        for (Frame candidate : available) {
            if (candidate.pose() != null) return candidate;
        }
        return null;
    }

    private UndoState captureUndo(String label) {
        return new UndoState(List.copyOf(frames.values()), reference, framed, List.copyOf(customOrder), label);
    }

    synchronized boolean canUndo() {
        return undo != null;
    }

    synchronized String undoLabel() {
        return undo == null ? null : undo.label();
    }

    synchronized void undoLastChange() throws Exception {
        if (undo == null) return;
        UndoState previous = undo;
        TreeMap<LocalDate, Frame> updated = new TreeMap<>();
        for (Frame frame : previous.frames()) updated.put(frame.day(), frame);
        List<File> created = new ArrayList<>();
        boolean committed = false;
        try {
            // Render only the active reference preview immediately (O(1)); other previews regenerate lazily.
            if (previous.reference() != null) {
                savePreview(previous.reference(), previous.framed() ? previous.reference() : null, created);
            }
            writeIndex(updated, previous.reference(), previous.framed(), dayStart, previous.customOrder());
            frames.clear();
            frames.putAll(updated);
            reference = previous.reference();
            framed = previous.framed();
            customOrder = List.copyOf(previous.customOrder());
            undo = null;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    /** Resets custom baseplate framing back to default centered eye targets while keeping the ranking reference. */
    synchronized void clearBaseplateFraming() throws Exception {
        if (!framed) return;
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        Frame nextRef = reference;
        // Clear any manual CropAdjust on the former baseplate frame so it snaps to default eye targets with all other frames.
        if (nextRef != null && nextRef.pose() != null && !nextRef.pose().cropAdjust().isNone()) {
            PhotoEngine.Pose clearedPose = PhotoEngine.adjustPose(nextRef.pose(), 0f, 0f, 1f, 0f);
            Frame clearedRef = new Frame(nextRef.day(), nextRef.id(), nextRef.digest(), clearedPose);
            Frame inTimeline = updated.get(nextRef.day());
            if (inTimeline != null && inTimeline.id().equals(nextRef.id())) {
                updated.put(nextRef.day(), clearedRef);
            }
            nextRef = clearedRef;
        }
        UndoState previous = captureUndo("Default framing restored");
        writeIndex(updated, nextRef, false, dayStart, customOrder);
        frames.clear();
        frames.putAll(updated);
        reference = nextRef;
        framed = false;
        undo = previous;
        removeUnusedFiles();
    }

    void setReference(Frame frame, Consumer<Integer> progress) throws Exception {
        setReference(frame, progress, () -> false);
    }

    synchronized void setReference(Frame frame, Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        if (frame.pose() == null) throw new IOException("Choose a photo with one clearly visible face.");
        List<File> created = new ArrayList<>();
        boolean committed = false;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException("Baseplate update cancelled.");
            // Render the baseplate preview immediately and commit metadata in O(1); other frames regenerate lazily on demand.
            savePreview(frame, frame, created);
            progress.accept(Math.max(1, frames.size()));
            UndoState previous = captureUndo("Baseplate updated");
            writeIndex(frames, frame, true, dayStart, customOrder);
            reference = frame;
            framed = true;
            undo = previous;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    void setReference(Candidate photo, Consumer<Integer> progress) throws Exception {
        setReference(photo, progress, () -> false);
    }

    synchronized void setReference(Candidate photo, Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        Frame frame = new Frame(LocalDate.now(), UUID.randomUUID().toString(), photo.digest(), photo.pose());
        File copiedOriginal = original(frame);
        boolean committed = false;
        try {
            Files.copy(photo.file().toPath(), copiedOriginal.toPath());
            setReference(frame, progress, cancelled);
            committed = true;
        } finally {
            if (!committed) copiedOriginal.delete();
        }
    }

    /**
     * Atomically updates an existing timeline frame's selected face pose AND promotes it to the
     * active framed baseplate in a single transaction, avoiding detached duplicate copies.
     */
    synchronized void setReferenceWithPose(Frame frame, PhotoEngine.Pose newPose,
                                           Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        if (newPose == null) throw new IOException("Choose a photo with one clearly visible face.");
        Frame current = frames.get(frame.day());
        if (!frame.equals(current)) throw new IOException("This photo has changed.");
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        List<String> order = new ArrayList<>(customOrder);
        Frame replacement = new Frame(frame.day(), UUID.randomUUID().toString(), frame.digest(), newPose);
        List<File> created = new ArrayList<>();
        boolean committed = false;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException("Baseplate update cancelled.");
            File targetOriginal = original(replacement);
            Files.copy(original(frame).toPath(), targetOriginal.toPath());
            created.add(targetOriginal);
            updated.put(replacement.day(), replacement);
            if (!order.isEmpty()) {
                int slot = order.indexOf(frame.id());
                if (slot >= 0) order.set(slot, replacement.id());
            }
            // Render the new baseplate preview immediately; other frames regenerate lazily on demand.
            savePreview(replacement, replacement, created);
            progress.accept(Math.max(1, updated.size()));
            UndoState previous = captureUndo("Baseplate updated");
            writeIndex(updated, replacement, true, dayStart, order);
            frames.clear();
            frames.putAll(updated);
            customOrder = List.copyOf(order);
            reference = replacement;
            framed = true;
            undo = previous;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    private void savePreview(Frame frame, Frame baseplate) throws IOException {
        savePreview(frame, baseplate, null);
    }

    private void savePreview(Frame frame, Frame baseplate, List<File> created) throws IOException {
        File output = preview(frame, baseplate);
        if (output.isFile()) return;
        previewWriter.write(original(frame), frame.pose(), baseplate == null ? null : baseplate.pose(), output);
        if (created != null) {
            created.add(output);
            File bg = backdropFileFor(output);
            if (bg.isFile()) created.add(bg);
        }
    }

    private static void deleteCreated(List<File> created) {
        for (File file : created) {
            if (file != null && file.exists()) file.delete();
        }
    }

    private static void renderAndWritePreview(File original, PhotoEngine.Pose pose, PhotoEngine.Pose target,
                                              File output) throws IOException {
        Bitmap source = PhotoEngine.decode(original, 2000);
        try {
            android.graphics.Matrix alignment = PhotoEngine.transform(pose, target,
                    source.getWidth(), source.getHeight(), PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
            Bitmap bitmap = PhotoEngine.render(source, alignment, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
            try {
                writeAtomically(output, stream -> {
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 91, stream)) {
                        throw new IOException("Couldn't save the aligned photo.");
                    }
                });
            } finally {
                bitmap.recycle();
            }
            // Persist the uncropped blurred backdrop alongside the preview for exact WYSIWYG parity with MP4 export.
            Bitmap backdrop = PhotoBackdrop.create(source, alignment,
                    PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
            try {
                writeAtomically(backdropFileFor(output), stream -> {
                    if (!backdrop.compress(Bitmap.CompressFormat.JPEG, 85, stream)) {
                        throw new IOException("Couldn't save the aligned backdrop.");
                    }
                });
            } finally {
                backdrop.recycle();
            }
        } finally {
            source.recycle();
        }
    }

    void selectFace(Frame frame, PhotoEngine.Pose pose) throws Exception {
        selectFace(frame, pose, count -> {}, () -> false);
    }

    synchronized void selectFace(Frame frame, PhotoEngine.Pose pose, Consumer<Integer> progress,
                                 BooleanSupplier cancelled) throws Exception {
        Frame current = frames.get(frame.day());
        if (!frame.equals(current)) throw new IOException("This photo has changed.");
        boolean updatingBaseplate = reference != null && reference.id().equals(frame.id());
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        List<String> order = new ArrayList<>(customOrder);
        Frame replacement = new Frame(frame.day(), UUID.randomUUID().toString(), frame.digest(), pose);
        Frame nextRef = updatingBaseplate ? replacement : reference;
        List<File> created = new ArrayList<>();
        boolean committed = false;
        try {
            File targetOriginal = original(replacement);
            Files.copy(original(frame).toPath(), targetOriginal.toPath());
            created.add(targetOriginal);
            updated.put(replacement.day(), replacement);
            if (!order.isEmpty()) {
                int slot = order.indexOf(frame.id());
                if (slot >= 0) order.set(slot, replacement.id());
            }
            if (cancelled.getAsBoolean()) throw new CancellationException("Face update cancelled.");
            // Render the updated frame immediately; if this is the active baseplate, remaining previews regenerate lazily.
            savePreview(replacement, framed ? nextRef : null, created);
            progress.accept(updatingBaseplate && framed ? Math.max(1, updated.size()) : 1);
            UndoState previous = captureUndo("Face selection updated");
            writeIndex(updated, nextRef, framed, dayStart, order);
            frames.clear();
            frames.putAll(updated);
            customOrder = List.copyOf(order);
            reference = nextRef;
            undo = previous;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    void save(Collection<Selection> selections, Consumer<Integer> progress) throws Exception {
        save(selections, progress, () -> false);
    }

    synchronized void save(Collection<Selection> selections, Consumer<Integer> progress,
                           BooleanSupplier cancelled) throws Exception {
        TreeMap<LocalDate, Frame> updated = new TreeMap<>(frames);
        List<String> order = new ArrayList<>(customOrder);
        Frame newReference = reference;
        boolean replacedAny = false;
        List<File> created = new ArrayList<>();
        boolean committed = false;
        int count = 0;
        try {
            for (Selection selection : selections) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Save cancelled.");
                Candidate photo = selection.photo();
                Frame previous = updated.get(selection.day());
                if (previous == null || !previous.digest().equals(photo.digest())
                        || !Objects.equals(previous.pose(), photo.pose())) {
                    if (previous != null) replacedAny = true;
                    Frame frame = new Frame(selection.day(), UUID.randomUUID().toString(),
                            photo.digest(), photo.pose());
                    File targetOriginal = original(frame);
                    Files.copy(photo.file().toPath(), targetOriginal.toPath());
                    created.add(targetOriginal);
                    savePreview(frame, framed ? reference : null, created);
                    updated.put(frame.day(), frame);
                    if (!customOrder.isEmpty()) {
                        int slot = previous == null ? -1 : order.indexOf(previous.id());
                        if (slot < 0) order.add(frame.id());
                        else order.set(slot, frame.id());
                    }
                    // When replacing the auto-selected unframed reference day, keep reference in sync.
                    if (!framed && previous != null && newReference != null && newReference.id().equals(previous.id())) {
                        newReference = frame.pose() != null ? frame : null;
                    }
                    if (newReference == null && frame.pose() != null
                            && PhotoEngine.score(null, frame.pose(), null).cue() == null) {
                        newReference = frame;
                    }
                }
                progress.accept(++count);
            }
            if (newReference == null) {
                newReference = chooseFallbackReference(updated.values());
            }
            UndoState previousState = captureUndo(replacedAny ? "Photo replaced" : "Timeline updated");
            writeIndex(updated, newReference, framed, dayStart, order);
            frames.clear();
            frames.putAll(updated);
            customOrder = List.copyOf(order);
            reference = newReference;
            undo = previousState;
            committed = true;
        } finally {
            if (committed) removeUnusedFiles();
            else deleteCreated(created);
        }
    }

    /**
     * Atomically replaces the entire project using freshly-assigned local IDs and verified staged files.
     * Existing originals are never reused without verification; move is zero-copy when on the same volume.
     */
    synchronized void replaceAll(List<Frame> restoredFrames, Map<String, File> sourceFiles,
                                 Frame restoredReference, boolean restoredFramed, int restoredDayStart,
                                 List<String> restoredOrder, Consumer<Integer> progress,
                                 BooleanSupplier cancelled) throws Exception {
        replaceAll(restoredFrames, sourceFiles, restoredReference, restoredFramed, restoredDayStart,
                restoredOrder, List.of(), progress, cancelled);
    }

    /**
     * Atomically replaces the entire project using freshly-assigned local IDs and verified staged files.
     * Existing originals are never reused without verification; move is zero-copy when on the same volume.
     * Previews beyond the baseplate and latest frame regenerate lazily in the background.
     */
    synchronized void replaceAll(List<Frame> restoredFrames, Map<String, File> sourceFiles,
                                 Frame restoredReference, boolean restoredFramed, int restoredDayStart,
                                 List<String> restoredOrder, List<File> backupRecoveredFiles,
                                 Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        TreeMap<LocalDate, Frame> updated = new TreeMap<>();
        List<File> created = new ArrayList<>();
        List<String> newlyProtected = new ArrayList<>();
        boolean committed = false;
        try {
            int moved = 0;
            for (Frame frame : restoredFrames) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                validateFrameId(frame.id());
                if (updated.containsKey(frame.day())) {
                    throw new IOException("Backup contains duplicate photo for " + frame.day());
                }
                File source = sourceFiles.get(frame.id());
                if (source == null || !source.isFile()) {
                    throw new IOException("Backup is missing photo data for " + frame.day());
                }
                File target = original(frame);
                moveOrCopyVerified(source, target);
                created.add(target);
                updated.put(frame.day(), frame);
                progress.accept(++moved);
            }
            if (restoredReference != null) {
                validateFrameId(restoredReference.id());
                boolean inFrames = updated.values().stream()
                        .anyMatch(f -> f.id().equals(restoredReference.id()));
                if (!inFrames) {
                    File refSource = sourceFiles.get(restoredReference.id());
                    if (refSource == null || !refSource.isFile()) {
                        throw new IOException("Backup is missing the baseplate photo.");
                    }
                    File target = original(restoredReference);
                    moveOrCopyVerified(refSource, target);
                    created.add(target);
                }
            }
            // Render only the baseplate and latest (visible) frame immediately (O(1)); remaining previews warm lazily.
            Frame baseplate = restoredFramed ? restoredReference : null;
            if (restoredReference != null) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                savePreview(restoredReference, baseplate, created);
            }
            if (!updated.isEmpty()) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Restore cancelled.");
                savePreview(updated.lastEntry().getValue(), baseplate, created);
                if (restoredReference == null) {
                    savePreview(updated.firstEntry().getValue(), null, created);
                }
            }
            int clampedStart = Math.max(0, Math.min(1439, restoredDayStart));
            // Identify and durably protect any pre-existing extra originals BEFORE overwriting timeline.json,
            // so even if quarantine or inventory writes fail, existing originals are never lost across restart.
            LinkedHashSet<String> restoredIds = new LinkedHashSet<>();
            LinkedHashSet<String> restoredDigests = new LinkedHashSet<>();
            for (Frame frame : updated.values()) {
                restoredIds.add(frame.id());
                restoredDigests.add(frame.digest());
            }
            if (restoredReference != null) {
                restoredIds.add(restoredReference.id());
                restoredDigests.add(restoredReference.digest());
            }
            File[] preExisting = originals.listFiles(File::isFile);
            if (preExisting != null) {
                for (File file : preExisting) {
                    String name = file.getName();
                    if (restoredIds.contains(name) || protectedOriginals.contains(name)) continue;
                    boolean inBackup = false;
                    try {
                        inBackup = restoredDigests.contains(sha256(file));
                    } catch (Exception ignored) {
                        // If hashing fails, err on the side of preserving the original.
                    }
                    if (!inBackup) newlyProtected.add(name);
                }
            }
            // Stage any recovered originals packaged inside the backup BEFORE committing timeline.json,
            // deduplicated by SHA-256 against already-present quarantined/restored originals so placement
            // failures abort restore cleanly before committing.
            int restoredRecoveredCount = 0;
            if (backupRecoveredFiles != null && !backupRecoveredFiles.isEmpty()) {
                LinkedHashSet<String> existingQuarantineDigests = new LinkedHashSet<>(restoredDigests);
                for (File existingQ : quarantinedOriginals()) {
                    try {
                        existingQuarantineDigests.add(sha256(existingQ));
                    } catch (Exception ignored) {}
                }
                for (File recoveredFile : backupRecoveredFiles) {
                    if (recoveredFile == null || !recoveredFile.isFile()) continue;
                    String recDigest;
                    try {
                        recDigest = sha256(recoveredFile);
                    } catch (Exception unreadable) {
                        throw new IOException("Couldn't verify recovered original from backup.", unreadable);
                    }
                    if (!existingQuarantineDigests.add(recDigest)) continue;
                    File placed = tryPlaceInQuarantine(recoveredFile);
                    if (placed != null) {
                        created.add(placed);
                        restoredRecoveredCount++;
                    } else {
                        String fallbackName = "recovered-" + UUID.randomUUID();
                        File fallbackTarget = new File(originals, fallbackName);
                        try {
                            moveOrCopyVerified(recoveredFile, fallbackTarget);
                        } catch (IOException moveError) {
                            throw new IOException("Couldn't preserve recovered original from backup.", moveError);
                        }
                        created.add(fallbackTarget);
                        newlyProtected.add(fallbackName);
                    }
                }
            }
            if (!newlyProtected.isEmpty()) {
                protectedOriginals.addAll(newlyProtected);
                try {
                    saveProtectedOriginals();
                } catch (IOException writeFailed) {
                    protectedOriginals.removeAll(newlyProtected);
                    originalCleanupBlocked = true;
                    throw new IOException("Couldn't record extra local originals durably before restore.", writeFailed);
                }
            }

            // Full-project restore invalidates any previous local index so .prev never references deleted files.
            writeIndex(updated, restoredReference, restoredFramed, clampedStart, restoredOrder, false);
            frames.clear();
            frames.putAll(updated);
            reference = restoredReference;
            framed = restoredFramed;
            dayStart = clampedStart;
            customOrder = List.copyOf(restoredOrder);
            undo = null;
            recoveredFromBackup = false;

            // Best-effort move of durably protected extra originals into recovered-originals/.
            int preserved = newlyProtected.size() + restoredRecoveredCount;
            boolean movedAny = false;
            for (String name : newlyProtected) {
                File inPlace = new File(originals, name);
                if (inPlace.isFile() && tryMoveToQuarantine(inPlace)) {
                    protectedOriginals.remove(name);
                    movedAny = true;
                }
            }
            if (movedAny) {
                try {
                    saveProtectedOriginals();
                } catch (IOException ignored) {
                    originalCleanupBlocked = true;
                }
            }
            quarantinedOriginalsCount = preserved;
            committed = true;
        } finally {
            // Never run orphan cleanup unless the new index committed (preserves existing originals on failed recovery).
            if (committed) {
                removeUnusedFiles();
            } else {
                if (!newlyProtected.isEmpty()) {
                    protectedOriginals.removeAll(newlyProtected);
                    try {
                        saveProtectedOriginals();
                    } catch (IOException ignored) {
                        originalCleanupBlocked = true;
                    }
                }
                deleteCreated(created);
            }
        }
    }

    private static void moveOrCopyVerified(File source, File target) throws IOException {
        try {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException crossDevice) {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void writeIndex(Map<LocalDate, Frame> updated, Frame newReference, boolean newFramed,
                            int newStart, List<String> order) throws Exception {
        writeIndex(updated, newReference, newFramed, newStart, order, true);
    }

    private void writeIndex(Map<LocalDate, Frame> updated, Frame newReference, boolean newFramed,
                            int newStart, List<String> order, boolean preservePrev) throws Exception {
        JSONArray days = new JSONArray();
        for (Frame frame : updated.values()) days.put(writeFrame(frame));
        JSONObject json = new JSONObject().put("frames", days).put("framed", newFramed)
                .put("dayStart", newStart).put("customOrder", new JSONArray(order));
        if (newReference != null) json.put("reference", writeFrame(newReference));
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        if (preservePrev) {
            // Preserve the previous validated index copy so local corruption can recover automatically.
            if (indexFile.isFile()) {
                try {
                    byte[] previous = Files.readAllBytes(indexFile.toPath());
                    writeAtomically(indexPrevFile, stream -> stream.write(previous));
                } catch (IOException ignored) {
                    // Best-effort previous-index snapshot.
                }
            }
        } else if (indexPrevFile.exists()) {
            indexPrevFile.delete();
        }
        writeAtomically(indexFile, stream -> stream.write(bytes));
        if (indexBackupFile.exists()) indexBackupFile.delete();
    }

    @FunctionalInterface
    private interface StreamWriter {
        void write(FileOutputStream stream) throws IOException;
    }

    private static void writeAtomically(File target, StreamWriter writer) throws IOException {
        File temp = new File(target.getParentFile(), target.getName() + ".new");
        boolean committed = false;
        try {
            try (FileOutputStream stream = new FileOutputStream(temp)) {
                writer.write(stream);
                stream.flush();
                stream.getFD().sync();
            }
            try {
                Files.move(temp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            committed = true;
        } finally {
            if (!committed && temp.exists()) temp.delete();
        }
    }

    static Frame readFrame(JSONObject json) throws Exception {
        String id = validateFrameId(json.getString("id"));
        return new Frame(LocalDate.parse(json.getString("day")), id,
                json.getString("digest"), PhotoEngine.Pose.fromJson(json.optJSONObject("pose")));
    }

    static JSONObject writeFrame(Frame frame) throws Exception {
        JSONObject json = new JSONObject().put("day", frame.day().toString()).put("id", frame.id())
                .put("digest", frame.digest());
        if (frame.pose() != null) json.put("pose", frame.pose().toJson());
        return json;
    }

    private void removeUnusedFiles() {
        Map<String, Frame> keep = new HashMap<>();
        LinkedHashSet<String> retainedPreviews = new LinkedHashSet<>();
        for (Frame frame : frames.values()) {
            keep.put(frame.id(), frame);
            retainPreviewAndBackdrop(retainedPreviews, preview(frame, framed ? reference : null));
        }
        if (reference != null) {
            keep.put(reference.id(), reference);
            retainPreviewAndBackdrop(retainedPreviews, preview(reference, framed ? reference : null));
        }
        if (undo != null) {
            Frame undoBaseplate = undo.framed() ? undo.reference() : null;
            for (Frame frame : undo.frames()) {
                keep.put(frame.id(), frame);
                retainPreviewAndBackdrop(retainedPreviews, preview(frame, undoBaseplate));
            }
            if (undo.reference() != null) {
                keep.put(undo.reference().id(), undo.reference());
                retainPreviewAndBackdrop(retainedPreviews, preview(undo.reference(), undoBaseplate));
            }
        }
        // Keep files referenced by the validated .prev index so rollback never references missing originals.
        if (indexPrevFile.isFile()) {
            try {
                LoadedIndex prev = parseIndexFile(indexPrevFile);
                Frame prevBase = prev.framed() ? prev.reference() : null;
                for (Frame frame : prev.frames().values()) {
                    keep.put(frame.id(), frame);
                    retainPreviewAndBackdrop(retainedPreviews, preview(frame, prevBase));
                }
                if (prev.reference() != null) {
                    keep.put(prev.reference().id(), prev.reference());
                    retainPreviewAndBackdrop(retainedPreviews, preview(prev.reference(), prevBase));
                }
            } catch (Exception ignored) {
                // Corrupt .prev is ignored; startup won't load it anyway.
            }
        }
        if (!originalCleanupBlocked) {
            File[] rawFiles = originals.listFiles();
            if (rawFiles != null) {
                for (File file : rawFiles) {
                    if (!keep.containsKey(file.getName()) && !protectedOriginals.contains(file.getName())) {
                        file.delete();
                    }
                }
            }
        }
        File[] thumbnails = previews.listFiles();
        if (thumbnails != null) {
            for (File file : thumbnails) {
                String name = file.getName();
                if (!name.endsWith(".tmp") && !retainedPreviews.contains(name)) file.delete();
            }
        }
    }

    private static void retainPreviewAndBackdrop(Set<String> retained, File previewFile) {
        retained.add(previewFile.getName());
        retained.add(backdropFileFor(previewFile).getName());
    }

    static Scan scan(Context context, List<Uri> uris, File stage, int dayStart, Consumer<Integer> progress)
            throws IOException {
        return scan(context, uris, stage, dayStart, Map.of(), progress, () -> false);
    }

    static Scan scan(Context context, List<Uri> uris, File stage, int dayStart, Consumer<Integer> progress,
                     BooleanSupplier cancelled) throws IOException {
        return scan(context, uris, stage, dayStart, Map.of(), progress, cancelled);
    }

    static Scan scan(Context context, List<Uri> uris, File stage, int dayStart,
                     Map<String, PhotoEngine.Pose> existingDayPoses, Consumer<Integer> progress,
                     BooleanSupplier cancelled) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ensureImportDiskHeadroom(stage);
        directory(stage.getParentFile(), stage.getName());
        List<Candidate> result = new ArrayList<>();
        int skipped = 0;
        int count = 0;
        int entriesSeen = 0;
        long[] totalBytes = {0L};
        try (PhotoEngine.Detector detector = PhotoEngine.detector(context)) {
            for (Uri uri : uris) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
                String name = displayName(resolver, uri);
                String mime = resolver.getType(uri);
                try (InputStream input = resolver.openInputStream(uri)) {
                    if (input == null) throw new IOException("Couldn't open " + name);
                    if (name.toLowerCase(Locale.ROOT).endsWith(".zip")
                            || "application/zip".equals(mime)
                            || "application/x-zip-compressed".equals(mime)) {
                        try (ZipInputStream zip = new ZipInputStream(
                                new BoundedCancellableInputStream(input, MAX_IMPORT_TOTAL_BYTES * 2L, cancelled))) {
                            ZipEntry entry;
                            while ((entry = zip.getNextEntry()) != null) {
                                if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
                                if (++entriesSeen > MAX_IMPORT_ENTRIES) {
                                    throw new ImportBudgetException("This archive has more than " + MAX_IMPORT_ENTRIES
                                            + " entries. Split it into smaller archives to import.");
                                }
                                String entryName = new File(entry.getName()).getName();
                                if (!entry.isDirectory() && !entry.getName().startsWith("__MACOSX/")
                                        && !entryName.startsWith(".") && IMAGE.matcher(entryName).matches()) {
                                    try {
                                        result.add(stagePhoto(zip, stage, entryName, entry.getName(), null, dayStart,
                                                existingDayPoses, detector, totalBytes, cancelled));
                                    } catch (CancellationException | ImportBudgetException fatal) {
                                        throw fatal;
                                    } catch (Exception invalid) {
                                        rethrowIfFatalStorageError(invalid);
                                        skipped++;
                                    }
                                    progress.accept(++count);
                                }
                                zip.closeEntry();
                            }
                        }
                    } else {
                        if (++entriesSeen > MAX_IMPORT_ENTRIES) {
                            throw new ImportBudgetException("Too many photos selected in one import.");
                        }
                        result.add(stagePhoto(input, stage, name, name, providerDate(resolver, uri), dayStart,
                                existingDayPoses, detector, totalBytes, cancelled));
                        progress.accept(++count);
                    }
                } catch (CancellationException | ImportBudgetException fatal) {
                    throw fatal;
                } catch (Exception unreadable) {
                    rethrowIfFatalStorageError(unreadable);
                    skipped++;
                }
            }
        }
        return new Scan(Collections.unmodifiableList(result), skipped);
    }

    /** Scans local files (e.g., quarantined recovered originals) through the same import staging pipeline. */
    static Scan scanLocalFiles(Context context, List<File> files, File stage, int dayStart,
                               Map<String, PhotoEngine.Pose> existingDayPoses, Consumer<Integer> progress,
                               BooleanSupplier cancelled) throws IOException {
        ensureImportDiskHeadroom(stage);
        directory(stage.getParentFile(), stage.getName());
        List<Candidate> result = new ArrayList<>();
        int skipped = 0;
        int count = 0;
        long[] totalBytes = {0L};
        try (PhotoEngine.Detector detector = PhotoEngine.detector(context)) {
            for (File source : files) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
                try (InputStream input = Files.newInputStream(source.toPath())) {
                    // Pass null fallback timestamp so EXIF-less recovered originals prompt for their real date
                    // rather than silently receiving the recovery/restore file modification timestamp.
                    result.add(stagePhoto(input, stage, source.getName(), source.getName(), null, dayStart,
                            existingDayPoses, detector, totalBytes, cancelled));
                    progress.accept(++count);
                } catch (CancellationException | ImportBudgetException fatal) {
                    throw fatal;
                } catch (Exception unreadable) {
                    rethrowIfFatalStorageError(unreadable);
                    skipped++;
                }
            }
        }
        return new Scan(Collections.unmodifiableList(result), skipped);
    }

    private static void ensureImportDiskHeadroom(File stage) throws IOException {
        File parent = stage.getParentFile();
        if (parent == null) return;
        long usable = ProjectBackup.usableSpace(parent);
        if (usable >= 0 && usable < 64L * 1024 * 1024) {
            throw new ImportBudgetException("Not enough free storage to import photos (need at least 64 MB free).");
        }
    }

    private static void rethrowIfFatalStorageError(Exception error) throws IOException {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String msg = current.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("enospc") || lower.contains("no space left") || lower.contains("disk full")) {
                    throw new ImportBudgetException("Not enough free storage to continue importing.");
                }
            }
        }
    }

    static String dayDigestKey(LocalDate day, String digest) {
        return day + ":" + digest;
    }

    static final class ImportBudgetException extends IOException {
        ImportBudgetException(String message) {
            super(message);
        }
    }

    /** Enforces cancellation and compressed-stream byte budgets even while ZipInputStream skips non-image entries. */
    static final class BoundedCancellableInputStream extends InputStream {
        private final InputStream delegate;
        private final long maxBytes;
        private final BooleanSupplier cancelled;
        private long readBytes;

        BoundedCancellableInputStream(InputStream delegate, long maxBytes, BooleanSupplier cancelled) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
            this.cancelled = cancelled;
        }

        @Override public int read() throws IOException {
            if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
            int value = delegate.read();
            if (value >= 0 && ++readBytes > maxBytes) {
                throw new ImportBudgetException("Import archive exceeds the size limit. Split it into smaller archives.");
            }
            return value;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
            int count = delegate.read(b, off, len);
            if (count > 0) {
                readBytes += count;
                if (readBytes > maxBytes) {
                    throw new ImportBudgetException("Import archive exceeds the size limit. Split it into smaller archives.");
                }
            }
            return count;
        }

        @Override public void close() throws IOException {
            delegate.close();
        }
    }

    private static Candidate stagePhoto(InputStream input, File stage, String name, String pathHint,
                                        LocalDateTime fallback, int dayStart,
                                        Map<String, PhotoEngine.Pose> existingDayPoses,
                                        PhotoEngine.Detector detector, long[] totalBytes,
                                        BooleanSupplier cancelled) throws Exception {
        File output = File.createTempFile("photo-", ".image", stage);
        try {
            MessageDigest hasher = MessageDigest.getInstance("SHA-256");
            try (FileOutputStream file = new FileOutputStream(output)) {
                byte[] buffer = new byte[64 * 1024];
                long length = 0;
                int read;
                while ((read = input.read(buffer)) != -1) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("Import cancelled.");
                    length += read;
                    if (length > MAX_IMAGE_BYTES) throw new IOException("Image is too large");
                    totalBytes[0] += read;
                    if (totalBytes[0] > MAX_IMPORT_TOTAL_BYTES) {
                        throw new ImportBudgetException("Import exceeds the 1 GB staging limit. Import photos in smaller batches.");
                    }
                    hasher.update(buffer, 0, read);
                    file.write(buffer, 0, read);
                }
            }
            String digest = toHex(hasher.digest());
            CaptureDate date = captureDate(output, name, pathHint, fallback, dayStart);
            // Skip expensive MediaPipe inference for exact (day, digest) duplicates already in the timeline,
            // while carrying the saved frame's pose so multi-shot comparisons still score accurately.
            if (date.day() != null && existingDayPoses != null) {
                String key = dayDigestKey(date.day(), digest);
                if (existingDayPoses.containsKey(key)) {
                    return new Candidate(output, name, date.day(), digest, existingDayPoses.get(key),
                            date.dateOnly(), date.shifted(), null);
                }
            }
            PhotoEngine.Detection detection = PhotoEngine.detect(output, detector);
            return new Candidate(output, name, date.day(), digest, detection.baselinePose(),
                    date.dateOnly(), date.shifted(), detection.fallback());
        } catch (Exception error) {
            output.delete();
            throw error;
        }
    }

    private static String toHex(byte[] raw) {
        StringBuilder hex = new StringBuilder(raw.length * 2);
        for (byte value : raw) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    static Candidate candidate(File file, String name, LocalDate date, PhotoEngine.Pose pose)
            throws Exception {
        return new Candidate(file, name, date, sha256(file), pose, true, false);
    }

    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file.toPath())) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder hex = new StringBuilder();
        for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        return hex.toString();
    }

    private static CaptureDate captureDate(File file, String name, String pathHint,
                                           LocalDateTime fallback, int start) {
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
            String[] tags = {
                    exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                    exif.getAttribute(ExifInterface.TAG_DATETIME_DIGITIZED),
                    exif.getAttribute(ExifInterface.TAG_DATETIME)
            };
            for (String raw : tags) {
                if (raw == null || raw.isBlank()) continue;
                LocalDateTime parsed = parseExifTimestamp(raw);
                if (parsed != null) return fromTimestamp(parsed, start);
                if (exifDateOnly == null) exifDateOnly = parseDate(raw);
            }
        } catch (IOException | RuntimeException unreadable) {
            // The provider or file name can still supply the date.
        }
        if (exifDateOnly != null) return new CaptureDate(exifDateOnly, true, false);
        if (fallback != null) return fromTimestamp(fallback, start);
        LocalDate fromName = parseDate(name);
        if (fromName == null && pathHint != null && !pathHint.equals(name)) {
            fromName = parseDate(pathHint);
        }
        return new CaptureDate(fromName, true, false);
    }

    static LocalDateTime parseExifTimestamp(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        // Parse explicit ISO-8601 UTC/offset timestamps into the device's local timezone.
        if (trimmed.contains("T") && (trimmed.endsWith("Z") || trimmed.matches(".*[+-][0-9]{2}:?[0-9]{2}$"))) {
            try {
                return java.time.OffsetDateTime.parse(trimmed)
                        .atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
            } catch (java.time.DateTimeException ignored) {
                // Fall through to local EXIF parsing below.
            }
        }
        String normalized = trimmed;
        int dot = normalized.indexOf('.');
        if (dot > 0) normalized = normalized.substring(0, dot);
        if (normalized.length() > 19) normalized = normalized.substring(0, 19);
        normalized = normalized.replace('T', ' ');
        if (normalized.length() >= 10 && normalized.charAt(4) == '-' && normalized.charAt(7) == '-') {
            normalized = normalized.substring(0, 4) + ":" + normalized.substring(5, 7) + ":" + normalized.substring(8);
        }
        try {
            return LocalDateTime.parse(normalized, EXIF_FORMAT);
        } catch (java.time.DateTimeException invalid) {
            return null;
        }
    }

    private static CaptureDate fromTimestamp(LocalDateTime capture, int start) {
        LocalDate day = ProjectDay.of(capture, start);
        return new CaptureDate(day, false, !day.equals(capture.toLocalDate()));
    }

    static LocalDate parseDate(String value) {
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
