package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;

import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.ToDoubleFunction;

final class PhotoEngine {
    static final int PREVIEW_WIDTH = 540;
    static final int PREVIEW_HEIGHT = 720;
    static final double HERMES_CLOSE_WINNER_MARGIN = 0.015;
    static final double MAX_HERMES_RESIDUAL = 0.22;
    static final float MAX_HEAD_TURN_DEG = 22f;
    static final float MAX_HEAD_TILT_DEG = 20f;
    static final float MIN_HERMES_COVERAGE = 0.90f;
    static final float MIN_HERMES_OPENNESS = 0.30f;
    static final float MIN_HERMES_SHARPNESS = 2.2f;
    private static final int SHARPNESS_ROI_WIDTH = 160;

    /** User-controlled framing offset stored separately from detected landmarks so mesh ranking stays intact. */
    record CropAdjust(float dx, float dy, float scale, float tiltDeg) {
        static final CropAdjust NONE = new CropAdjust(0f, 0f, 1f, 0f);

        CropAdjust {
            dx = Float.isFinite(dx) ? Math.max(-0.5f, Math.min(0.5f, dx)) : 0f;
            dy = Float.isFinite(dy) ? Math.max(-0.5f, Math.min(0.5f, dy)) : 0f;
            scale = Float.isFinite(scale) ? Math.max(0.5f, Math.min(2.0f, scale)) : 1f;
            tiltDeg = Float.isFinite(tiltDeg) ? Math.max(-45f, Math.min(45f, tiltDeg)) : 0f;
        }

        boolean isNone() {
            return Math.abs(dx) < 1e-5f && Math.abs(dy) < 1e-5f
                    && Math.abs(scale - 1f) < 1e-5f && Math.abs(tiltDeg) < 1e-4f;
        }

        JSONObject toJson() throws JSONException {
            return new JSONObject().put("dx", dx).put("dy", dy).put("scale", scale).put("tilt", tiltDeg);
        }

        static CropAdjust fromJson(JSONObject json) {
            if (json == null) return NONE;
            CropAdjust parsed = new CropAdjust(
                    (float) json.optDouble("dx", 0.0),
                    (float) json.optDouble("dy", 0.0),
                    (float) json.optDouble("scale", 1.0),
                    (float) json.optDouble("tilt", 0.0));
            return parsed.isNone() ? NONE : parsed;
        }
    }

    record Pose(float leftX, float leftY, float rightX, float rightY, float yaw, float pitch,
                float openness, float sharpness, float widthOverHeight, List<Float> anchors,
                CropAdjust cropAdjust) {
        Pose {
            cropAdjust = (cropAdjust == null || cropAdjust.isNone()) ? CropAdjust.NONE : cropAdjust;
        }

        Pose(float leftX, float leftY, float rightX, float rightY, float yaw, float pitch,
             float openness, float sharpness, float widthOverHeight, List<Float> anchors) {
            this(leftX, leftY, rightX, rightY, yaw, pitch, openness, sharpness, widthOverHeight, anchors, CropAdjust.NONE);
        }

        JSONObject toJson() throws JSONException {
            JSONObject json = new JSONObject().put("lx", leftX).put("ly", leftY).put("rx", rightX)
                    .put("ry", rightY).put("yaw", yaw).put("pitch", pitch)
                    .put("open", openness).put("sharp", sharpness).put("aspect", widthOverHeight);
            if (anchors != null) json.put("anchors", new JSONArray(anchors));
            if (cropAdjust != null && !cropAdjust.isNone()) json.put("adjust", cropAdjust.toJson());
            return json;
        }

        static Pose fromJson(JSONObject json) throws JSONException {
            if (json == null) return null;
            float lx = (float) json.getDouble("lx");
            float ly = (float) json.getDouble("ly");
            float rx = (float) json.getDouble("rx");
            float ry = (float) json.getDouble("ry");
            float yaw = (float) json.getDouble("yaw");
            float pitch = (float) json.getDouble("pitch");
            float open = (float) json.getDouble("open");
            float sharp = (float) json.getDouble("sharp");
            float aspect = (float) json.getDouble("aspect");
            if (!Float.isFinite(lx) || !Float.isFinite(ly) || !Float.isFinite(rx) || !Float.isFinite(ry)
                    || !Float.isFinite(aspect) || aspect <= 0f
                    || Math.hypot((rx - lx) * aspect, ry - ly) <= 1e-6) {
                throw new JSONException("Invalid pose coordinates in saved metadata.");
            }
            List<Float> anchors = null;
            JSONArray serialized = json.optJSONArray("anchors");
            if (serialized != null && serialized.length() == HermesAlignment.COORDINATE_COUNT) {
                List<Float> coordinates = new ArrayList<>();
                boolean valid = true;
                for (int i = 0; i < serialized.length(); i++) {
                    float v = (float) serialized.getDouble(i);
                    if (!Float.isFinite(v)) {
                        valid = false;
                        break;
                    }
                    coordinates.add(v);
                }
                if (valid) anchors = List.copyOf(coordinates);
            }
            CropAdjust adjust = CropAdjust.fromJson(json.optJSONObject("adjust"));
            return new Pose(lx, ly, rx, ry, Float.isFinite(yaw) ? yaw : 0f,
                    Float.isFinite(pitch) ? pitch : 0f,
                    Float.isFinite(open) ? open : 1f,
                    Float.isFinite(sharp) ? sharp : 0f,
                    aspect, anchors, adjust);
        }
    }

