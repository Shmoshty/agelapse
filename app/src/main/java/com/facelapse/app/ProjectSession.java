package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.File;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Process-scoped session holding the single serialized ProjectStore writer, active cancellable job
 * state, in-progress workflow drafts across Activity configuration changes, deduplicated off-main
 * preview/backdrop decoding, and face-detection caching.
 */
final class ProjectSession {
    record PreviewBundle(Bitmap preview, Bitmap backdrop) {}

    /** Retained active background job surviving Activity rotation without aborting work. */
    static final class ActiveJob<T> {
        final String title;
        final boolean cancellable;
        final AtomicBoolean cancelFlag;
        volatile String status;
        volatile boolean finished;
        volatile T result;
        volatile Exception error;
        volatile java.util.function.BiConsumer<MainActivity, T> onComplete;
        volatile java.util.function.BiConsumer<MainActivity, Exception> onFailure;

        ActiveJob(String title, String initialStatus, boolean cancellable,
                  java.util.function.BiConsumer<MainActivity, T> onComplete,
                  java.util.function.BiConsumer<MainActivity, Exception> onFailure) {
            this.title = title;
            this.status = initialStatus;
            this.cancellable = cancellable;
            this.cancelFlag = cancellable ? new AtomicBoolean(false) : null;
            this.onComplete = onComplete;
            this.onFailure = onFailure;
        }

        boolean isCancelled() {
            return cancelFlag != null && cancelFlag.get();
        }

        boolean requestCancel() {
            return cancelFlag != null && cancelFlag.compareAndSet(false, true);
        }
    }

    /** Camera batch state retained across configuration changes. */
    static final class BatchState {
        final List<File> files = new ArrayList<>();
        LocalDate day;
        List<PhotoEngine.Choice> choices = List.of();
        boolean confirmWinner;
        PhotoEngine.Choice reviewingChoice;
        LocalDate conflictDay;
        String lastCue;
    }

    /** Import flow state retained across configuration changes. */
    static final class ImportState {
        record StagedPick(ProjectStore.Candidate photo, LocalDate sourceGroupDay) {}

        File stage;
        List<ProjectStore.Candidate> queue = List.of();
        final TreeMap<LocalDate, StagedPick> incoming = new TreeMap<>();
        final Map<LocalDate, List<ProjectStore.Candidate>> alternativesByGroup = new HashMap<>();
        final LinkedHashSet<LocalDate> closeWinners = new LinkedHashSet<>();
        final LinkedHashSet<LocalDate> qualityFlagged = new LinkedHashSet<>();
        int position;
        int unreadable;
        int alternatives;
        int skipped;
        boolean keepSavedOnConflict;
        ProjectStore.Candidate reviewing;
        LocalDate reviewDate;
        int alignmentReviewPosition;
    }

    /** Filmstrip editor state retained across configuration changes. */
    static final class EditorState {
        List<ProjectStore.Frame> draftOrder = List.of();
        int position;
    }

    /** Baseplate preview state retained across configuration changes. */
    static final class BaseplateState {
        File stage;
        ProjectStore.Frame previewFrame;
        ProjectStore.Candidate previewCandidate;
        String returnScreen = "settings";
    }

    /** Export flow state retained across configuration changes. */
    static final class ExportState {
        ExportController.Spec pendingSpec;
        File renderedRetryFile;
    }

