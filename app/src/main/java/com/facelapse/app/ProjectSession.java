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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Process-scoped session holding the single serialized ProjectStore writer, lock-free cached
 * Snapshot, typed active jobs surviving Activity recreation, in-progress workflow drafts,
 * separated active-frame vs prefetch decoding pools, editor thumbnail cache, and detection cache.
 */
final class ProjectSession {
    record PreviewBundle(Bitmap preview, Bitmap backdrop) {}

    /** Retained active background job with stateless (MainActivity, T) callbacks surviving rotation. */
    static final class ActiveJob<T> {
        final String title;
        final boolean cancellable;
        final AtomicBoolean cancelFlag;
        final AtomicBoolean delivered = new AtomicBoolean(false);
        volatile String status;
        volatile boolean finished;
        volatile T result;
        volatile Exception error;
        final BiConsumer<MainActivity, T> onComplete;
        final BiConsumer<MainActivity, Exception> onFailure;

        ActiveJob(String title, String initialStatus, boolean cancellable,
                  BiConsumer<MainActivity, T> onComplete,
                  BiConsumer<MainActivity, Exception> onFailure) {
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

        /** Claims delivery exactly once so rotation reattach and main-thread post can never double-fire. */
        boolean claimDelivery() {
            return delivered.compareAndSet(false, true);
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
        boolean useBackCamera;
        boolean savedGalleryRequested;
        boolean savedGallerySaved;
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
        boolean acceptRemainingPicks;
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
        PhotoEngine.Pose overridePose;
        ProjectStore.Candidate previewCandidate;
        String returnScreen = "settings";
    }

    /** Export flow state retained across configuration changes. */
    static final class ExportState {
        LocalDate selectedFrom;
        LocalDate selectedThrough;
        ExportController.Spec pendingSpec;
        File renderedRetryFile;
    }

    /** Per-frame manual alignment state retained across configuration changes. */
    static final class AdjustState {
        ProjectStore.Frame frame;
        String returnScreen = "editor";
        int dxSteps;
        int dySteps;
        int zoomPercent = 100;
        int tiltSteps;

        void start(ProjectStore.Frame target, String backTo) {
            frame = target;
            returnScreen = backTo;
            PhotoEngine.CropAdjust existing = target != null && target.pose() != null
                    ? target.pose().cropAdjust() : PhotoEngine.CropAdjust.NONE;
            dxSteps = Math.max(-50, Math.min(50, Math.round(existing.dx() / 0.005f)));
            dySteps = Math.max(-50, Math.min(50, Math.round(existing.dy() / 0.005f)));
            zoomPercent = Math.max(65, Math.min(150, Math.round(existing.scale() * 100f)));
            tiltSteps = Math.max(-30, Math.min(30, Math.round(existing.tiltDeg() / 0.5f)));
        }

        void resetAdjustments() {
            dxSteps = 0;
            dySteps = 0;
            zoomPercent = 100;
            tiltSteps = 0;
        }

        void clear() {
            frame = null;
            resetAdjustments();
        }
    }

    /** Compare screen state retained across configuration changes. */
    static final class CompareState {
        boolean initialized;
        int firstIndex;
        int secondIndex;
        boolean overlayMode;
        int opacity = 50;

        void reset() {
            initialized = false;
            firstIndex = 0;
            secondIndex = 0;
            overlayMode = false;
            opacity = 50;
        }
    }

    private static volatile ProjectSession instance;

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** LIFO queue so the most recently requested foreground frame always decodes first during fast scrubbing. */
    private static final class LifoRunnableDeque extends LinkedBlockingDeque<Runnable> {
        @Override public boolean offer(Runnable e) {
            return offerFirst(e);
        }
    }

    private static final class InflightPreview {
        final CompletableFuture<PreviewBundle> future = new CompletableFuture<>();
        final CopyOnWriteArrayList<BooleanSupplier> waiters = new CopyOnWriteArrayList<>();

        boolean hasActiveWaiter() {
            for (BooleanSupplier waiter : waiters) {
                if (waiter.getAsBoolean()) return true;
            }
            return false;
        }
    }

    private final ExecutorService projectWriter = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "facelapse-store");
        thread.setDaemon(true);
        return thread;
    });
    // LIFO active decode worker ensures the current scrubbed frame jumps ahead of older pending frames.
    private final ExecutorService activeDecodePool = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new LifoRunnableDeque(), r -> {
        Thread thread = new Thread(r, "facelapse-decode-active");
        thread.setPriority(Thread.NORM_PRIORITY);
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService prefetchPool = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "facelapse-decode-prefetch");
        thread.setPriority(Thread.MIN_PRIORITY + 1);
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
    private final LruCache<String, Bitmap> editorThumbCache;
    private final LruCache<String, List<PhotoEngine.DetectedFace>> detectionCache = new LruCache<>(64);
    // Separate active foreground decodes from low-priority prefetch so active scrubbing never stalls.
    private final ConcurrentHashMap<String, InflightPreview> inflightActive = new ConcurrentHashMap<>();
    private final Set<String> inflightPrefetch = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile Set<String> prefetchWindow = Set.of();
    private final Set<String> activeStages = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicBoolean cacheCleaned = new AtomicBoolean(false);

    private final BatchState batchState = new BatchState();
    private final ImportState importState = new ImportState();
    private final EditorState editorState = new EditorState();
    private final BaseplateState baseplateState = new BaseplateState();
    private final ExportState exportState = new ExportState();
    private final AdjustState adjustState = new AdjustState();
    private final CompareState compareState = new CompareState();
    private final java.util.concurrent.atomic.AtomicInteger warmGeneration = new java.util.concurrent.atomic.AtomicInteger();

    private volatile ProjectStore store;
    private volatile ProjectStore.Snapshot cachedSnapshot;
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
        int thumbBudgetKb = Math.max(2 * 1024, Math.min(8 * 1024, maxMemoryKb / 32));
        this.editorThumbCache = new LruCache<>(thumbBudgetKb) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getAllocationByteCount() / 1024);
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
    ExecutorService decodePool() { return activeDecodePool; }
    ExecutorService detectionPool() { return detectionPool; }
    BatchState batchState() { return batchState; }
    ImportState importState() { return importState; }
    EditorState editorState() { return editorState; }
    BaseplateState baseplateState() { return baseplateState; }
    ExportState exportState() { return exportState; }
    AdjustState adjustState() { return adjustState; }
    CompareState compareState() { return compareState; }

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

    private volatile long lastNotificationUpdateMs;

    void updateProgress(String status) {
        ActiveJob<?> job = activeJob;
        if (job != null) job.status = status;
        main.post(() -> {
            MainActivity live = attachedActivity;
            if (live != null) live.updateProgressText(status);
            if (job != null && job.cancellable && activeJob == job) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastNotificationUpdateMs >= 250) {
                    lastNotificationUpdateMs = now;
                    FacelapseJobService.updateOnMainThread(appContext, job.title, status, true);
                }
            }
        });
    }

    void requestCancelFromService() {
        ActiveJob<?> job = activeJob;
        if (job != null && job.cancellable) {
            job.requestCancel();
            main.post(() -> {
                MainActivity live = attachedActivity;
                if (live != null) live.onExternalCancelRequested();
                FacelapseJobService.updateOnMainThread(appContext, job.title,
                        appContext.getString(R.string.cancelling), false);
            });
        }
    }

    ProjectStore storeOrNull() { return store; }
    ProjectStore.Snapshot cachedSnapshot() { return cachedSnapshot; }
    void publishSnapshot(ProjectStore.Snapshot snapshot) { cachedSnapshot = snapshot; }

    ProjectStore openStore() throws Exception {
        ProjectStore current = store;
        if (current != null) {
            if (cachedSnapshot == null) cachedSnapshot = current.snapshot();
            return current;
        }
        synchronized (this) {
            if (store == null) {
                ProjectStore opened = new ProjectStore(appContext.getFilesDir());
                cachedSnapshot = opened.snapshot();
                store = opened;
            }
            return store;
        }
    }

    /** Creates an isolated local recovery store without publishing it to session until restore commits. */
    ProjectStore createUnpublishedRecoveryStore() throws Exception {
        return ProjectStore.openForRecovery(appContext.getFilesDir());
    }

    synchronized void adoptRecoveredStore(ProjectStore recovered, ProjectStore.Snapshot snapshot) {
        store = recovered;
        cachedSnapshot = snapshot;
    }

    void cleanupStaleCacheOnce(File cacheDir, File filesDir) {
        if (!cacheCleaned.compareAndSet(false, true)) return;
        prefetchPool.execute(() -> {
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
        prefetchPool.execute(() -> deleteRecursively(stage));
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

    Bitmap cachedEditorThumb(File previewFile) {
        return editorThumbCache.get(previewFile.getName());
    }

    void loadEditorThumbAsync(ProjectStore.Snapshot snapshot, ProjectStore.Frame frame,
                              BooleanSupplier stillRelevant, Consumer<Bitmap> callback) {
        File previewFile = snapshot.previewFile(frame);
        File originalFile = snapshot.originalFile(frame);
        PhotoEngine.Pose pose = frame.pose();
        PhotoEngine.Pose alignment = snapshot.alignment();
        String key = previewFile.getName();
        Bitmap cached = editorThumbCache.get(key);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        PreviewBundle full = previewCache.get(key);
        if (full != null && full.preview() != null) {
            callback.accept(full.preview());
            return;
        }
        activeDecodePool.execute(() -> {
            if (!stillRelevant.getAsBoolean()) return;
            Bitmap again = editorThumbCache.get(key);
            if (again == null) {
                PreviewBundle generated = null;
                if (!previewFile.isFile() && originalFile != null && originalFile.isFile()) {
                    generated = decodeAndCache(previewFile, originalFile, pose, alignment);
                }
                if (generated != null && generated.preview() != null) {
                    again = generated.preview();
                } else {
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = 4;
                    again = previewFile.isFile()
                            ? BitmapFactory.decodeFile(previewFile.getAbsolutePath(), options) : null;
                    if (again != null) editorThumbCache.put(key, again);
                }
            }
            Bitmap result = again;
            main.post(() -> {
                if (stillRelevant.getAsBoolean()) callback.accept(result);
            });
        });
    }

    private static Bitmap decodeRgb565(File file) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
    }

    private static Bitmap decodeArgb8888(File file) {
        if (file == null || !file.isFile()) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
    }

    private static void saveJpegQuietly(Bitmap bitmap, File target, int quality) {
        File parent = target.getParentFile();
        if (parent == null || (!parent.isDirectory() && !parent.mkdirs())) return;
        File tmp = new File(parent, target.getName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                out.flush();
                if (!tmp.renameTo(target)) tmp.delete();
            } else {
                tmp.delete();
            }
        } catch (Exception ignored) {
            tmp.delete();
        }
    }

    private PreviewBundle decodeAndCache(File previewFile, File fallbackOriginal,
                                         PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        String key = previewFile.getName();
        PreviewBundle cached = previewCache.get(key);
        if (cached != null) return cached;
        File backdropFile = ProjectStore.backdropFileFor(previewFile);
        Bitmap decoded = decodeRgb565(previewFile);
        // Decode 144x192 blurred backdrops at full ARGB_8888 (~110 KB) to eliminate smooth-gradient banding.
        Bitmap backdrop = decoded != null ? decodeArgb8888(backdropFile) : null;

        if ((decoded == null || backdrop == null) && fallbackOriginal != null && fallbackOriginal.isFile()) {
            // Regenerate missing preview and/or uncropped backdrop directly from the original photo
            // so playback matches MP4 export identically (zero black-corner contamination).
            try {
                Bitmap source = PhotoEngine.decode(fallbackOriginal, 2000);
                try {
                    android.graphics.Matrix alignment = PhotoEngine.transform(pose, target,
                            source.getWidth(), source.getHeight(),
                            PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                    if (decoded == null) {
                        Bitmap rendered = PhotoEngine.render(source, alignment,
                                PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                        saveJpegQuietly(rendered, previewFile, 91);
                        decoded = decodeRgb565(previewFile);
                        if (decoded != null) rendered.recycle();
                        else decoded = rendered;
                    }
                    if (backdrop == null) {
                        Bitmap renderedBg = PhotoBackdrop.create(source, alignment,
                                PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                        saveJpegQuietly(renderedBg, backdropFile, 85);
                        backdrop = renderedBg;
                    }
                } finally {
                    source.recycle();
                }
            } catch (Exception ignored) {
                // Fall back to existing decoded preview below if available.
            }
        }
        if (decoded == null) return null;
        if (backdrop == null) {
            backdrop = PhotoBackdrop.create(decoded, null, decoded.getWidth(), decoded.getHeight());
        }
        PreviewBundle bundle = new PreviewBundle(decoded, backdrop);
        previewCache.put(key, bundle);
        return bundle;
    }

    void loadPreviewAsync(File previewFile, BooleanSupplier stillRelevant, Consumer<PreviewBundle> callback) {
        loadPreviewAsync(previewFile, null, null, null, stillRelevant, callback);
    }

    void loadPreviewAsync(ProjectStore.Snapshot snapshot, ProjectStore.Frame frame,
                          BooleanSupplier stillRelevant, Consumer<PreviewBundle> callback) {
        loadPreviewAsync(snapshot.previewFile(frame), snapshot.originalFile(frame),
                frame.pose(), snapshot.alignment(), stillRelevant, callback);
    }

    void loadPreviewAsync(File previewFile, File fallbackOriginal, PhotoEngine.Pose pose, PhotoEngine.Pose target,
                          BooleanSupplier stillRelevant, Consumer<PreviewBundle> callback) {
        String key = previewFile.getName();
        PreviewBundle cached = previewCache.get(key);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        InflightPreview entry = inflightActive.computeIfAbsent(key, k -> {
            InflightPreview created = new InflightPreview();
            created.waiters.add(stillRelevant);
            activeDecodePool.execute(() -> {
                try {
                    if (!created.hasActiveWaiter()) {
                        created.future.complete(null);
                        return;
                    }
                    created.future.complete(decodeAndCache(previewFile, fallbackOriginal, pose, target));
                } catch (Throwable error) {
                    created.future.complete(null);
                } finally {
                    inflightActive.remove(k, created);
                }
            });
            return created;
        });
        entry.waiters.add(stillRelevant);
        entry.future.whenComplete((bundle, error) -> main.post(() -> {
            if (stillRelevant.getAsBoolean()) callback.accept(bundle);
        }));
    }

    /**
     * Prefetches upcoming playback frames using a sliding target-window set rather than a global
     * generation counter, so frames still inside the upcoming window finish decoding instead of
     * cancelling themselves on each playback step.
     */
    void prefetch(ProjectStore.Snapshot snapshot, List<ProjectStore.Frame> frames, int startIndex, int count) {
        if (frames.isEmpty() || count <= 0) return;
        int total = frames.size();
        int limit = Math.min(count, total);
        LinkedHashSet<String> window = new LinkedHashSet<>(limit * 2);
        List<ProjectStore.Frame> targets = new ArrayList<>(limit);
        for (int offset = 1; offset <= limit; offset++) {
            int index = (startIndex + offset) % total;
            ProjectStore.Frame frame = frames.get(index);
            String key = snapshot.previewFile(frame).getName();
            if (window.add(key)) targets.add(frame);
        }
        prefetchWindow = Collections.unmodifiableSet(window);
        for (ProjectStore.Frame frame : targets) {
            File file = snapshot.previewFile(frame);
            String key = file.getName();
            if (previewCache.get(key) != null || inflightActive.containsKey(key) || !inflightPrefetch.add(key)) {
                continue;
            }
            File original = snapshot.originalFile(frame);
            PhotoEngine.Pose pose = frame.pose();
            PhotoEngine.Pose alignment = snapshot.alignment();
            prefetchPool.execute(() -> {
                try {
                    if (!shouldPrefetchKey(prefetchWindow, key) || previewCache.get(key) != null) return;
                    decodeAndCache(file, original, pose, alignment);
                } catch (Throwable ignored) {
                    // Best-effort speculative prefetch.
                } finally {
                    inflightPrefetch.remove(key);
                }
            });
        }
    }

    static boolean shouldPrefetchKey(Set<String> currentWindow, String key) {
        return currentWindow != null && currentWindow.contains(key);
    }

    void evictPreviews() {
        previewCache.evictAll();
        editorThumbCache.evictAll();
    }

    /**
     * Lazily regenerates missing derived previews and backdrops outward from startIndex in single-frame
     * chunks on prefetchPool, yielding to playback prefetch requests and stopping if the snapshot changes.
     */
    void warmMissingPreviewsAsync(ProjectStore.Snapshot snapshot, int startIndex) {
        if (snapshot == null || snapshot.frames().isEmpty()) return;
        int myGen = warmGeneration.incrementAndGet();
        List<ProjectStore.Frame> frames = snapshot.frames();
        int total = frames.size();
        int center = Math.max(0, Math.min(startIndex, total - 1));
        List<ProjectStore.Frame> order = new ArrayList<>(total);
        for (int radius = 0; radius < total; radius++) {
            int right = center + radius;
            if (right < total) order.add(frames.get(right));
            if (radius > 0) {
                int left = center - radius;
                if (left >= 0) order.add(frames.get(left));
            }
        }
        scheduleNextWarmChunk(snapshot, order, 0, myGen, snapshot.alignment());
    }

    private void scheduleNextWarmChunk(ProjectStore.Snapshot snapshot, List<ProjectStore.Frame> order,
                                       int index, int myGen, PhotoEngine.Pose alignment) {
        if (index >= order.size() || warmGeneration.get() != myGen || cachedSnapshot != snapshot) return;
        prefetchPool.execute(() -> {
            if (warmGeneration.get() != myGen || cachedSnapshot != snapshot) return;
            // Yield to active playback prefetch so scrubbing/playback never stalls behind baseplate rebuilds.
            if (!inflightPrefetch.isEmpty()) {
                main.postDelayed(() -> scheduleNextWarmChunk(snapshot, order, index, myGen, alignment), 25);
                return;
            }
            int next = index;
            while (next < order.size()) {
                if (warmGeneration.get() != myGen || cachedSnapshot != snapshot) return;
                ProjectStore.Frame frame = order.get(next++);
                File previewFile = snapshot.previewFile(frame);
                File backdropFile = snapshot.backdropFile(frame);
                if (!previewFile.isFile() || !backdropFile.isFile()) {
                    warmOneFrameOnDisk(snapshot, frame, alignment);
                    break;
                }
            }
            if (next < order.size() && warmGeneration.get() == myGen && cachedSnapshot == snapshot) {
                scheduleNextWarmChunk(snapshot, order, next, myGen, alignment);
            }
        });
    }

    private void warmOneFrameOnDisk(ProjectStore.Snapshot snapshot, ProjectStore.Frame frame,
                                    PhotoEngine.Pose alignment) {
        File previewFile = snapshot.previewFile(frame);
        File backdropFile = snapshot.backdropFile(frame);
        if (previewFile.isFile() && backdropFile.isFile()) return;
        File originalFile = snapshot.originalFile(frame);
        if (!originalFile.isFile()) return;
        try {
            Bitmap source = PhotoEngine.decode(originalFile, 2000);
            try {
                android.graphics.Matrix matrix = PhotoEngine.transform(frame.pose(), alignment,
                        source.getWidth(), source.getHeight(),
                        PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                if (!previewFile.isFile()) {
                    Bitmap rendered = PhotoEngine.render(source, matrix,
                            PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                    try {
                        saveJpegQuietly(rendered, previewFile, 91);
                    } finally {
                        rendered.recycle();
                    }
                }
                if (!backdropFile.isFile()) {
                    Bitmap renderedBg = PhotoBackdrop.create(source, matrix,
                            PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
                    try {
                        saveJpegQuietly(renderedBg, backdropFile, 85);
                    } finally {
                        renderedBg.recycle();
                    }
                }
            } finally {
                source.recycle();
            }
        } catch (Throwable ignored) {
            // Best-effort background warmup; foreground decode regenerates on demand if needed.
        }
    }

    List<PhotoEngine.DetectedFace> cachedDetections(ProjectStore.Frame frame, boolean hermes) {
        return detectionCache.get(detectionKey(frame, hermes));
    }

    void putDetections(ProjectStore.Frame frame, boolean hermes, List<PhotoEngine.DetectedFace> faces) {
        detectionCache.put(detectionKey(frame, hermes), List.copyOf(faces));
    }

    private static String detectionKey(ProjectStore.Frame frame, boolean hermes) {
        return frame.digest() + ":" + (hermes ? "h" : "l");
    }
}
