package com.facelapse.app;

import android.graphics.Bitmap;
import android.graphics.PointF;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.face.Face;
import com.google.mlkit.vision.face.FaceDetection;
import com.google.mlkit.vision.face.FaceDetector;
import com.google.mlkit.vision.face.FaceDetectorOptions;
import com.google.mlkit.vision.face.FaceLandmark;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** ML Kit baseline detector compiled only in the research variant for empirical comparisons. */
final class LegacyFaceDetector implements AutoCloseable {
    private final FaceDetector client;

    private LegacyFaceDetector(FaceDetector client) {
        this.client = client;
    }

    static LegacyFaceDetector create() {
        return new LegacyFaceDetector(FaceDetection.getClient(new FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.10f)
                .build()));
    }

    PhotoEngine.Detection detect(Bitmap bitmap) throws Exception {
        List<Face> faces = Tasks.await(client.process(InputImage.fromBitmap(bitmap, 0)),
                12, TimeUnit.SECONDS);
        List<PhotoEngine.DetectedFace> detected = new ArrayList<>();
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
            PhotoEngine.Pose pose = null;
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
                    float sharpness = PhotoEngine.sharpness(bitmap, (left.x + right.x) / 2,
                            (left.y + right.y) / 2, right.x - left.x);
                    pose = new PhotoEngine.Pose(left.x / width, left.y / height, right.x / width, right.y / height,
                            face.getHeadEulerAngleY(), face.getHeadEulerAngleX(), openness, sharpness,
                            width / (float) height, null);
                }
            }
            detected.add(new PhotoEngine.DetectedFace(pose, bounds, nose, mouth));
        }
        return new PhotoEngine.Detection(List.copyOf(detected), fallback);
    }

    private static float[] landmark(Face face, int type, int width, int height) {
        FaceLandmark landmark = face.getLandmark(type);
        if (landmark == null) return null;
        PointF position = landmark.getPosition();
        return new float[]{position.x / width, position.y / height};
    }

    @Override public void close() {
        client.close();
    }
}
