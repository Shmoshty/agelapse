package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker;

import java.util.ArrayList;
import java.util.List;

final class HermesAlignment {
    static final String MODEL = "hermes-face-landmarker.task";
    private static final int[][] REGIONS = {
            {33,133,362,263,168,6,197,195,5,4,1,2,98,327},
            {61,40,37,0,267,270,291,321,314,17,84,91,78,13,308,14},
            {160,159,158,144,145,153,385,386,387,380,374,373},
            {70,63,105,66,107,336,296,334,293,300},
            {234,93,132,58,172,136,150,149,176,148,152,377,400,378,379,365,397,288,361,323,454}
    };
    private static final String[] REGION_NAMES = {"Central face", "Mouth", "Eyelids", "Brows", "Jaw"};
    private static final double[] WEIGHTS = {0.40, 0.20, 0.18, 0.12, 0.10};
    static final int COORDINATE_COUNT = 2 * (14 + 16 + 12 + 10 + 21);

    static FaceLandmarker detector(Context context) {
        var base = BaseOptions.builder().setModelAssetPath(MODEL).build();
        var options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(base).setNumFaces(2)
                .setMinFaceDetectionConfidence(0.5f).setMinFacePresenceConfidence(0.5f).build();
        return FaceLandmarker.createFromOptions(context, options);
    }

    static PhotoEngine.Detection detect(Bitmap bitmap, FaceLandmarker detector) {
        var image = new BitmapImageBuilder(bitmap).build();
        try {
            var faces = detector.detect(image).faceLandmarks();
            List<PhotoEngine.DetectedFace> detected = new ArrayList<>();
            float aspect = bitmap.getWidth() / (float) bitmap.getHeight();
            for (var mesh : faces) {
                if (mesh.size() != 478) continue;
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
                var pose = Math.hypot((rx - lx) * aspect, ry - ly) > 1e-6
                        && anchors.stream().allMatch(Float::isFinite)
                        ? new PhotoEngine.Pose(lx, ly, rx, ry, 0, 0, 1, 12, aspect, List.copyOf(anchors)) : null;
                detected.add(new PhotoEngine.DetectedFace(pose, new float[]{left, top, right, bottom},
                        new float[]{mesh.get(1).x(), mesh.get(1).y()},
                        new float[]{mesh.get(17).x(), mesh.get(17).y()}));
            }
            String fallback = faces.isEmpty() ? "no_face" : faces.size() > 1 ? "multiple_faces"
                    : detected.isEmpty() || detected.get(0).pose() == null ? "invalid_landmarks" : null;
            return new PhotoEngine.Detection(List.copyOf(detected), fallback);
        } finally {
            image.close();
        }
    }

    record RegionError(String name, double weight, double meanError, double contribution) {}

    // Compute in image-space units and divide by the reference interocular distance.
    static double residual(PhotoEngine.Pose source, PhotoEngine.Pose reference) {
        return residual(source, reference, null);
    }

    static double residual(PhotoEngine.Pose source, PhotoEngine.Pose reference, List<RegionError> details) {
        double sourceAspect = source.widthOverHeight();
        double referenceAspect = reference.widthOverHeight();
        double ux = (source.rightX() - source.leftX()) * sourceAspect;
        double uy = source.rightY() - source.leftY();
        double vx = (reference.rightX() - reference.leftX()) * referenceAspect;
        double vy = reference.rightY() - reference.leftY();
        double sourceSquared = ux * ux + uy * uy;
        double span = Math.hypot(vx, vy);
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