    record Choice(File file, Pose pose, String cue, double score, boolean weighted,
                  boolean unreferenced, boolean needsBaseplateUpgrade) {
        Choice(File file, Pose pose, String cue, double score) {
            this(file, pose, cue, score, false, false, false);
        }

        Choice(File file, Pose pose, String cue, double score, boolean weighted) {
            this(file, pose, cue, score, weighted, false, false);
        }
    }

    static Bitmap decode(File file, int maxSide) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            // Keep 8-bit JPEGs at full 32-bit ARGB_8888 (never RGB_565) and map wide-gamut/HDR to sRGB.
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB));
            int largest = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
            if (largest > maxSide) {
                double scale = (double) maxSide / largest;
                decoder.setTargetSize(Math.max(1, (int) Math.round(info.getSize().getWidth() * scale)),
                        Math.max(1, (int) Math.round(info.getSize().getHeight() * scale)));
            }
        });
    }

    record DetectedFace(Pose pose, float[] bounds, float[] nose, float[] mouth) {}

    record Detection(List<DetectedFace> faces, String fallback) {
        Pose baselinePose() {
            if (fallback != null) return null;
            for (DetectedFace face : faces) {
                if (face.pose() != null) return face.pose();
            }
            return null;
        }
    }

    record DetectionWithBitmap(Detection detection, Bitmap bitmap) {}

    static List<DetectedFace> selectableFaces(Detection detection) {
        return detection.faces().stream().filter(face -> face.pose() != null)
                .sorted(Comparator.comparingDouble(face -> face.bounds()[0]))
                .collect(java.util.stream.Collectors.toList());
    }

    static int activeFaceIndex(Pose saved, List<DetectedFace> faces) {
        if (saved == null) return -1;
        float aspect = saved.widthOverHeight();
        double span = Math.hypot((saved.rightX() - saved.leftX()) * aspect, saved.rightY() - saved.leftY());
        double bestDistance = span * 0.35;
        int best = -1;
        for (int i = 0; i < faces.size(); i++) {
            Pose candidate = faces.get(i).pose();
            if (saved.equals(candidate)) return i;
            double left = Math.hypot((candidate.leftX() - saved.leftX()) * aspect,
                    candidate.leftY() - saved.leftY());
            double right = Math.hypot((candidate.rightX() - saved.rightX()) * aspect,
                    candidate.rightY() - saved.rightY());
            double mean = (left + right) / 2;
            if (mean < bestDistance) {
                bestDistance = mean;
                best = i;
            }
        }
        return best;
    }

    // Older projects may have a saved face that the current detector misses.
    static DetectedFace savedFace(Pose pose) {
        float x = (pose.leftX() + pose.rightX()) / 2;
        float y = (pose.leftY() + pose.rightY()) / 2;
        float span = (float) Math.hypot((pose.rightX() - pose.leftX()) * pose.widthOverHeight(),
                pose.rightY() - pose.leftY());
        float halfWidth = span / pose.widthOverHeight();
        return new DetectedFace(pose, new float[]{x - halfWidth, y - span * 0.75f,
                x + halfWidth, y + span * 1.4f}, null, null);
    }

    static Pose analyze(File file, Detector detector) throws Exception {
        return detect(file, detector).baselinePose();
    }

    static Detection detect(File file, Detector detector) throws Exception {
        Bitmap bitmap = decode(file, detector.hermes == null ? 1100 : 2000);
        try {
            return detectBitmap(bitmap, detector);
        } finally {
            bitmap.recycle();
        }
    }

    static DetectionWithBitmap detectWithBitmap(File file, Detector detector, int displayMaxSide) throws Exception {
        int decodeLimit = detector.hermes == null ? Math.max(1100, displayMaxSide) : Math.max(2000, displayMaxSide);
        Bitmap bitmap = decode(file, decodeLimit);
        try {
            Detection detection = detectBitmap(bitmap, detector);
            Bitmap display = bitmap;
            int largest = Math.max(bitmap.getWidth(), bitmap.getHeight());
            if (largest > displayMaxSide) {
                double scale = (double) displayMaxSide / largest;
                int tw = Math.max(1, (int) Math.round(bitmap.getWidth() * scale));
                int th = Math.max(1, (int) Math.round(bitmap.getHeight() * scale));
                display = Bitmap.createScaledBitmap(bitmap, tw, th, true);
                if (display != bitmap) bitmap.recycle();
            }
            return new DetectionWithBitmap(detection, display);
        } catch (Exception error) {
            bitmap.recycle();
            throw error;
        }
    }

    private static Detection detectBitmap(Bitmap bitmap, Detector detector) throws Exception {
        if (detector.hermes != null) return HermesAlignment.detect(bitmap, detector.hermes);
        if (detector.legacy != null) return detector.legacy.detect(bitmap);
        throw new IOException("No face detector is available in this build.");
    }

    static final class Detector implements AutoCloseable {
        private final LegacyFaceDetector legacy;
        private final FaceLandmarker hermes;

        private Detector(LegacyFaceDetector legacy, FaceLandmarker hermes) {
            this.legacy = legacy;
            this.hermes = hermes;
        }

        boolean isHermes() {
            return hermes != null;
        }

        @Override public void close() {
            if (hermes != null) hermes.close();
            else if (legacy != null) legacy.close();
        }
    }

    static boolean usesHermes(Context context) {
        try {
            return java.util.Arrays.asList(context.getAssets().list("")).contains(HermesAlignment.MODEL);
        } catch (IOException unavailable) {
            return false;
        }
    }

    static Detector detector(Context context) {
        if (usesHermes(context)) {
            return new Detector(null, HermesAlignment.detector(context));
        }
        return new Detector(LegacyFaceDetector.create(), null);
    }

    /**
     * Computes scale-invariant and exposure-normalized focus sharpness by resampling the eye ROI
     * to a fixed width (160 px) before computing contrast-normalized RMS Laplacian.
     */
    static float sharpness(Bitmap bitmap, float midX, float midY, float eyeSpan) {
        int left = Math.max(0, (int) (midX - eyeSpan * 0.85f));
        int top = Math.max(0, (int) (midY - eyeSpan * 0.45f));
        int right = Math.min(bitmap.getWidth(), (int) (midX + eyeSpan * 0.85f));
        int bottom = Math.min(bitmap.getHeight(), (int) (midY + eyeSpan * 0.55f));
        int roiWidth = right - left;
        int roiHeight = bottom - top;
        if (roiWidth < 4 || roiHeight < 4) return 0f;

        int targetW = Math.min(SHARPNESS_ROI_WIDTH, roiWidth);
        int targetH = Math.max(4, Math.round(roiHeight * (targetW / (float) roiWidth)));
        // Bitmap.createBitmap may return the original immutable bitmap if ROI equals full bounds.
        Bitmap crop = Bitmap.createBitmap(bitmap, left, top, roiWidth, roiHeight);
        Bitmap normalized = crop;
        try {
            // Progressive 2x downscale avoids high-frequency aliasing on large camera ROIs.
            while (normalized.getWidth() > targetW * 2 && normalized.getHeight() > targetH * 2) {
                int halfW = Math.max(targetW, normalized.getWidth() / 2);
                int halfH = Math.max(targetH, normalized.getHeight() / 2);
                Bitmap stepped = Bitmap.createScaledBitmap(normalized, halfW, halfH, true);
                if (normalized != crop && normalized != bitmap) normalized.recycle();
                normalized = stepped;
            }
            if (normalized.getWidth() != targetW || normalized.getHeight() != targetH) {
                Bitmap scaled = Bitmap.createScaledBitmap(normalized, targetW, targetH, true);
                if (normalized != crop && normalized != bitmap) normalized.recycle();
                normalized = scaled;
            }
            int[] pixels = new int[targetW * targetH];
            normalized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH);
            int[] luma = new int[pixels.length];
            for (int i = 0; i < pixels.length; i++) luma[i] = luma(pixels[i]);
            return computeSharpnessFromLuma(luma, targetW, targetH);
        } finally {
            if (normalized != crop && normalized != bitmap) normalized.recycle();
            if (crop != bitmap) crop.recycle();
        }
    }

    static float computeSharpnessFromLuma(int[] luma, int width, int height) {
        if (width < 3 || height < 3 || luma.length < width * height) return 0f;
        double sumLuma = 0;
        double squaredLaplacian = 0;
        int count = 0;
        for (int y = 1; y < height - 1; y++) {
            int row = y * width;
            for (int x = 1; x < width - 1; x++) {
                int i = row + x;
                int center = luma[i];
                sumLuma += center;
                int lap = 4 * center - luma[i - 1] - luma[i + 1] - luma[i - width] - luma[i + width];
                squaredLaplacian += lap * lap;
                count++;
            }
        }
        if (count == 0) return 0f;
        double rms = Math.sqrt(squaredLaplacian / count);
        double meanLuma = sumLuma / count;
        // Sub-linear exposure compensation prevents amplifying sensor noise in dim selfies.
        double exposureScale = Math.sqrt(128.0 / Math.max(40.0, Math.min(180.0, meanLuma)));
        return (float) (rms * exposureScale);
    }

    private static int luma(int rgb) {
        return (77 * Color.red(rgb) + 150 * Color.green(rgb) + 29 * Color.blue(rgb)) >> 8;
    }

    static <T> Comparator<T> bestFirst(ToDoubleFunction<T> score) {
        return Comparator.comparingDouble(score).reversed();
    }

    static boolean needsWinnerConfirmation(Choice first, Choice second) {
        double threshold = first.weighted() ? HERMES_CLOSE_WINNER_MARGIN : 3.0;
        return first.cue() == null && second.cue() == null && first.score() - second.score() <= threshold;
    }

    static Choice score(File file, Pose pose, Pose reference) {
        return score(file, pose, reference, null, null);
    }

    static Choice score(File file, Pose pose, Pose reference, Pose target) {
        return score(file, pose, reference, target, null);
    }

    static Choice score(File file, Pose pose, Pose reference, Pose target, String detectionFallback) {
        if (pose == null) {
            String cue = "multiple_faces".equals(detectionFallback)
                    ? "Multiple faces found — tap Choose face."
                    : "Get one face clearly in the frame.";
            return new Choice(file, null, cue, -1000);
        }

        float coverage = cropCoverage(pose, target, PREVIEW_WIDTH, PREVIEW_HEIGHT);
        // Adapt the blink gate to the user's own baseplate eye openness (floored at 0.15 so a squinted baseplate never disables blink gating).
        float minOpenness = reference != null && reference.openness() > 0f
                ? Math.max(0.15f, Math.min(MIN_HERMES_OPENNESS, reference.openness() * 0.65f))
                : MIN_HERMES_OPENNESS;

        if (reference != null && reference.anchors() != null) {
            if (pose.anchors() == null) {
                return new Choice(file, pose, "This photo needs mesh landmarks.", -1000, true);
            }
            double residual = HermesAlignment.residual(pose, reference);
            float turn = Math.abs(pose.yaw() - reference.yaw());
            float tilt = Math.abs(pose.pitch() - reference.pitch());
            QualityGate gate = hermesQualityGate(residual, turn, tilt, coverage, pose.openness(),
                    minOpenness, pose.sharpness());
            double coveragePenalty = Math.max(0.0, 0.96 - coverage) * 0.6;
            double openBaseline = Math.min(0.65, reference.openness() > 0f ? reference.openness() * 0.9 : 0.65);
            double opennessPenalty = Math.max(0.0, openBaseline - pose.openness()) * 0.12;
            double sharpnessPenalty = Math.max(0.0, 5.0 - pose.sharpness()) * 0.015;
            double sharpnessTieBreaker = Math.max(0.0, Math.min(1.0, (pose.sharpness() - 5.0) / 10.0)) * 0.004;
            double score = 1.0 - residual - coveragePenalty - opennessPenalty - sharpnessPenalty + sharpnessTieBreaker;
            return new Choice(file, pose, gate == null ? null : gate.cue(),
                    gate == null ? score : score - gate.penalty(), true, false, false);
        }

        if (pose.anchors() != null) {
            boolean legacyBaseplate = reference != null && reference.anchors() == null;
            float turn = Math.abs(pose.yaw() - (reference == null ? 0 : reference.yaw()));
            float tilt = Math.abs(pose.pitch() - (reference == null ? 0 : reference.pitch()));
            float roll = Math.abs(eyeTilt(pose) - (reference == null ? 0 : eyeTilt(reference)));
            double score = 100.0 - 1.5 * turn - 1.1 * tilt - 0.6 * roll
                    - 34.0 * (1.0 - pose.openness()) + Math.min(12.0, pose.sharpness()) * 1.5
                    - (1.0 - coverage) * 150.0;
            String cue = standaloneQualityCue(turn, tilt, coverage, pose.openness(), minOpenness, pose.sharpness());
            if (legacyBaseplate && cue == null) {
                cue = "Reselect your baseplate in Settings to enable facial-anchor ranking.";
            }
            return new Choice(file, pose, cue, cue == null ? score : score - 100.0,
                    false, !legacyBaseplate, legacyBaseplate);
        }

        float turn = Math.abs(pose.yaw - (reference == null ? 0 : reference.yaw));
        float tilt = Math.abs(pose.pitch - (reference == null ? 0 : reference.pitch));
        float roll = Math.abs(eyeTilt(pose) - (reference == null ? 0 : eyeTilt(reference)));
        double score = 100 - 1.65 * turn - 1.2 * tilt - 0.45 * roll
                - 34 * (1 - pose.openness) + Math.min(12, pose.sharpness) * 1.5
                - (1 - coverage) * 150;
        String cue = null;
        if (turn > 19 || tilt > 18) {
            cue = "Look straight toward the reference.";
        } else if (coverage < 0.93f) {
            cue = "Leave a little more room around your face.";
        } else if (pose.openness < 0.31f) {
            cue = "Try another shot with your eyes open.";
        } else if (pose.sharpness < 2.2f) {
            cue = "Hold the phone steady and try another shot.";
        }
        return new Choice(file, pose, cue, score - (cue == null ? 0 : 100));
    }

    private record QualityGate(String cue, double penalty) {}

    /**
     * Tiered quality gating: every flagged shot ranks strictly below unflagged shots, while preserving
     * severity ordering among flagged shots (blink < blur < clipping < pose/expression miss).
     */
    private static QualityGate hermesQualityGate(double residual, float turn, float tilt,
                                                 float coverage, float openness, float minOpenness, float sharpness) {
        if (openness < minOpenness) return new QualityGate("Try another shot with your eyes open.", 1.6);
        if (sharpness < MIN_HERMES_SHARPNESS) return new QualityGate("Hold the phone steady and try another shot.", 1.2);
        if (coverage < MIN_HERMES_COVERAGE) return new QualityGate("Leave a little more room around your face.", 0.8);
        if (turn > MAX_HEAD_TURN_DEG || tilt > MAX_HEAD_TILT_DEG) {
            return new QualityGate("Look straight toward the reference.", 0.6);
        }
        if (!Double.isFinite(residual) || residual > MAX_HERMES_RESIDUAL) {
            return new QualityGate("Expression or framing differs from reference.", 0.5);
        }
        return null;
    }

    private static String standaloneQualityCue(float turn, float tilt,
                                               float coverage, float openness, float minOpenness, float sharpness) {
        if (turn > MAX_HEAD_TURN_DEG || tilt > MAX_HEAD_TILT_DEG) {
            return "Look straight toward the camera.";
        }
        if (coverage < MIN_HERMES_COVERAGE) return "Leave a little more room around your face.";
        if (openness < minOpenness) return "Try another shot with your eyes open.";
        if (sharpness < MIN_HERMES_SHARPNESS) return "Hold the phone steady and try another shot.";
        return null;
    }

    private static float eyeTilt(Pose pose) {
        return (float) Math.toDegrees(Math.atan2(pose.rightY - pose.leftY,
                (pose.rightX - pose.leftX) * pose.widthOverHeight));
    }

    static float cropCoverage(Pose pose, Pose target, int width, int height) {
        float sourceWidth = pose.widthOverHeight;
        float[] m = alignmentMatrixValues(pose, target, sourceWidth, 1f, width, height);
        double a = m[0];
        double b = m[3];
        double tx = m[2];
        double ty = m[5];
        double det = a * a + b * b;
        if (det <= 1e-12) return 0f;
        int inside = 0;
        for (int row = 0; row < 7; row++) {
            double dy = height * (row + 0.5) / 7.0 - ty;
            for (int col = 0; col < 7; col++) {
                double dx = width * (col + 0.5) / 7.0 - tx;
                double sx = (a * dx + b * dy) / det;
                double sy = (-b * dx + a * dy) / det;
                if (sx >= 0 && sx <= sourceWidth && sy >= 0 && sy <= 1) inside++;
            }
        }
        return inside / 49f;
    }

    static Bitmap render(File file, Pose pose, Pose target, int width, int height, int decodeLimit) throws IOException {
        Bitmap source = decode(file, decodeLimit);
        try {
            Matrix alignment = transform(pose, target, source.getWidth(), source.getHeight(), width, height);
            return render(source, alignment, width, height);
        } finally {
            source.recycle();
        }
    }

    static Bitmap renderTimeline(File file, Pose pose, Pose target, TimelinePresentation presentation,
                                 int decodeLimit) throws IOException {
        return renderTimeline(file, pose, target, presentation, presentation.framing().width,
                presentation.framing().height, decodeLimit);
    }

    /**
     * Renders an export frame using the exact same 3:4 aligned preview area and backdrop rules
     * as TimelinePreview so the exported MP4 matches the live preview pixel-for-pixel across
     * all aspect ratios, zoom levels, and pan offsets.
     */
    static Bitmap renderTimeline(File file, Pose pose, Pose target, TimelinePresentation presentation,
                                 int width, int height, int decodeLimit) throws IOException {
        Bitmap source = decode(file, decodeLimit);
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(result);
            canvas.drawColor(Color.BLACK);
            Matrix alignment = transform(pose, target, source.getWidth(), source.getHeight(),
                    PREVIEW_WIDTH, PREVIEW_HEIGHT);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            Bitmap backdrop = PhotoBackdrop.create(source, alignment, PREVIEW_WIDTH, PREVIEW_HEIGHT);
            Matrix framing = new Matrix();
            try {
                PhotoBackdrop.draw(canvas, backdrop, width, height, framing, paint);
            } finally {
                backdrop.recycle();
            }
            presentation.mapAlignedFrame(framing, PREVIEW_WIDTH, PREVIEW_HEIGHT, width, height,
                    timelineFocus(pose, target, PREVIEW_WIDTH, PREVIEW_HEIGHT));
            float[] corners = pose == null ? null : alignedCorners(pose, target, PREVIEW_WIDTH, PREVIEW_HEIGHT);
            alignment.postConcat(framing);
            canvas.save();
            clipAlignedForeground(canvas, framing, PREVIEW_WIDTH, PREVIEW_HEIGHT, corners, new Path(), new float[8]);
            canvas.drawBitmap(source, alignment, paint);
            canvas.restore();
            return result;
        } catch (RuntimeException error) {
            result.recycle();
            throw error;
        } finally {
            source.recycle();
        }
    }

    /**
     * Clips to the exact visible foreground crop shared between TimelinePreview and MP4 export:
     * the mapped aligned 3:4 area intersected with the transformed source-photo polygon so
     * rotated or partially covered photos reveal the blurred backdrop cleanly in both paths.
     */
    static void clipAlignedForeground(Canvas canvas, Matrix framing, int previewWidth, int previewHeight,
                                      float[] alignedPhotoCorners, Path scratchPath, float[] scratchCorners) {
        RectF alignedArea = new RectF(0, 0, previewWidth, previewHeight);
        framing.mapRect(alignedArea);
        canvas.clipRect(alignedArea);
        if (alignedPhotoCorners != null) {
            framing.mapPoints(scratchCorners, alignedPhotoCorners);
            scratchPath.rewind();
            scratchPath.moveTo(scratchCorners[0], scratchCorners[1]);
            scratchPath.lineTo(scratchCorners[2], scratchCorners[3]);
            scratchPath.lineTo(scratchCorners[4], scratchCorners[5]);
            scratchPath.lineTo(scratchCorners[6], scratchCorners[7]);
            scratchPath.close();
            canvas.clipPath(scratchPath);
        }
    }

    static Bitmap render(Bitmap source, Matrix alignment, int width, int height) {
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(result);
            canvas.drawColor(Color.BLACK);
            canvas.drawBitmap(source, alignment, new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG));
            return result;
        } catch (RuntimeException error) {
            result.recycle();
            throw error;
        }
    }

    static float fillCrop(Matrix alignment, Pose pose, float sourceWidth, float sourceHeight,
                          int width, int height) {
        if (pose == null) return 1;
        Matrix inverse = new Matrix();
        if (!alignment.invert(inverse)) return 1;
        float sourceX = (pose.leftX + pose.rightX) * sourceWidth / 2;
        float sourceY = (pose.leftY + pose.rightY) * sourceHeight / 2;
        if (sourceX <= 0 || sourceX >= sourceWidth || sourceY <= 0 || sourceY >= sourceHeight) return 1;
        float[] corners = {0, 0, width, 0, width, height, 0, height};
        inverse.mapPoints(corners);
        float zoom = 1;
        for (int i = 0; i < corners.length; i += 2) {
            float dx = corners[i] - sourceX;
            float dy = corners[i + 1] - sourceY;
            zoom = Math.max(zoom, dx < 0 ? -dx / sourceX : dx / (sourceWidth - sourceX));
            zoom = Math.max(zoom, dy < 0 ? -dy / sourceY : dy / (sourceHeight - sourceY));
        }
        zoom = Math.min(zoom, 1.25f);
        if (zoom > 1) {
            float[] pivot = {sourceX, sourceY};
            alignment.mapPoints(pivot);
            alignment.postScale(zoom, zoom, pivot[0], pivot[1]);
        }
        return zoom;
    }

    static float[] alignedCorners(Pose pose, Pose target, int width, int height) {
        float sourceWidth = pose.widthOverHeight;
        float[] corners = {0, 0, sourceWidth, 0, sourceWidth, 1, 0, 1};
        transform(pose, target, sourceWidth, 1, width, height).mapPoints(corners);
        return corners;
    }

    static PointF timelineFocus(Pose pose, Pose target, int width, int height) {
        if (pose == null && target == null) return null;
        float[] eyes = targetEyes(target, width, height);
        return new PointF((eyes[0] + eyes[2] - (eyes[3] - eyes[1])) / 2,
                (eyes[1] + eyes[3] + (eyes[2] - eyes[0])) / 2);
    }

    static float[] targetEyes(Pose target, int width, int height) {
        if (target != null) {
            float sw = target.widthOverHeight;
            float scale = Math.max(width / sw, height);
            float x = (width - sw * scale) / 2;
            float y = (height - scale) / 2;
            float t1x = target.leftX * sw * scale + x;
            float t1y = target.leftY * scale + y;
            float t2x = target.rightX * sw * scale + x;
            float t2y = target.rightY * scale + y;
            CropAdjust adj = target.cropAdjust();
            if (adj == null || adj.isNone()) {
                return new float[]{t1x, t1y, t2x, t2y};
            }
            // Map target's detected eyes through its own CropAdjust similarity transform so every
            // timeline frame, CameraGuideView ring, and review ghost aligns pixel-for-pixel with the baseplate.
            float[] eff = effectiveEyes(target);
            double e1x = eff[0] * sw;
            double e1y = eff[1];
            double dex = eff[2] * sw - e1x;
            double dey = eff[3] - e1y;
            double de2 = dex * dex + dey * dey;
            if (de2 <= 1e-12) {
                return new float[]{t1x, t1y, t2x, t2y};
            }
            double dtx = t2x - t1x;
            double dty = t2y - t1y;
            double a = (dex * dtx + dey * dty) / de2;
            double b = (dex * dty - dey * dtx) / de2;
            double r1x = target.leftX * sw - e1x;
            double r1y = target.leftY - e1y;
            double r2x = target.rightX * sw - e1x;
            double r2y = target.rightY - e1y;
            return new float[]{
                    (float) (t1x + a * r1x - b * r1y),
                    (float) (t1y + b * r1x + a * r1y),
                    (float) (t1x + a * r2x - b * r2y),
                    (float) (t1y + b * r2x + a * r2y)
            };
        }
        float span = Math.min(width * 0.31f, height * 0.26f);
        return new float[]{(width - span) / 2, height * 0.42f,
                (width + span) / 2, height * 0.42f};
    }

    static Matrix transform(Pose pose, Pose target, float sw, float sh, int width, int height) {
        Matrix matrix = new Matrix();
        matrix.setValues(alignmentMatrixValues(pose, target, sw, sh, width, height));
        return matrix;
    }

    /**
     * Computes the exact 3x3 similarity transform matrix (translation + uniform scale + in-plane rotation,
     * zero shear) mapping source pixels (sw x sh) into output pixels (width x height).
     *
     * When both pose and target have Hermes central-face landmarks (14 rigid points across eye corners
     * and nose bridge/base), fits a closed-form least-squares 2D rigid Procrustes similarity over all
     * 14 points to cut chin/mouth wobble from eye-corner jitter and mild head turns. Falls back to
     * 2-point eye-midpoint similarity when either pose lacks central-face anchors or target is null.
     */
    static float[] alignmentMatrixValues(Pose pose, Pose target, float sw, float sh, int width, int height) {
        if (pose == null) {
            float scale = Math.max(width / sw, height / sh);
            float tx = (width - sw * scale) / 2f;
            float ty = (height - sh * scale) / 2f;
            return new float[]{scale, 0f, tx, 0f, scale, ty, 0f, 0f, 1f};
        }
        boolean selfBaseplate = target != null && pose.equals(target);
        float[] tEyes = targetEyes(target, width, height);

        if (target != null && hasCentralFaceAnchors(pose) && hasCentralFaceAnchors(target)) {
            float[] procrustes = centralFaceProcrustesValues(pose, target, sw, sh, tEyes, selfBaseplate);
            if (procrustes != null) return procrustes;
        }

        // Fallback: 2-point eye-midpoint similarity.
        float[] eyes = selfBaseplate
                ? new float[]{pose.leftX, pose.leftY, pose.rightX, pose.rightY}
                : effectiveEyes(pose);
        double[] sim = similarityFromTwoPoints(
                eyes[0] * sw, eyes[1] * sh, eyes[2] * sw, eyes[3] * sh,
                tEyes[0], tEyes[1], tEyes[2], tEyes[3]);
        if (sim == null) {
            float scale = Math.max(width / sw, height / sh);
            return new float[]{scale, 0f, (width - sw * scale) / 2f, 0f, scale, (height - sh * scale) / 2f, 0f, 0f, 1f};
        }
        return toMatrixValues(sim[0], sim[1], sim[2], sim[3]);
    }

    private static boolean hasCentralFaceAnchors(Pose pose) {
        return pose != null && pose.anchors() != null
                && pose.anchors().size() >= HermesAlignment.CENTRAL_FACE_ANCHOR_COUNT * 2;
    }

    private static float[] centralFaceProcrustesValues(Pose pose, Pose target, float sw, float sh,
                                                       float[] targetOutputEyes, boolean selfBaseplate) {
        int count = HermesAlignment.CENTRAL_FACE_ANCHOR_COUNT;
        double tsw = target.widthOverHeight;
        // Map target's normalized central-face landmarks into output pixel space via target's framing transform.
        double[] targetToOut = similarityFromTwoPoints(
                target.leftX * tsw, target.leftY, target.rightX * tsw, target.rightY,
                targetOutputEyes[0], targetOutputEyes[1], targetOutputEyes[2], targetOutputEyes[3]);
        if (targetToOut == null) return null;

        List<Float> pAnchors = pose.anchors();
        List<Float> tAnchors = target.anchors();
        double[] px = new double[count];
        double[] py = new double[count];
        double[] qx = new double[count];
        double[] qy = new double[count];
        double mpX = 0;
        double mpY = 0;
        double mqX = 0;
        double mqY = 0;
        for (int i = 0; i < count; i++) {
            double sx = pAnchors.get(i * 2) * sw;
            double sy = pAnchors.get(i * 2 + 1) * sh;
            double txNorm = tAnchors.get(i * 2) * tsw;
            double tyNorm = tAnchors.get(i * 2 + 1);
            if (!Double.isFinite(sx) || !Double.isFinite(sy) || !Double.isFinite(txNorm) || !Double.isFinite(tyNorm)) {
                return null;
            }
            double ox = targetToOut[0] * txNorm - targetToOut[1] * tyNorm + targetToOut[2];
            double oy = targetToOut[1] * txNorm + targetToOut[0] * tyNorm + targetToOut[3];
            px[i] = sx;
            py[i] = sy;
            qx[i] = ox;
            qy[i] = oy;
            mpX += sx;
            mpY += sy;
            mqX += ox;
            mqY += oy;
        }
        mpX /= count;
        mpY /= count;
        mqX /= count;
        mqY /= count;

        double denom = 0;
        double numA = 0;
        double numB = 0;
        for (int i = 0; i < count; i++) {
            double dpx = px[i] - mpX;
            double dpy = py[i] - mpY;
            double dqx = qx[i] - mqX;
            double dqy = qy[i] - mqY;
            denom += dpx * dpx + dpy * dpy;
            numA += dpx * dqx + dpy * dqy;
            numB += dpx * dqy - dpy * dqx;
        }
        if (denom <= 1e-9) return null;
        double a = numA / denom;
        double b = numB / denom;
        if (Math.hypot(a, b) <= 1e-6) return null;
        double tx = mqX - (a * mpX - b * mpY);
        double ty = mqY - (b * mpX + a * mpY);

        // Compose any manual CropAdjust on non-baseplate frames on top of the Procrustes fit.
        if (!selfBaseplate && pose.cropAdjust() != null && !pose.cropAdjust().isNone()) {
            float[] eff = effectiveEyes(pose);
            double[] adj = similarityFromTwoPoints(
                    eff[0] * sw, eff[1] * sh, eff[2] * sw, eff[3] * sh,
                    pose.leftX * sw, pose.leftY * sh, pose.rightX * sw, pose.rightY * sh);
            if (adj != null) {
                double aOut = a * adj[0] - b * adj[1];
                double bOut = b * adj[0] + a * adj[1];
                double txOut = a * adj[2] - b * adj[3] + tx;
                double tyOut = b * adj[2] + a * adj[3] + ty;
                return toMatrixValues(aOut, bOut, txOut, tyOut);
            }
        }
        return toMatrixValues(a, b, tx, ty);
    }

    /** Closed-form 2D similarity (a, b, tx, ty) mapping (x1, y1)->(u1, v1) and (x2, y2)->(u2, v2). */
    private static double[] similarityFromTwoPoints(double x1, double y1, double x2, double y2,
                                                    double u1, double v1, double u2, double v2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double d2 = dx * dx + dy * dy;
        if (d2 <= 1e-12) return null;
        double du = u2 - u1;
        double dv = v2 - v1;
        double a = (dx * du + dy * dv) / d2;
        double b = (dx * dv - dy * du) / d2;
        if (Math.hypot(a, b) <= 1e-6) return null;
        double tx = u1 - (a * x1 - b * y1);
        double ty = v1 - (b * x1 + a * y1);
        return new double[]{a, b, tx, ty};
    }

    private static float[] toMatrixValues(double a, double b, double tx, double ty) {
        return new float[]{
                (float) a, (float) -b, (float) tx,
                (float) b, (float) a, (float) ty,
                0f, 0f, 1f
        };
    }

    /** Fallback starting pose when manual alignment is opened on a photo without detected landmarks. */
    static Pose defaultManualPose(float widthOverHeight) {
        float aspect = Float.isFinite(widthOverHeight) && widthOverHeight > 0 ? widthOverHeight : 0.75f;
        return new Pose(0.365f, 0.42f, 0.635f, 0.42f, 0f, 0f, 1f, 0f, aspect, null);
    }

    /**
     * Attaches user-controlled framing adjustments to a pose without mutating detected eye landmarks
     * or stripping Hermes mesh anchors used for expression/pose ranking.
     */
    static Pose adjustPose(Pose base, float dxNorm, float dyNorm, float scaleFactor, float rotateDeg) {
        if (base == null) return null;
        CropAdjust adjust = new CropAdjust(dxNorm, dyNorm, scaleFactor, rotateDeg);
        if (adjust.isNone()) adjust = CropAdjust.NONE;
        if (adjust.equals(base.cropAdjust())) return base;
        return new Pose(base.leftX, base.leftY, base.rightX, base.rightY,
                base.yaw, base.pitch, base.openness, base.sharpness,
                base.widthOverHeight, base.anchors, adjust);
    }

    /**
     * Computes effective rendering eye coordinates [lx, ly, rx, ry] by applying any stored CropAdjust
     * to the pose's detected landmarks. Positive dx shifts the rendered photo right, positive dy shifts
     * it down, scale > 1 zooms in, and positive tiltDeg rotates the rendered photo clockwise.
     */
    static float[] effectiveEyes(Pose pose) {
        if (pose == null) return null;
        CropAdjust adj = pose.cropAdjust();
        if (adj == null || adj.isNone()) {
            return new float[]{pose.leftX, pose.leftY, pose.rightX, pose.rightY};
        }
        float aspect = Float.isFinite(pose.widthOverHeight) && pose.widthOverHeight > 0
                ? pose.widthOverHeight : 0.75f;
        double lx = pose.leftX * aspect;
        double ly = pose.leftY;
        double rx = pose.rightX * aspect;
        double ry = pose.rightY;
        double mx = (lx + rx) * 0.5;
        double my = (ly + ry) * 0.5;
        double vx = rx - lx;
        double vy = ry - ly;
        double span = Math.hypot(vx, vy);
        if (span < 1e-5) {
            return new float[]{pose.leftX, pose.leftY, pose.rightX, pose.rightY};
        }

        // Eye-aligned orthonormal basis (u points right along eyes, w points down in output space).
        double ux = vx / span;
        double uy = vy / span;
        double wx = -uy;
        double wy = ux;

        // One output-frame width corresponds to ~span / 0.31 in isotropic source coordinates.
        double frameUnit = span / 0.31;
        double shiftX = adj.dx() * frameUnit;
        double shiftY = adj.dy() * frameUnit;
        double newMx = mx - shiftX * ux - shiftY * wx;
        double newMy = my - shiftX * uy - shiftY * wy;

        // Zoom in -> smaller source eye span; rotate output clockwise (+rad) -> rotate source vector CCW (-rad).
        double radians = Math.toRadians(adj.tiltDeg());
        double cos = Math.cos(radians);
        double sin = Math.sin(radians);
        double scaledVx = vx / adj.scale();
        double scaledVy = vy / adj.scale();
        double rotVx = scaledVx * cos + scaledVy * sin;
        double rotVy = -scaledVx * sin + scaledVy * cos;

        return new float[]{
                (float) ((newMx - rotVx * 0.5) / aspect),
                (float) (newMy - rotVy * 0.5),
                (float) ((newMx + rotVx * 0.5) / aspect),
                (float) (newMy + rotVy * 0.5)
        };
    }
}
