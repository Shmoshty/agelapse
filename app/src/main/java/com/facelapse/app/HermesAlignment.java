package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class HermesAlignment {
    static final String MODEL = "hermes-face-landmarker.task";
    static final int MAX_FACES = 10;
    static final float MIN_EYE_SPAN_PX = 15f;
    static final float MIN_EYE_SPAN_NORMALIZED = 0.03f;
    private static final int[][] REGIONS = {
            {33,133,362,263,168,6,197,195,5,4,1,2,98,327},
            {61,40,37,0,267,270,291,321,314,17,84,91,78,13,308,14},
            {160,159,158,144,145,153,385,386,387,380,374,373},
            {70,63,105,66,107,336,296,334,293,300},
            {234,93,132,58,172,136,150,149,176,148,152,377,400,378,379,365,397,288,361,323,454}
    };
    private static final String[] REGION_NAMES = {"Central face", "Mouth", "Eyelids", "Brows", "Jaw"};
    private static final double[] WEIGHTS = {0.40, 0.20, 0.18, 0.12, 0.10};
    /** Number of rigid central-face landmarks (eye corners + nose bridge/base) at the start of anchors. */
    static final int CENTRAL_FACE_ANCHOR_COUNT = REGIONS[0].length;
    static final int COORDINATE_COUNT = 2 * (14 + 16 + 12 + 10 + 21);

    static FaceLandmarker detector(Context context) {
        return detector(context, MAX_FACES);
    }

    static FaceLandmarker detector(Context context, int maxFaces) {
        var base = BaseOptions.builder().setModelAssetPath(MODEL).build();
        var options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base).setNumFaces(Math.max(1, maxFaces))
                .setOutputFacialTransformationMatrixes(true)
                .setMinFaceDetectionConfidence(0.5f).setMinFacePresenceConfidence(0.5f).build();
        return FaceLandmarker.createFromOptions(context, options);
    }

    static PhotoEngine.Detection detect(Bitmap bitmap, FaceLandmarker detector) {
        // MediaPipe requires ARGB_8888 and MPImage.close() recycles its wrapped Bitmap.
        // Convert non-ARGB_8888 (e.g. 10-bit HDR RGBA_F16) into a temporary copy we own,
        // and never call image.close() on a caller-owned Bitmap.
        Bitmap input = bitmap;
        boolean ownsCopy = false;
        if (bitmap.getConfig() != Bitmap.Config.ARGB_8888) {
            input = bitmap.copy(Bitmap.Config.ARGB_8888, false);
            if (input == null) {
                return new PhotoEngine.Detection(List.of(), "invalid_landmarks");
            }
            ownsCopy = true;
        }
        var image = new BitmapImageBuilder(input).build();
        try {
            FaceLandmarkerResult result = detector.detect(image);
            var faces = result.faceLandmarks();
            Optional<List<float[]>> matrices = result.facialTransformationMatrixes();
            List<PhotoEngine.DetectedFace> detected = new ArrayList<>();
            int width = input.getWidth();
            int height = input.getHeight();
            float aspect = width / (float) height;
            boolean anyEyeSpanTooSmall = false;
            int validFaces = 0;
            for (int faceIdx = 0; faceIdx < faces.size(); faceIdx++) {
                var mesh = faces.get(faceIdx);
                if (mesh.size() < 468) continue;
                float lx = (mesh.get(33).x() + mesh.get(133).x()) / 2;
                float ly = (mesh.get(33).y() + mesh.get(133).y()) / 2;
                float rx = (mesh.get(362).x() + mesh.get(263).x()) / 2;
                float ry = (mesh.get(362).y() + mesh.get(263).y()) / 2;
                List<Float> anchors = new ArrayList<>(COORDINATE_COUNT);
                for (int[] region : REGIONS) {
                    for (int index : region) {
                        anchors.add(mesh.get(index).x());
                        anchors.add(mesh.get(index).y());
                    }
                }
                float left = Float.POSITIVE_INFINITY;
                float top = Float.POSITIVE_INFINITY;
                float right = Float.NEGATIVE_INFINITY;
                float bottom = Float.NEGATIVE_INFINITY;
                for (var point : mesh) {
                    left = Math.min(left, point.x());
                    top = Math.min(top, point.y());
                    right = Math.max(right, point.x());
                    bottom = Math.max(bottom, point.y());
                }
                double eyeSpanNorm = Math.hypot((rx - lx) * aspect, ry - ly);
                float eyeSpanPx = (float) Math.hypot((rx - lx) * width, (ry - ly) * height);
                boolean spanValid = eyeSpanPx >= MIN_EYE_SPAN_PX && eyeSpanNorm >= MIN_EYE_SPAN_NORMALIZED;
                if (!spanValid) anyEyeSpanTooSmall = true;
                PhotoEngine.Pose pose = null;
                if (spanValid && anchors.stream().allMatch(Float::isFinite)) {
                    float leftEar = eyeAspectRatio(mesh, 33, 133, 160, 144, 159, 145, 158, 153, aspect);
                    float rightEar = eyeAspectRatio(mesh, 362, 263, 385, 380, 386, 374, 387, 373, aspect);
                    float openness = opennessFromEar(Math.min(leftEar, rightEar));
                    float sharpness = PhotoEngine.sharpness(input, (lx + rx) * width / 2f,
                            (ly + ry) * height / 2f, eyeSpanPx);
                    float[] yawPitch = null;
                    if (matrices.isPresent() && faceIdx < matrices.get().size()) {
                        yawPitch = yawPitchFromTransformMatrix(matrices.get().get(faceIdx));
                    }
                    float yaw = yawPitch != null ? yawPitch[0] : estimateYawDegrees(lx, ly, rx, ry,
                            mesh.get(1).x(), mesh.get(1).y(),
                            mesh.get(234).x(), mesh.get(234).y(),
                            mesh.get(454).x(), mesh.get(454).y(), aspect);
                    float pitch = yawPitch != null ? yawPitch[1] : estimatePitchDegrees(lx, ly, rx, ry,
                            mesh.get(1).x(), mesh.get(1).y(),
                            mesh.get(152).x(), mesh.get(152).y(), aspect);
                    pose = new PhotoEngine.Pose(lx, ly, rx, ry, yaw, pitch, openness, sharpness, aspect,
                            List.copyOf(anchors));
                    validFaces++;
                }
                detected.add(new PhotoEngine.DetectedFace(pose, new float[]{left, top, right, bottom},
                        new float[]{mesh.get(1).x(), mesh.get(1).y()},
                        new float[]{mesh.get(17).x(), mesh.get(17).y()}));
            }
            String fallback = classifyDetection(!faces.isEmpty(), validFaces, anyEyeSpanTooSmall);
            return new PhotoEngine.Detection(List.copyOf(detected), fallback);
        } finally {
            if (ownsCopy) image.close();
        }
    }

    /**
     * Classifies detection outcome by selectable (valid-span) face count so a tiny sub-threshold
     * background face or poster never triggers a false-positive multiple-faces rejection.
     */
    static String classifyDetection(boolean hadRawFaces, int validFaceCount, boolean anyEyeSpanTooSmall) {
        if (validFaceCount == 1) return null;
        if (validFaceCount > 1) return "multiple_faces";
        if (!hadRawFaces) return "no_face";
        return anyEyeSpanTooSmall ? "eye_span_too_small" : "invalid_landmarks";
    }

    /**
     * Extracts roll-invariant 3D head yaw and pitch (in degrees) from MediaPipe's 4x4 column-major
     * facial transformation matrix (R = Rz(roll) * Ry(yaw) * Rx(pitch)). Row 2 is invariant to
     * in-plane roll Rz, eliminating roll-to-yaw/pitch cross-talk. Returns null if invalid.
     */
    static float[] yawPitchFromTransformMatrix(float[] m) {
        if (m == null || m.length < 16) return null;
        for (int i = 0; i < 16; i++) {
            if (!Float.isFinite(m[i])) return null;
        }
        // Column-major 4x4 rotation block: R(row, col) = m[col * 4 + row].
        // Row 2 = [m[2], m[6], m[10]] = [-sin(yaw), cos(yaw)*sin(pitch), cos(yaw)*cos(pitch)].
        double r20 = m[2];
        double r21 = m[6];
        double r22 = m[10];
        double norm = Math.sqrt(r20 * r20 + r21 * r21 + r22 * r22);
        if (norm <= 1e-6) return null;
        r20 /= norm;
        r21 /= norm;
        r22 /= norm;
        double yaw = Math.toDegrees(Math.atan2(-r20, Math.hypot(r21, r22)));
        double pitch = Math.toDegrees(Math.atan2(r21, r22));
        return new float[]{(float) yaw, (float) pitch};
    }

    static float estimateYawDegrees(float lx, float ly, float rx, float ry,
                                    float noseX, float noseY,
                                    float leftCheekX, float leftCheekY,
                                    float rightCheekX, float rightCheekY, float aspect) {
        double ex = (rx - lx) * aspect;
        double ey = ry - ly;
        double eyeSpan = Math.hypot(ex, ey);
        if (eyeSpan <= 1e-6) return 0f;
        double ux = ex / eyeSpan;
        double uy = ey / eyeSpan;
        double midX = (lx + rx) * aspect / 2.0;
        double midY = (ly + ry) / 2.0;
        double noseProj = ((noseX * aspect - midX) * ux + (noseY - midY) * uy);
        double leftDist = Math.abs(((leftCheekX * aspect - noseX * aspect) * ux + (leftCheekY - noseY) * uy));
        double rightDist = Math.abs(((rightCheekX * aspect - noseX * aspect) * ux + (rightCheekY - noseY) * uy));
        double cheekTotal = leftDist + rightDist;
        double asymmetry = cheekTotal > 1e-6 ? (leftDist - rightDist) / cheekTotal : (noseProj / eyeSpan);
        double clamped = Math.max(-1.0, Math.min(1.0, asymmetry));
        return (float) (clamped * 55.0);
    }

    static float estimatePitchDegrees(float lx, float ly, float rx, float ry,
                                      float noseX, float noseY,
                                      float chinX, float chinY, float aspect) {
        double ex = (rx - lx) * aspect;
        double ey = ry - ly;
        double eyeSpan = Math.hypot(ex, ey);
        if (eyeSpan <= 1e-6) return 0f;
        double vx = -ey / eyeSpan;
        double vy = ex / eyeSpan;
        double midX = (lx + rx) * aspect / 2.0;
        double midY = (ly + ry) / 2.0;
        double chinDown = (chinX * aspect - midX) * vx + (chinY - midY) * vy;
        double noseDown = (noseX * aspect - midX) * vx + (noseY - midY) * vy;
        if (chinDown <= 1e-6) return 0f;
        double ratio = noseDown / chinDown;
        // Positive pitch = chin up (matches right-handed Rx rotation in yawPitchFromTransformMatrix).
        return (float) Math.max(-45.0, Math.min(45.0, (0.46 - ratio) * 110.0));
    }

    private static float eyeAspectRatio(List<NormalizedLandmark> mesh, int outer, int inner,
                                        int u1, int d1, int u2, int d2, int u3, int d3, float aspect) {
        return eyeAspectRatio(
                mesh.get(outer).x(), mesh.get(outer).y(),
                mesh.get(inner).x(), mesh.get(inner).y(),
                mesh.get(u1).x(), mesh.get(u1).y(), mesh.get(d1).x(), mesh.get(d1).y(),
                mesh.get(u2).x(), mesh.get(u2).y(), mesh.get(d2).x(), mesh.get(d2).y(),
                mesh.get(u3).x(), mesh.get(u3).y(), mesh.get(d3).x(), mesh.get(d3).y(),
                aspect);
    }

    static float eyeAspectRatio(float c1x, float c1y, float c2x, float c2y,
                                float u1x, float u1y, float d1x, float d1y,
                                float u2x, float u2y, float d2x, float d2y,
                                float u3x, float u3y, float d3x, float d3y, float aspect) {
        double width = Math.hypot((c2x - c1x) * aspect, c2y - c1y);
        if (width <= 1e-6) return 0f;
        double v1 = Math.hypot((u1x - d1x) * aspect, u1y - d1y);
        double v2 = Math.hypot((u2x - d2x) * aspect, u2y - d2y);
        double v3 = Math.hypot((u3x - d3x) * aspect, u3y - d3y);
        return (float) ((v1 + v2 + v3) / (3.0 * width));
    }

    static float opennessFromEar(double ear) {
        if (!Double.isFinite(ear) || ear <= 0.10) return 0f;
        return (float) Math.min(1.0, (ear - 0.10) / 0.15);
    }

    record RegionError(String name, double weight, double meanError, double contribution) {}

    // Compute in image-space units and divide by the reference interocular distance.
    static double residual(PhotoEngine.Pose source, PhotoEngine.Pose reference) {
        return residual(source, reference, null);
    }

    static double residual(PhotoEngine.Pose source, PhotoEngine.Pose reference, List<RegionError> details) {
        if (source == null || reference == null || source.anchors() == null || reference.anchors() == null
                || source.anchors().size() != COORDINATE_COUNT || reference.anchors().size() != COORDINATE_COUNT) {
            return Double.POSITIVE_INFINITY;
        }
        double sourceAspect = source.widthOverHeight();
        double referenceAspect = reference.widthOverHeight();
        if (!Double.isFinite(sourceAspect) || sourceAspect <= 0
                || !Double.isFinite(referenceAspect) || referenceAspect <= 0) {
            return Double.POSITIVE_INFINITY;
        }
        double ux = (source.rightX() - source.leftX()) * sourceAspect;
        double uy = source.rightY() - source.leftY();
        double vx = (reference.rightX() - reference.leftX()) * referenceAspect;
        double vy = reference.rightY() - reference.leftY();
        double sourceSquared = ux * ux + uy * uy;
        double span = Math.hypot(vx, vy);
        if (sourceSquared <= 1e-12 || span <= 1e-6) {
            return Double.POSITIVE_INFINITY;
        }
        double a = (ux * vx + uy * vy) / sourceSquared;
        double b = (ux * vy - uy * vx) / sourceSquared;
        double sourceX = source.leftX() * sourceAspect + ux / 2;
        double sourceY = source.leftY() + uy / 2;
        double targetX = reference.leftX() * referenceAspect + vx / 2;
        double targetY = reference.leftY() + vy / 2;
        int coordinate = 0;
        double residual = 0;
        for (int region = 0; region < REGIONS.length; region++) {
            double error = 0;
            for (int index : REGIONS[region]) {
                double x = source.anchors().get(coordinate) * sourceAspect - sourceX;
                double targetAnchorX = reference.anchors().get(coordinate++) * referenceAspect - targetX;
                double y = source.anchors().get(coordinate) - sourceY;
                double targetAnchorY = reference.anchors().get(coordinate++) - targetY;
                error += Math.hypot(a * x - b * y - targetAnchorX, b * x + a * y - targetAnchorY);
            }
            double divisor = span * REGIONS[region].length;
            double contribution = WEIGHTS[region] * error / divisor;
            residual += contribution;
            if (details != null) {
                details.add(new RegionError(REGION_NAMES[region], WEIGHTS[region], error / divisor, contribution));
            }
        }
        return residual;
    }
}