    private static volatile ProjectSession instance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService projectWriter = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "facelapse-store");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService decodePool = Executors.newFixedThreadPool(2, r -> {
        Thread thread = new Thread(r, "facelapse-decode");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService detectionPool = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "facelapse-detect");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.setDaemon(true);
        return thread;
    });

    private final LruCache<String, PreviewBundle> previewCache;
    private final LruCache<String, List<PhotoEngine.DetectedFace>> detectionCache = new LruCache<>(64);
    private final ConcurrentHashMap<String, CompletableFuture<PreviewBundle>> inflightDecodes = new ConcurrentHashMap<>();
    private final Set<String> activeStages = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicBoolean cacheCleaned = new AtomicBoolean(false);

    private final BatchState batchState = new BatchState();
    private final ImportState importState = new ImportState();
    private final EditorState editorState = new EditorState();
    private final BaseplateState baseplateState = new BaseplateState();
    private final ExportState exportState = new ExportState();

    private volatile ProjectStore store;
    private volatile ActiveJob<?> activeJob;
    private volatile String activeScreen = "timeline";
    private volatile MainActivity attachedActivity;

    private ProjectSession(Context context) {
        this.appContext = context.getApplicationContext();
        int maxMemoryKb = (int) (Runtime.getRuntime().maxMemory() / 1024L);
        int cacheBudgetKb = Math.max(8 * 1024, Math.min(64 * 1024, maxMemoryKb / 8));
        this.previewCache = new LruCache<>(cacheBudgetKb) {
            @Override protected int sizeOf(String key, PreviewBundle value) {
                int bytes = 0;
                if (value.preview() != null) bytes += value.preview().getAllocationByteCount();
                if (value.backdrop() != null) bytes += value.backdrop().getAllocationByteCount();
                return Math.max(1, bytes / 1024);
            }
        };
    }

    static ProjectSession get(Context context) {
        ProjectSession current = instance;
        if (current != null) return current;
        synchronized (ProjectSession.class) {
            if (instance == null) instance = new ProjectSession(context);
            return instance;
        }
    }

    ExecutorService projectWriter() { return projectWriter; }
    ExecutorService decodePool() { return decodePool; }
    ExecutorService detectionPool() { return detectionPool; }
    BatchState batchState() { return batchState; }
    ImportState importState() { return importState; }
    EditorState editorState() { return editorState; }
    BaseplateState baseplateState() { return baseplateState; }
    ExportState exportState() { return exportState; }

    String activeScreen() { return activeScreen; }
    void setActiveScreen(String screen) { activeScreen = screen; }

    ActiveJob<?> activeJob() { return activeJob; }
    void setActiveJob(ActiveJob<?> job) { activeJob = job; }
    void clearActiveJob(ActiveJob<?> job) {
        if (activeJob == job) activeJob = null;
    }

    void attachActivity(MainActivity activity) { attachedActivity = activity; }
    void detachActivity(MainActivity activity) {
        if (attachedActivity == activity) attachedActivity = null;
    }
    MainActivity attachedActivity() { return attachedActivity; }

    ProjectStore openStore() throws Exception {
        ProjectStore current = store;
        if (current != null) return current;
        synchronized (this) {
            if (store == null) {
                store = new ProjectStore(appContext.getFilesDir());
            }
            return store;
        }
    }

    synchronized ProjectStore openRecoveryStore() throws Exception {
        ProjectStore recovery = ProjectStore.openForRecovery(appContext.getFilesDir());
        store = recovery;
        return recovery;
    }

    void cleanupStaleCacheOnce(File cacheDir, File filesDir) {
        if (!cacheCleaned.compareAndSet(false, true)) return;
        decodePool.execute(() -> {
            cleanStaleIn(cacheDir);
            cleanStaleIn(filesDir);
        });
    }

    private void cleanStaleIn(File dir) {
        File[] entries = dir.listFiles();
        if (entries == null) return;
        for (File entry : entries) {
            String name = entry.getName();
            if (activeStages.contains(name)) continue;
            if (name.startsWith("import-") || name.startsWith("baseplate-")
                    || name.startsWith("backup-") || name.startsWith("facelapse-")
                    || name.startsWith("restore-stage-")) {
                deleteRecursively(entry);
            }
        }
    }

    void registerStage(File stage) {
        if (stage != null) activeStages.add(stage.getName());
    }

    void releaseStage(File stage) {
        if (stage == null) return;
        activeStages.remove(stage.getName());
        decodePool.execute(() -> deleteRecursively(stage));
    }

    static void deleteRecursively(File target) {
        if (target == null || !target.exists()) return;
        if (target.isDirectory()) {
            File[] children = target.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        target.delete();
    }

    PreviewBundle cachedPreview(File previewFile) {
        return previewCache.get(previewFile.getName());
    }

    private PreviewBundle decodeAndCache(File previewFile) {
        String key = previewFile.getName();
        PreviewBundle cached = previewCache.get(key);
        if (cached != null) return cached;
        Bitmap decoded = BitmapFactory.decodeFile(previewFile.getAbsolutePath());
        if (decoded == null) return null;
        Bitmap backdrop = PhotoBackdrop.create(decoded, null, decoded.getWidth(), decoded.getHeight());
        PreviewBundle bundle = new PreviewBundle(decoded, backdrop);
        previewCache.put(key, bundle);
        return bundle;
    }

    void loadPreviewAsync(File previewFile, Consumer<PreviewBundle> callback) {
        loadPreviewAsync(previewFile, () -> true, callback);
    }

    /**
     * Loads and caches a preview + blurred backdrop off the UI thread, deduplicating concurrent
     * decodes and skipping stale queued scrub requests before touching disk.
     */
    void loadPreviewAsync(File previewFile, BooleanSupplier stillRelevant, Consumer<PreviewBundle> callback) {
        String key = previewFile.getName();
        PreviewBundle cached = previewCache.get(key);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        CompletableFuture<PreviewBundle> future = inflightDecodes.computeIfAbsent(key, k -> {
            CompletableFuture<PreviewBundle> created = new CompletableFuture<>();
            decodePool.execute(() -> {
                try {
                    if (!stillRelevant.getAsBoolean() && created.getNumberOfDependents() <= 1) {
                        created.complete(null);
                        return;
                    }
                    created.complete(decodeAndCache(previewFile));
                } catch (Throwable error) {
                    created.complete(null);
                } finally {
                    inflightDecodes.remove(k, created);
                }
            });
            return created;
        });
        future.whenComplete((bundle, error) -> main.post(() -> {
            if (stillRelevant.getAsBoolean()) callback.accept(bundle);
        }));
    }

    void prefetch(ProjectStore.Snapshot snapshot, List<ProjectStore.Frame> frames, int startIndex, int count) {
        if (frames.isEmpty() || count <= 0) return;
        int total = frames.size();
        int limit = Math.min(count, total);
        for (int offset = 1; offset <= limit; offset++) {
            int index = (startIndex + offset) % total;
            File file = snapshot.previewFile(frames.get(index));
            String key = file.getName();
            if (previewCache.get(key) != null || inflightDecodes.containsKey(key)) continue;
            inflightDecodes.computeIfAbsent(key, k -> {
                CompletableFuture<PreviewBundle> created = new CompletableFuture<>();
                decodePool.execute(() -> {
                    try {
                        created.complete(decodeAndCache(file));
                    } catch (Throwable error) {
                        created.complete(null);
                    } finally {
                        inflightDecodes.remove(k, created);
                    }
                });
                return created;
            });
        }
    }

    void evictPreviews() {
        previewCache.evictAll();
    }

    List<PhotoEngine.DetectedFace> cachedDetections(ProjectStore.Frame frame, boolean hermes) {
        return detectionCache.get(detectionKey(frame, hermes));
    }

    void putDetections(ProjectStore.Frame frame, boolean hermes, List<PhotoEngine.DetectedFace> faces) {
        detectionCache.put(detectionKey(frame, hermes), List.copyOf(faces));
    }

    private static String detectionKey(ProjectStore.Frame frame, boolean hermes) {
        return frame.id() + ":" + (hermes ? "h" : "l");
    }
}
