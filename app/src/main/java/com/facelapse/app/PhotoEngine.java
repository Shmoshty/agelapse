package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PointF;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.function.ToDoubleFunction;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class PhotoEngine {
    static final int PREVIEW_WIDTH = 540;
    static final int PREVIEW_HEIGHT = 720;

    record Pose(float leftX, float leftY, float rightX, float rightY, float yaw, float pitch,
                float openness, float sharpness, float widthOverHeight, List<Float> anchors) {
        JSONObject toJson() throws JSONException {
            JSONObject json = new JSONObject().put("lx", leftX).put("ly", leftY).put("rx", rightX)
                    .put("ry", rightY).put("yaw", yaw).put("pitch", pitch)
                    .put("open", openness).put("sharp", sharpness).put("aspect", widthOverHeight);
            if (anchors != null) json.put("anchors", new JSONArray(anchors));
            return json;
        }

        static Pose fromJson(JSONObject json) throws JSONException {
            if (json == null) return null;
            List<Float> anchors = null;
            JSONArray serialized = json.optJSONArray("anchors");
            if (serialized != null && serialized.length() == HermesAlignment.COORDINATE_COUNT) {
                List<Float> coordinates = new ArrayList<>();
                for (int i = 0; i < serialized.length(); i++) coordinates.add((float) serialized.getDouble(i));
                anchors = List.copyOf(coordinates);
            }
            return new Pose((float) json.getDouble("lx"), (float) json.getDouble("ly"),
                    (float) json.getDouble("rx"), (float) json.getDouble("ry"),
                    (float) json.getDouble("yaw"), (float) json.getDouble("pitch"),
                    (float) json.getDouble("open"), (float) json.getDouble("sharp"),
                    (float) json.getDouble("aspect"), anchors);
        }
    }

    record Choice(File file, Pose pose, String cue, double score, boolean weighted) {
        Choice(File file, Pose pose, String cue, double score) {
            this(file, pose, cue, score, false);
        }
    }

    static Bitmap decode(File file, int maxSide) throws IOException {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file), (decoder, info, source) -> {
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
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
            return fallback == null ? faces.get(0).pose() : null;
        }
    }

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
            if (detector.hermes != null) return HermesAlignment.detect(bitmap, detector.hermes);
            List<Face> faces = Tasks.await(detector.legacy.process(InputImage.fromBitmap(bitmap, 0)),
                    12, TimeUnit.SECONDS);
            List<DetectedFace> detected = new ArrayList<>();
            String fallback = faces.isEmpty() ? "no_face" : faces.size() > 1 ? "multiple_faces" : null;
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            for (Face face : faces) {
                float[] bounds = {face.getBoundingBox().left / (float) width,
                        face.getBoundingBox().top / (float) height,
                        face.getBoundingBox().right / (float) width,
                        face.getBoundingBox().bottom / (float) height};
                float[] nose = landmark(face, FaceLandmark.NOSE_BASE, width, height);
                float[] mouth = landmark(face, FaceLandmark.MOUTH_BOTTOM, width, height);
                FaceLandmark first = face.getLandmark(FaceLandmark.LEFT_EYE);
                FaceLandmark second = face.getLandmark(FaceLandmark.RIGHT_EYE);
                Pose pose = null;
                if (first == null || second == null) {
                    if (faces.size() == 1) fallback = "missing_eye_landmarks";
                } else {
                    PointF left = first.getPosition();
                    PointF right = second.getPosition();
                    if (left.x > right.x) {
                        PointF swap = left;
                        left = right;
                        right = swap;
                    }
                    if (right.x - left.x < 15) {
                        if (faces.size() == 1) fallback = "eye_span_too_small";
                    } else {
                        Float leftOpen = face.getLeftEyeOpenProbability();
                        Float rightOpen = face.getRightEyeOpenProbability();
                        float openness = leftOpen == null || rightOpen == null
                                ? 0.6f : Math.min(leftOpen, rightOpen);
                        float sharpness = sharpness(bitmap, (left.x + right.x) / 2,
                                (left.y + right.y) / 2, right.x - left.x);
                        pose = new Pose(left.x / width, left.y / height, right.x / width, right.y / height,
                                face.getHeadEulerAngleY(), face.getHeadEulerAngleX(), openness, sharpness,
                                width / (float) height, null);
                    }
                }
                detected.add(new DetectedFace(pose, bounds, nose, mouth));
            }
            return new Detection(List.copyOf(detected), fallback);
        } finally {
            bitmap.recycle();
        }
    }

    private static float[] landmark(Face face, int type, int width, int height) {
        FaceLandmark landmark = face.getLandmark(type);
        if (landmark == null) return null;
        PointF position = landmark.getPosition();
        return new float[]{position.x / width, position.y / height};
    }

    static final class Detector implements AutoCloseable {
        private final FaceDetector legacy;
        private final FaceLandmarker hermes;

        private Detector(FaceDetector legacy, FaceLandmarker hermes) {
            this.legacy = legacy;
            this.hermes = hermes;
        }

        @Override public void close() {
            if (hermes != null) hermes.close();
            else legacy.close();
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
        return new Detector(FaceDetection.getClient(new FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.10f)
                .build()), null);
    }

    private static float sharpness(Bitmap bitmap, float midX, float midY, float eyeSpan) {
        int left = Math.max(0, (int) (midX - eyeSpan * 0.85f));
        int top = Math.max(0, (int) (midY - eyeSpan * 0.45f));
        int right = Math.min(bitmap.getWidth(), (int) (midX + eyeSpan * 0.85f));
        int bottom = Math.min(bitmap.getHeight(), (int) (midY + eyeSpan * 0.55f));
        int width = right - left;
        int height = bottom - top;
        if (width < 3 || height < 3) return 0;
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, left, top, width, height);
        double squared = 0;
        int count = 0;
        for (int y = 1; y < height - 1; y += 2) {
            for (int x = 1; x < width - 1; x += 2) {
                int i = y * width + x;
                int laplacian = 4 * luma(pixels[i]) - luma(pixels[i - 1]) - luma(pixels[i + 1])
                        - luma(pixels[i - width]) - luma(pixels[i + width]);
                squared += laplacian * laplacian;
                count++;
            }
        }
        return count == 0 ? 0 : (float) Math.sqrt(squared / count);
    }

    private static int luma(int rgb) {
        return (77 * Color.red(rgb) + 150 * Color.green(rgb) + 29 * Color.blue(rgb)) >> 8;
    }

    static <T> Comparator<T> bestFirst(ToDoubleFunction<T> score) {
        return Comparator.comparingDouble(score).reversed();
    }

    static boolean needsWinnerConfirmation(Choice first, Choice second) {
        // Weighted similarity uses interocular units. The older heuristic uses score points.
        double threshold = first.weighted() ? 1e-6 : 3;
        return first.cue() == null && second.cue() == null && first.score() - second.score() <= threshold;
    }

    static Choice score(File file, Pose pose, Pose reference) {
        return score(file, pose, reference, null);
    }

    static Choice score(File file, Pose pose, Pose reference, Pose target) {
        if (pose == null) return new Choice(file, null, "Get one face clearly in the frame.", -1000);

        if (reference != null && reference.anchors() != null) {
            if (pose.anchors() == null) return new Choice(file, pose, "This photo needs mesh landmarks.", -1000, true);
            return new Choice(file, pose, null, 1 - HermesAlignment.residual(pose, reference), true);
        }

        if (pose.anchors() != null) {
            return new Choice(file, pose, "Set a baseplate to rank these shots by facial anchors.", 0, true);
        }

        float turn = Math.abs(pose.yaw - (reference == null ? 0 : reference.yaw));
        float tilt = Math.abs(pose.pitch - (reference == null ? 0 : reference.pitch));
        float roll = Math.abs(eyeTilt(pose) - (reference == null ? 0 : eyeTilt(reference)));
        float coverage = cropCoverage(pose, target, PREVIEW_WIDTH, PREVIEW_HEIGHT);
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

    private static float eyeTilt(Pose pose) {
        return (float) Math.toDegrees(Math.atan2(pose.rightY - pose.leftY,
                (pose.rightX - pose.leftX) * pose.widthOverHeight));
    }

    private static float cropCoverage(Pose pose, Pose target, int width, int height) {
        float sourceWidth = pose.widthOverHeight;
        Matrix alignment = transform(pose, target, sourceWidth, 1, width, height);
        Matrix inverse = new Matrix();
        if (!alignment.invert(inverse)) return 0;
        int inside = 0;
        float[] point = new float[2];
        for (int row = 0; row < 7; row++) {
            for (int col = 0; col < 7; col++) {
                point[0] = width * (col + 0.5f) / 7;
                point[1] = height * (row + 0.5f) / 7;
                inverse.mapPoints(point);
                if (point[0] >= 0 && point[0] <= sourceWidth && point[1] >= 0 && point[1] <= 1) inside++;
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
        Bitmap source = decode(file, decodeLimit);
        int width = presentation.framing().width;
        int height = presentation.framing().height;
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
            android.graphics.RectF alignedArea = new android.graphics.RectF(0, 0, PREVIEW_WIDTH, PREVIEW_HEIGHT);
            framing.mapRect(alignedArea);
            canvas.clipRect(alignedArea);
            alignment.postConcat(framing);
            canvas.drawBitmap(source, alignment, paint);
            return result;
        } catch (RuntimeException error) {
            result.recycle();
            throw error;
        } finally {
            source.recycle();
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
        // Keep the eye midpoint during experimental zoom, with a cap on apparent face size.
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
        // Move half an interocular span down the face, perpendicular to the eye line.
        return new PointF((eyes[0] + eyes[2] - (eyes[3] - eyes[1])) / 2,
                (eyes[1] + eyes[3] + (eyes[2] - eyes[0])) / 2);
    }

    static float[] targetEyes(Pose target, int width, int height) {
        if (target != null) {
            float sw = target.widthOverHeight;
            float scale = Math.max(width / sw, height);
            float x = (width - sw * scale) / 2;
            float y = (height - scale) / 2;
            return new float[]{target.leftX * sw * scale + x, target.leftY * scale + y,
                    target.rightX * sw * scale + x, target.rightY * scale + y};
        }
        float span = Math.min(width * 0.31f, height * 0.26f);
        return new float[]{(width - span) / 2, height * 0.42f,
                (width + span) / 2, height * 0.42f};
    }

    static Matrix transform(Pose pose, Pose target, float sw, float sh, int width, int height) {
        Matrix matrix = new Matrix();
        if (pose == null) {
            float scale = Math.max(width / sw, height / sh);
            matrix.setScale(scale, scale);
            matrix.postTranslate((width - sw * scale) / 2, (height - sh * scale) / 2);
            return matrix;
        }
        float[] from = {pose.leftX * sw, pose.leftY * sh, pose.rightX * sw, pose.rightY * sh};
        matrix.setPolyToPoly(from, 0, targetEyes(target, width, height), 0, 2);
        return matrix;
    }
}
