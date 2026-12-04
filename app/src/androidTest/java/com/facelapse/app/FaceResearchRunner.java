package com.facelapse.app;

import android.app.Activity;
import android.app.Instrumentation;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.os.Bundle;
import android.view.MotionEvent;


import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class FaceResearchRunner extends Instrumentation {
    private String runId;
    private boolean fill;
    private String expectedMethod;
    private boolean checkSelection;
    private boolean selfTest;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        runId = arguments.getString("run");
        fill = "fill".equals(arguments.getString("alignment"));
        expectedMethod = arguments.getString("method");
        checkSelection = "true".equals(arguments.getString("checkSelection"));
        selfTest = "true".equals(arguments.getString("selfTest"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            if (selfTest) {
                verifyTimelinePan();
                verifyBatchShotAdvice();
                verifyIconBadge();
                verifyRuntimeStoreBackupAndMp4Export();
                result.putString("stream", "Facelapse runtime self-test passed (store, backup, all 4 MP4 presets)\n");
                finish(Activity.RESULT_OK, result);
                return;
            }
            if (runId == null || !runId.matches("[0-9a-f]{32}")) throw new IOException("Invalid run ID");
            if (checkSelection) {
                verifyTimelinePan();
                verifyBatchShotAdvice();
                verifyIconBadge();
            }
            evaluate(new File(getTargetContext().getCacheDir(), "face-research-" + runId), fill, checkSelection);
            result.putString("stream", "Face research complete\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("stream", "Face research failed: " + error + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private void verifyRuntimeStoreBackupAndMp4Export() throws Exception {
        File work = new File(getTargetContext().getCacheDir(), "selftest-" + java.util.UUID.randomUUID());
        if (!work.mkdirs()) throw new IOException("Couldn't create selftest directory");
        try {
            File storeDir = new File(work, "store");
            ProjectStore store = new ProjectStore(storeDir);
            File sample1 = new File(work, "sample1.jpg");
            File sample2 = new File(work, "sample2.jpg");
            writeSyntheticPhoto(sample1, 0xFF335577, 0xFFCC9966);
            writeSyntheticPhoto(sample2, 0xFF446655, 0xFFDDBB88);

            java.time.LocalDate d1 = java.time.LocalDate.of(2026, 10, 1);
            java.time.LocalDate d2 = java.time.LocalDate.of(2026, 10, 2);
            PhotoEngine.Pose pose = new PhotoEngine.Pose(0.35f, 0.42f, 0.65f, 0.42f, 0, 0, 0.9f, 10f, 0.75f, null);
            store.save(List.of(
                    new ProjectStore.Selection(ProjectStore.candidate(sample1, "s1.jpg", d1, pose), d1),
                    new ProjectStore.Selection(ProjectStore.candidate(sample2, "s2.jpg", d2, pose), d2)
            ), c -> {});

            // Verify delete + undo on Android storage
            ProjectStore.Frame first = store.snapshot().frames().get(0);
            store.deleteFrame(first);
            if (store.snapshot().frames().size() != 1) throw new IOException("Delete failed");
            store.undoLastChange();
            if (store.snapshot().frames().size() != 2) throw new IOException("Undo after delete failed");

            // Verify atomic setReferenceWithPose updates frame & baseplate together
            PhotoEngine.Pose upgraded = new PhotoEngine.Pose(0.36f, 0.41f, 0.64f, 0.41f, 0, 0, 0.9f, 10f, 0.75f, null);
            store.setReferenceWithPose(store.snapshot().frames().get(0), upgraded, c -> {}, () -> false);
            if (!store.snapshot().framed() || !upgraded.equals(store.snapshot().frames().get(0).pose())) {
                throw new IOException("Atomic baseplate pose upgrade failed");
            }
            store.undoLastChange();

            // Verify missing index with existing originals refuses to delete originals on Android
            File missingIdxDir = new File(work, "missing-idx");
            ProjectStore missingIdxStore = new ProjectStore(missingIdxDir);
            missingIdxStore.save(List.of(new ProjectStore.Selection(
                    ProjectStore.candidate(sample1, "m1.jpg", d1, pose), d1)), c -> {});
            File precious = missingIdxStore.snapshot().originalFile(missingIdxStore.snapshot().frames().get(0));
            new File(missingIdxDir, "timeline.json").delete();
            new File(missingIdxDir, "timeline.json.prev").delete();
            boolean rejected = false;
            try {
                new ProjectStore(missingIdxDir);
            } catch (IOException expected) {
                rejected = true;
            }
            if (!rejected || !precious.isFile()) {
                throw new IOException("Missing index check failed to preserve originals");
            }

            // Verify backup ZIP export + restore round-trip on Android
            File backupZip = new File(work, "backup.zip");
            try (var out = Files.newOutputStream(backupZip.toPath())) {
                ProjectBackup.exportBackup(store, TimelinePresentation.DEFAULT, out, c -> {}, () -> false);
            }
            File restoredDir = new File(work, "restored");
            ProjectStore restoredStore = new ProjectStore(restoredDir);
            try (var in = Files.newInputStream(backupZip.toPath())) {
                ProjectBackup.RestoreResult res = ProjectBackup.restoreBackup(
                        in, new File(work, "stage"), restoredStore, c -> {}, () -> false);
                if (res.snapshot().frames().size() != 2) throw new IOException("Backup restore count mismatch");
            }

            // Verify Hermes native landmarker: detect, detectWithBitmap (<= and > displayMaxSide), and HDR RGBA_F16
            if (PhotoEngine.usesHermes(getTargetContext())) {
                // Verify standard 8-bit JPEG decodes at full 32-bit ARGB_8888 (never downgraded to 16-bit RGB_565).
                Bitmap decodedCheck = PhotoEngine.decode(sample1, 1200);
                try {
                    if (decodedCheck.getConfig() != Bitmap.Config.ARGB_8888) {
                        throw new IOException("Expected ARGB_8888 decode for JPEG, got " + decodedCheck.getConfig());
                    }
                } finally {
                    decodedCheck.recycle();
                }

                try (PhotoEngine.Detector detector = PhotoEngine.detector(getTargetContext())) {
                    PhotoEngine.Detection det = PhotoEngine.detect(sample1, detector);
                    if (det == null) throw new IOException("Hermes detector returned null");

                    // Caller-owned bitmap must NOT be recycled by detectWithBitmap (900x1200 <= 1200 and > 540).
                    PhotoEngine.DetectionWithBitmap fullRes = PhotoEngine.detectWithBitmap(sample1, detector, 1200);
                    try {
                        if (fullRes.bitmap() == null || fullRes.bitmap().isRecycled()) {
                            throw new IOException("detectWithBitmap recycled <= displayMaxSide bitmap");
                        }
                        Bitmap cropCheck = Bitmap.createBitmap(fullRes.bitmap(), 0, 0, 100, 100);
                        cropCheck.recycle();
                    } finally {
                        if (fullRes.bitmap() != null && !fullRes.bitmap().isRecycled()) fullRes.bitmap().recycle();
                    }
                    PhotoEngine.DetectionWithBitmap scaledRes = PhotoEngine.detectWithBitmap(sample1, detector, 540);
                    try {
                        if (scaledRes.bitmap() == null || scaledRes.bitmap().isRecycled()) {
                            throw new IOException("detectWithBitmap recycled > displayMaxSide bitmap");
                        }
                    } finally {
                        if (scaledRes.bitmap() != null && !scaledRes.bitmap().isRecycled()) scaledRes.bitmap().recycle();
                    }

                    // 10-bit HDR RGBA_F16 bitmap must convert safely without UnsupportedOperationException.
                    Bitmap hdr = Bitmap.createBitmap(320, 420, Bitmap.Config.RGBA_F16);
                    try {
                        hdr.eraseColor(0xFF335577);
                        try (var landmarker = HermesAlignment.detector(getTargetContext())) {
                            PhotoEngine.Detection hdrDet = HermesAlignment.detect(hdr, landmarker);
                            if (hdrDet == null || hdr.isRecycled()) {
                                throw new IOException("HDR RGBA_F16 detection failed or recycled caller bitmap");
                            }
                        }
                    } finally {
                        if (!hdr.isRecycled()) hdr.recycle();
                    }
                }
            }

            // Verify persisted uncropped backdrop sidecar (-bg.jpg) exists alongside preview JPEG
            ProjectStore.Snapshot snapForBg = restoredStore.snapshot();
            File bgSidecar = snapForBg.backdropFile(snapForBg.frames().get(0));
            if (!bgSidecar.isFile() || bgSidecar.length() < 200) {
                throw new IOException("Expected persisted backdrop sidecar " + bgSidecar.getName());
            }

            // Verify baseplate CropAdjust parity via real Android Matrix.setPolyToPoly:
            // both the adjusted baseplate itself and any other frame must land their eyes on targetEyes(baseplate).
            PhotoEngine.Pose rawBase = PhotoEngine.defaultManualPose(0.75f);
            PhotoEngine.Pose adjBase = PhotoEngine.adjustPose(rawBase, 0.08f, -0.05f, 1.15f, 7.5f);
            PhotoEngine.Pose otherPose = new PhotoEngine.Pose(0.30f, 0.38f, 0.66f, 0.44f, 0, 0, 0.9f, 10f, 0.75f, null);
            float[] expectedTarget = PhotoEngine.targetEyes(adjBase, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
            float[] baseMapped = {adjBase.leftX() * 900f, adjBase.leftY() * 1200f,
                    adjBase.rightX() * 900f, adjBase.rightY() * 1200f};
            PhotoEngine.transform(adjBase, adjBase, 900f, 1200f, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT)
                    .mapPoints(baseMapped);
            float[] otherMapped = {otherPose.leftX() * 900f, otherPose.leftY() * 1200f,
                    otherPose.rightX() * 900f, otherPose.rightY() * 1200f};
            PhotoEngine.transform(otherPose, adjBase, 900f, 1200f, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT)
                    .mapPoints(otherMapped);
            for (int k = 0; k < 4; k++) {
                if (Math.abs(baseMapped[k] - expectedTarget[k]) > 0.25f
                        || Math.abs(otherMapped[k] - expectedTarget[k]) > 0.25f) {
                    throw new IOException("Baseplate CropAdjust targetEyes parity mismatch at coord " + k);
                }
            }

            // Verify 14-point central-face Procrustes alignment loads cleanly into Android Matrix with zero shear
            List<Float> refAnchors = new ArrayList<>(HermesAlignment.COORDINATE_COUNT);
            for (int i = 0; i < HermesAlignment.COORDINATE_COUNT / 2; i++) {
                double angle = i * (2 * Math.PI / (HermesAlignment.COORDINATE_COUNT / 2.0));
                refAnchors.add((float) (0.50 + 0.14 * Math.cos(angle)));
                refAnchors.add((float) (0.48 + 0.14 * Math.sin(angle)));
            }
            PhotoEngine.Pose procrustesRef = new PhotoEngine.Pose(0.36f, 0.42f, 0.64f, 0.42f, 0, 0, 0.9f, 10f, 0.75f, refAnchors);
            float[] mVals = new float[9];
            PhotoEngine.transform(procrustesRef, procrustesRef, 900f, 1200f,
                    PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT).getValues(mVals);
            if (Math.abs(mVals[0] - mVals[4]) > 1e-4f || Math.abs(mVals[1] + mVals[3]) > 1e-4f) {
                throw new IOException("14-point Procrustes matrix is not a pure similarity");
            }

            // Verify rotated-photo WYSIWYG clipping parity (blurred backdrop fills corners, no black triangles)
            PhotoEngine.Pose tiltedPose = new PhotoEngine.Pose(0.32f, 0.36f, 0.68f, 0.48f, 0, 0, 0.9f, 10f, 0.75f, null);
            for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
                TimelinePresentation pres = new TimelinePresentation(framing, 6, new TimelineFraming(100, 0, 0));
                Bitmap exported = PhotoEngine.renderTimeline(sample1, tiltedPose, null, pres,
                        framing.width / 2, framing.height / 2, 1200);
                try {
                    int corner = exported.getPixel(4, 4);
                    if ((corner & 0x00FFFFFF) == 0) {
                        throw new IOException("Exported rotated frame left pure black corner for " + framing.name());
                    }
                } finally {
                    exported.recycle();
                }
            }

            // Verify real MediaCodec + EGL MP4 export on ALL FOUR aspect ratio presets
            List<ProjectStore.Frame> frames = restoredStore.snapshot().frames();
            for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
                File mp4 = new File(work, "export-" + framing.name().toLowerCase(Locale.ROOT) + ".mp4");
                TimelinePresentation pres = new TimelinePresentation(framing, 6, new TimelineFraming(140, 5, -5));
                VideoExporter.export(restoredStore, frames, pres, mp4, c -> {}, () -> false);
                if (!mp4.isFile() || mp4.length() < 1024) {
                    throw new IOException("Export produced empty MP4 for " + framing.name());
                }
                android.media.MediaExtractor extractor = new android.media.MediaExtractor();
                try {
                    extractor.setDataSource(mp4.getAbsolutePath());
                    boolean foundVideo = false;
                    for (int t = 0; t < extractor.getTrackCount(); t++) {
                        android.media.MediaFormat format = extractor.getTrackFormat(t);
                        String mime = format.getString(android.media.MediaFormat.KEY_MIME);
                        if (mime != null && mime.startsWith("video/")) {
                            int w = format.getInteger(android.media.MediaFormat.KEY_WIDTH);
                            int h = format.getInteger(android.media.MediaFormat.KEY_HEIGHT);
                            long durationUs = format.getLong(android.media.MediaFormat.KEY_DURATION);
                            if (w != framing.width || h != framing.height || durationUs <= 0) {
                                throw new IOException("Unexpected MP4 format for " + framing.name()
                                        + ": " + w + "x" + h + " dur=" + durationUs);
                            }
                            extractor.selectTrack(t);
                            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(256 * 1024);
                            if (extractor.readSampleData(buf, 0) <= 0) {
                                throw new IOException("MP4 has no video samples for " + framing.name());
                            }
                            foundVideo = true;
                            break;
                        }
                    }
                    if (!foundVideo) throw new IOException("No video track in MP4 for " + framing.name());
                } finally {
                    extractor.release();
                }
            }
        } finally {
            ProjectSession.deleteRecursively(work);
        }
    }

    private static void writeSyntheticPhoto(File file, int bgColor, int fgColor) throws IOException {
        Bitmap bmp = Bitmap.createBitmap(900, 1200, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bmp);
            canvas.drawColor(bgColor);
            android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            p.setColor(fgColor);
            canvas.drawCircle(450, 520, 220, p);
            try (var out = Files.newOutputStream(file.toPath())) {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    throw new IOException("Synthetic JPEG compression failed");
                }
            }
        } finally {
            bmp.recycle();
        }
    }

    private void evaluate(File directory, boolean fill, boolean checkSelection) throws Exception {
        File baseplate = new File(directory, "baseplate.jpg");
        File source = new File(directory, "archive.zip");
        File photo = new File(directory, "photo.image");
        File marks = new File(directory, "faces.json");
        JSONObject selections = marks.isFile() ? new JSONObject(read(marks)) : new JSONObject();
        int width = PhotoEngine.PREVIEW_WIDTH;
        int height = PhotoEngine.PREVIEW_HEIGHT;

        try (PhotoEngine.Detector detector = PhotoEngine.detector(getTargetContext());
             ZipInputStream input = new ZipInputStream(Files.newInputStream(source.toPath()));
             ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(
                     new File(directory, "results.zip").toPath()))) {
            PhotoEngine.Detection reference = PhotoEngine.detect(baseplate, detector);
            PhotoEngine.Pose target = reference.baselinePose();
            if (target == null) throw new IOException("Baseplate cannot align: " + reference.fallback());
            String method = target.anchors() == null ? "mlkit" : "hermes";
            if (expectedMethod != null && !expectedMethod.equals(method)) {
                throw new IOException("Requested " + expectedMethod + " but the build used " + method);
            }
            PhotoEngine.DetectedFace referenceFace = reference.faces().get(0);
            float aspect = target.widthOverHeight();
            Matrix targetTransform = PhotoEngine.transform(target, target, aspect, 1, width, height);
            float[] targetNose = project(referenceFace.nose(), targetTransform, aspect, 1);
            float[] targetMouth = project(referenceFace.mouth(), targetTransform, aspect, 1);
            float[] eyes = PhotoEngine.targetEyes(target, width, height);
            double eyeSpan = Math.hypot(eyes[2] - eyes[0], eyes[3] - eyes[1]);

            JSONArray alignment = new JSONArray();
            Map<String, PhotoEngine.Choice> scores = new LinkedHashMap<>();
            boolean selectionChecked = false;
            ZipEntry entry;
            int sequence = 0;
            while ((entry = input.getNextEntry()) != null) {
                String name = new File(entry.getName()).getName();
                if (entry.isDirectory() || entry.getName().startsWith("__MACOSX/") || name.startsWith(".")
                        || !name.toLowerCase(Locale.ROOT).matches(".+\\.(jpe?g|png|heic|heif|webp|avif|bmp)")) continue;
                try (var file = Files.newOutputStream(photo.toPath())) {
                    byte[] buffer = new byte[64 * 1024];
                    int size;
                    long total = 0;
                    while ((size = input.read(buffer)) != -1) {
                        total += size;
                        if (total > 64L * 1024 * 1024) throw new IOException("Archive image exceeds 64 MiB");
                        file.write(buffer, 0, size);
                    }
                }
                JSONObject row = new JSONObject().put("entry", entry.getName()).put("sequence", ++sequence);
                alignment.put(row);
                if (scores.containsKey(entry.getName())) throw new IOException("Duplicate archive entry");
                scores.put(entry.getName(), null);
                PhotoEngine.Detection detection;
                try {
                    detection = PhotoEngine.detect(photo, detector);
                } catch (IOException error) {
                    row.put("fallback", "decode_error");
                    continue;
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
                    row.put("fallback", "detector_error");
                    continue;
                }
                PhotoEngine.Pose baselinePose = detection.baselinePose();
                PhotoEngine.Choice score = PhotoEngine.score(photo, baselinePose, target, target);
                scores.put(entry.getName(), score);
                if (score.weighted()) {
                    row.put("hermes_score", score.score());
                    List<HermesAlignment.RegionError> details = new ArrayList<>();
                    double total = HermesAlignment.residual(baselinePose, target, details);
                    JSONArray regions = new JSONArray();
                    for (var region : details) {
                        regions.put(new JSONObject().put("name", region.name()).put("weight", region.weight())
                                .put("mean_error", region.meanError()).put("contribution", region.contribution()));
                    }
                    row.put("hermes_error", total).put("hermes_regions", regions);
                }
                List<PhotoEngine.DetectedFace> selectable = PhotoEngine.selectableFaces(detection);
                PhotoEngine.DetectedFace face = baselinePose == null ? null : detection.faces().get(0);
                JSONArray boxes = new JSONArray();
                for (PhotoEngine.DetectedFace option : selectable) {
                    JSONArray box = new JSONArray();
                    for (float coordinate : option.bounds()) box.put(coordinate);
                    boxes.put(box);
                }
                row.put("detected_faces", detection.faces().size()).put("selectable_faces", selectable.size())
                        .put("face_boxes_left_to_right", boxes)
                        .put("baseline_fallback", detection.fallback() == null ? JSONObject.NULL : detection.fallback());
                boolean manual = selections.has(entry.getName());
                if (manual) {
                    Object value = selections.remove(entry.getName());
                    if (!(value instanceof Integer index) || index < 1 || index > selectable.size()) {
                        throw new IOException("Invalid selectable face number at image " + sequence);
                    }
                    face = selectable.get(index - 1);
                    row.put("manual_face", index);
                }
                PhotoEngine.Pose pose = face == null ? null : face.pose();
                row.put("fallback", pose == null ? detection.fallback() : JSONObject.NULL);
                if (checkSelection && !selectionChecked && detection.faces().size() > 1 && !selectable.isEmpty()) {
                    verifySelection(directory, photo, selectable, baseplate, target);
                    selectionChecked = true;
                }
                Bitmap sourceImage = PhotoEngine.decode(photo, 2000);
                try {
                    int sw = sourceImage.getWidth();
                    int sh = sourceImage.getHeight();
                    Matrix transform = PhotoEngine.transform(pose, target, sw, sh, width, height);
                    float zoom = fill ? PhotoEngine.fillCrop(transform, pose, sw, sh, width, height) : 1;
                    row.put("crop_coverage", coverage(transform, sw, sh, width, height));
                    if (face != null) {
                        row.put("extra_zoom_factor", zoom);
                        recordDrift(row, "nose", project(face.nose(), transform, sw, sh), targetNose, eyeSpan);
                        recordDrift(row, "mouth", project(face.mouth(), transform, sw, sh), targetMouth, eyeSpan);
                    }
                    Bitmap rendered = PhotoEngine.render(sourceImage, transform, width, height);
                    try {
                        output.putNextEntry(new ZipEntry(String.format(Locale.ROOT, "frames/%06d.jpg", sequence)));
                        if (!rendered.compress(Bitmap.CompressFormat.JPEG, 92, output)) {
                            throw new IOException("Preview encoding failed");
                        }
                        output.closeEntry();
                    } finally {
                        rendered.recycle();
                    }
                } finally {
                    sourceImage.recycle();
                }
            }
            if (alignment.length() == 0) throw new IOException("Archive has no images");
            if (selections.length() > 0) throw new IOException("Some face selections have no readable image");
            if (checkSelection && !selectionChecked) throw new IOException("No selectable multi-face photo for store check");
            File labels = new File(directory, "batches.json");
            JSONArray ranking = labels.isFile() ? rank(new JSONArray(read(labels)), scores) : new JSONArray();
            writeJson(output, "alignment.json", alignment);
            writeJson(output, "ranking.json", ranking);
        } finally {
            Files.deleteIfExists(photo.toPath());
        }
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private void verifyIconBadge() throws IOException {
        var badge = getTargetContext().getDrawable(R.drawable.ic_facelapse_badge);
        Bitmap rendered = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888);
        try {
            badge.setBounds(0, 0, 72, 72);
            badge.draw(new Canvas(rendered));
            if (rendered.getPixel(0, 0) != 0 || rendered.getPixel(71, 71) != 0
                    || rendered.getPixel(36, 5) != 0xFF243C39
                    || rendered.getPixel(19, 38) != 0xFFB7EBD5) {
                throw new IOException(String.format("Round badge corners, background and frame: %08x %08x %08x %08x",
                        rendered.getPixel(0, 0), rendered.getPixel(71, 71),
                        rendered.getPixel(36, 5), rendered.getPixel(19, 38)));
            }
        } finally {
            rendered.recycle();
        }
    }

    private static void verifyBatchShotAdvice() throws IOException {
        String history = "[]";
        if (BatchShotAdvice.suggest(history) != 4
                || BatchShotAdvice.suggest("[1,2]") != 4
                || BatchShotAdvice.suggest("[1,2,2,3,9]") != 3
                || BatchShotAdvice.suggest("[1,1,1]") != 2
                || BatchShotAdvice.suggest("[14,14,14]") != 14
                || BatchShotAdvice.suggest("[32,32,32]") != 24) {
            throw new IOException("Unexpected batch shot suggestion");
        }
        for (int i = 0; i < 20; i++) history = BatchShotAdvice.record(history, 9);
        for (int i = 0; i < 20; i++) history = BatchShotAdvice.record(history, 3);
        if (BatchShotAdvice.suggest(history) != 3) {
            throw new IOException("Older picks should roll out of batch advice");
        }
    }

    private void verifyTimelinePan() throws IOException {
        int[] offset = new int[2];
        runOnMainSync(() -> {
            var preview = new TimelinePreview(getTargetContext());
            Bitmap image = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888);
            Bitmap surface = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888);
            try {
                preview.layout(0, 0, 300, 400);
                preview.setPhoto(image, null, null);
                preview.setPresentation(new TimelinePresentation(VideoExporter.Framing.PORTRAIT, 6,
                        new TimelineFraming(400, 10, -5)));
                preview.draw(new Canvas(surface));
                preview.setPanEnabled(true);
                preview.setPanListener((x, y) -> { offset[0] = x; offset[1] = y; });
                timelineTouch(preview, MotionEvent.ACTION_DOWN, 150, 200);
                timelineTouch(preview, MotionEvent.ACTION_MOVE, 210, 160);
                timelineTouch(preview, MotionEvent.ACTION_UP, 210, 160);
            } finally {
                surface.recycle();
                image.recycle();
            }
        });
        if (offset[0] != 30 || offset[1] != -15 || new TimelineFraming(401, 0, 0).zoom() != 400) {
            throw new IOException("Timeline drag or 400% zoom limit failed");
        }
    }

    private static void timelineTouch(TimelinePreview preview, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(0, 1, action, x, y, 0);
        try {
            preview.onTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private static void verifySelection(File directory, File photo, List<PhotoEngine.DetectedFace> selectable,
                                        File baseplate, PhotoEngine.Pose target) throws Exception {
        File storage = new File(directory, "selection-check");
        if (!storage.mkdir()) throw new IOException("Could not create temporary selection check");
        ProjectStore store = new ProjectStore(storage);
        var day = java.time.LocalDate.of(2000, 1, 1);
        var candidate = ProjectStore.candidate(photo, "", day, null);
        store.save(List.of(new ProjectStore.Selection(candidate, day)), count -> {});
        ProjectStore.Frame before = store.snapshot().frames().get(0);
        byte[] centered = Files.readAllBytes(store.preview(before).toPath());
        int faceIndex = selectable.size() - 1;
        PhotoEngine.Pose expected = selectable.get(faceIndex).pose();
        var olderPose = new PhotoEngine.Pose(expected.leftX() + 0.002f, expected.leftY(),
                expected.rightX() + 0.002f, expected.rightY(), 0, 0, 1, 0,
                expected.widthOverHeight(), null);
        if (PhotoEngine.activeFaceIndex(expected, selectable) != faceIndex
                || PhotoEngine.activeFaceIndex(olderPose, selectable) != faceIndex
                || PhotoEngine.activeFaceIndex(null, selectable) != -1) {
            throw new IOException("The editor must identify both saved and legacy face choices");
        }
        store.selectFace(before, expected);
        ProjectStore.Frame after = store.snapshot().frames().get(0);
        if (java.util.Arrays.equals(centered, Files.readAllBytes(store.preview(after).toPath()))) {
            throw new IOException("Face selection should update the centered crop");
        }
        var reference = ProjectStore.candidate(baseplate, "", null, target);
        store.setReference(reference, count -> {});
        store = new ProjectStore(storage);
        ProjectStore.Frame reloaded = store.snapshot().frames().get(0);
        if (!expected.equals(reloaded.pose()) || !target.equals(store.alignment())
                || !store.preview(reloaded).isFile()) {
            throw new IOException("Face selection should survive baseplate changes and store reload");
        }

        TimelineFraming view = new TimelineFraming(70, 12, -8);
        var presentation = new TimelinePresentation(VideoExporter.Framing.PORTRAIT, 6, view);
        Matrix matrix = new Matrix();
        presentation.mapAlignedFrame(matrix, 540, 720, 600, 800, null);
        float[] center = {270, 360};
        matrix.mapPoints(center);
        if (Math.abs(center[0] - 372) > 0.001 || Math.abs(center[1] - 336) > 0.001) {
            throw new IOException("Timeline zoom should keep the center fixed before applying the offset");
        }
        PointF focus = new PointF(180, 300);
        new TimelinePresentation(VideoExporter.Framing.PORTRAIT, 6, new TimelineFraming(400, 0, 0))
                .mapAlignedFrame(matrix, 540, 720, 540, 720, focus);
        float[] face = {focus.x, focus.y};
        matrix.mapPoints(face);
        if (Math.abs(face[0] - 247.5) > 0.001 || Math.abs(face[1] - 345) > 0.001) {
            throw new IOException("Zoom should pull the face toward the center of the frame");
        }
        TimelinePresentation.DEFAULT.mapAlignedFrame(matrix, 540, 720, 540, 720, focus);
        face[0] = focus.x;
        face[1] = focus.y;
        matrix.mapPoints(face);
        if (face[0] != focus.x || face[1] != focus.y) {
            throw new IOException("The face focus should leave the 100% crop unchanged");
        }
        Bitmap adjusted = PhotoEngine.renderTimeline(store.original(reloaded), reloaded.pose(), target,
                presentation, 2000);
        Bitmap initial = PhotoEngine.renderTimeline(store.original(reloaded), reloaded.pose(), target,
                TimelinePresentation.DEFAULT, 2000);
        try {
            if (adjusted.sameAs(initial)) throw new IOException("Export should render the adjusted framing");
        } finally {
            adjusted.recycle();
            initial.recycle();
        }
    }

    private static JSONArray rank(JSONArray batches, Map<String, PhotoEngine.Choice> scores) throws Exception {
        JSONArray result = new JSONArray();
        var seen = new HashSet<String>();
        for (int index = 0; index < batches.length(); index++) {
            JSONObject batch = batches.getJSONObject(index);
            String preferred = batch.getString("preferred");
            JSONArray entries = batch.getJSONArray("entries");
            List<String> ranked = new ArrayList<>();
            for (int i = 0; i < entries.length(); i++) {
                String entry = entries.getString(i);
                if (!scores.containsKey(entry) || !seen.add(entry)) {
                    throw new IOException("Unknown or repeated entry in batch " + (index + 1));
                }
                ranked.add(entry);
            }
            if (ranked.size() < 2 || !ranked.contains(preferred)) {
                throw new IOException("Batch " + (index + 1) + " needs two or more entries and a preferred pick");
            }
            boolean complete = ranked.stream().allMatch(entry -> scores.get(entry) != null);
            JSONObject row = new JSONObject().put("batch", index + 1).put("candidates", ranked.size())
                    .put("measurable", complete);
            if (complete) {
                var marked = new HashSet<>(ranked);
                ranked = new ArrayList<>(scores.keySet());
                ranked.removeIf(entry -> !marked.contains(entry));
                ranked.sort(PhotoEngine.bestFirst(entry -> scores.get(entry).score()));
                PhotoEngine.Choice first = scores.get(ranked.get(0));
                PhotoEngine.Choice second = scores.get(ranked.get(1));
                double gap = first.score() - second.score();
                row.put("winner", ranked.get(0)).put("preferred_rank", ranked.indexOf(preferred) + 1)
                        .put("score_gap", gap).put("agrees", ranked.get(0).equals(preferred))
                        .put("top_tied", gap == 0)
                        .put("close_winner_confirmation", PhotoEngine.needsWinnerConfirmation(first, second))
                        .put("winner_has_quality_cue", first.cue() != null);
            }
            result.put(row);
        }
        return result;
    }

    private static double coverage(Matrix transform, int sourceWidth, int sourceHeight, int width, int height) {
        Matrix inverse = new Matrix();
        if (!transform.invert(inverse)) return 0;
        int inside = 0;
        int grid = 64;
        float[] point = new float[2];
        for (int y = 0; y < grid; y++) {
            for (int x = 0; x < grid; x++) {
                point[0] = width * (x + 0.5f) / grid;
                point[1] = height * (y + 0.5f) / grid;
                inverse.mapPoints(point);
                if (point[0] >= 0 && point[0] < sourceWidth && point[1] >= 0 && point[1] < sourceHeight) inside++;
            }
        }
        return inside / (double) (grid * grid);
    }

    private static float[] project(float[] normalized, Matrix transform, float width, float height) {
        if (normalized == null) return null;
        float[] point = {normalized[0] * width, normalized[1] * height};
        transform.mapPoints(point);
        return point;
    }

    private static void recordDrift(JSONObject row, String name, float[] point, float[] reference, double span)
            throws Exception {
        if (point != null && reference != null) {
            row.put(name + "_offset", Math.hypot(point[0] - reference[0], point[1] - reference[1]) / span);
            row.put(name + "_x", (point[0] - reference[0]) / span);
            row.put(name + "_y", (point[1] - reference[1]) / span);
        }
    }

    private static void writeJson(ZipOutputStream output, String name, JSONArray rows) throws Exception {
        output.putNextEntry(new ZipEntry(name));
        output.write(rows.toString().getBytes(StandardCharsets.UTF_8));
        output.closeEntry();
    }
}
