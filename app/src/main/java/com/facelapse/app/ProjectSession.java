package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Process-scoped coordinator providing a single serialized ProjectStore writer across Activity
 * instances, off-main-thread preview + backdrop decoding/prefetching, and face-detection caching.
 */
final class ProjectSession {
    record PreviewBundle(Bitmap preview, Bitmap backdrop) {}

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
    private final Set<String> inflightPrefetch = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final Set<String> activeStages = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicBoolean cacheCleaned = new AtomicBoolean(false);

    private volatile ProjectStore store;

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

    ExecutorService projectWriter() {
        return projectWriter;
    }

    ExecutorService decodePool() {
        return decodePool;
    }

    ExecutorService detectionPool() {
        return detectionPool;
    }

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

    void cleanupStaleCacheOnce(File cacheDir) {
        if (!cacheCleaned.compareAndSet(false, true)) return;
        decodePool.execute(() -> {
            File[] entries = cacheDir.listFiles();
            if (entries == null) return;
            for (File entry : entries) {
                String name = entry.getName();
                if (activeStages.contains(name)) continue;
                if (name.startsWith("import-") || name.startsWith("baseplate-")
                        || name.startsWith("backup-") || name.startsWith("facelapse-")) {
                    deleteRecursively(entry);
                }
            }
        });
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

    PreviewBundle loadPreviewSync(File previewFile) {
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
        PreviewBundle cached = previewCache.get(previewFile.getName());
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        decodePool.execute(() -> {
            PreviewBundle bundle = loadPreviewSync(previewFile);
            main.post(() -> callback.accept(bundle));
        });
    }

    void prefetch(ProjectStore projectStore, List<ProjectStore.Frame> frames, int startIndex, int count) {
        if (frames.isEmpty() || count <= 0) return;
        int total = frames.size();
        int limit = Math.min(count, total);
        for (int offset = 1; offset <= limit; offset++) {
            int index = (startIndex + offset) % total;
            File file = projectStore.preview(frames.get(index));
            String key = file.getName();
            if (previewCache.get(key) != null || !inflightPrefetch.add(key)) continue;
            decodePool.execute(() -> {
                try {
                    loadPreviewSync(file);
                } finally {
                    inflightPrefetch.remove(key);
                }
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
