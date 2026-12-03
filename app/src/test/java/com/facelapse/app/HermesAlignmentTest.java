package com.facelapse.app;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class HermesAlignmentTest {

    static PhotoEngine.Pose makePose(float lx, float ly, float rx, float ry,
                                     float openness, float sharpness, float aspect,
                                     double rotationRad, double scale, double dx, double dy,
                                     double mouthDelta) {
        return makePose(lx, ly, rx, ry, 0f, 0f, openness, sharpness, aspect, rotationRad, scale, dx, dy, mouthDelta);
    }

    static PhotoEngine.Pose makePose(float lx, float ly, float rx, float ry,
                                     float yaw, float pitch,
                                     float openness, float sharpness, float aspect,
                                     double rotationRad, double scale, double dx, double dy,
                                     double mouthDelta) {
        double cos = Math.cos(rotationRad) * scale;
        double sin = Math.sin(rotationRad) * scale;
        double midX = (lx + rx) * aspect / 2.0;
        double midY = (ly + ry) / 2.0;
        double nlx = (midX + cos * (lx * aspect - midX) - sin * (ly - midY) + dx) / aspect;
        double nly = midY + sin * (lx * aspect - midX) + cos * (ly - midY) + dy;
        double nrx = (midX + cos * (rx * aspect - midX) - sin * (ry - midY) + dx) / aspect;
        double nry = midY + sin * (rx * aspect - midX) + cos * (ry - midY) + dy;

        List<Float> anchors = new ArrayList<>(HermesAlignment.COORDINATE_COUNT);
        int points = HermesAlignment.COORDINATE_COUNT / 2;
        for (int i = 0; i < points; i++) {
            double angle = i * 2.0 * Math.PI / points;
            double px = 0.08 * Math.cos(angle);
            double py = 0.12 * Math.sin(angle);
            if (i >= 14 && i < 30) {
                py += mouthDelta;
            }
            double tx = (midX + cos * px - sin * py + dx) / aspect;
            double ty = midY + sin * px + cos * py + dy;
            anchors.add((float) tx);
            anchors.add((float) ty);
        }
        return new PhotoEngine.Pose((float) nlx, (float) nly, (float) nrx, (float) nry,
                yaw, pitch, openness, sharpness, aspect, List.copyOf(anchors));
    }

    @Test
    public void residualIsZeroForIdenticalAndSimilarityTransformedPoses() {
        PhotoEngine.Pose reference = makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        assertEquals(0.0, HermesAlignment.residual(reference, reference), 1e-6);

        PhotoEngine.Pose transformed = makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f,
                Math.toRadians(14), 1.35, 0.07, -0.05, 0);
        assertEquals(0.0, HermesAlignment.residual(transformed, reference), 1e-5);
    }

    @Test
    public void residualReportsWeightedRegionContributions() {
        PhotoEngine.Pose reference = makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose shiftedMouth = makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0.04);

        List<HermesAlignment.RegionError> details = new ArrayList<>();
        double total = HermesAlignment.residual(shiftedMouth, reference, details);
        assertEquals(5, details.size());
        double weightSum = details.stream().mapToDouble(HermesAlignment.RegionError::weight).sum();
        assertEquals(1.0, weightSum, 1e-9);
        assertTrue(total > 0.03);
        assertEquals("Mouth", details.get(1).name());
        assertEquals(total, details.get(1).contribution(), 1e-5);
    }

    @Test
    public void eyeAspectRatioDistinguishesOpenAndClosedEyes() {
        float openEar = HermesAlignment.eyeAspectRatio(
                0.30f, 0.40f, 0.40f, 0.40f,
                0.33f, 0.385f, 0.33f, 0.415f,
                0.35f, 0.385f, 0.35f, 0.415f,
                0.37f, 0.385f, 0.37f, 0.415f,
                1.0f);
        assertEquals(0.30f, openEar, 1e-4f);
        assertEquals(1.0f, HermesAlignment.opennessFromEar(openEar), 1e-4f);

        float closedEar = HermesAlignment.eyeAspectRatio(
                0.30f, 0.40f, 0.40f, 0.40f,
                0.33f, 0.396f, 0.33f, 0.404f,
                0.35f, 0.396f, 0.35f, 0.404f,
                0.37f, 0.396f, 0.37f, 0.404f,
                1.0f);
        assertEquals(0.08f, closedEar, 1e-4f);
        assertEquals(0.0f, HermesAlignment.opennessFromEar(closedEar), 1e-4f);
    }

    @Test
    public void yawAndPitchEstimatesFlagHeadTurnsAndTilts() {
        float frontalYaw = HermesAlignment.estimateYawDegrees(
                0.35f, 0.42f, 0.65f, 0.42f,
                0.50f, 0.55f,
                0.25f, 0.55f, 0.75f, 0.55f, 1.0f);
        assertEquals(0f, frontalYaw, 0.5f);

        float turnedYaw = HermesAlignment.estimateYawDegrees(
                0.35f, 0.42f, 0.65f, 0.42f,
                0.62f, 0.55f,
                0.25f, 0.55f, 0.72f, 0.55f, 1.0f);
        assertTrue(Math.abs(turnedYaw) > 25f);

        float neutralPitch = HermesAlignment.estimatePitchDegrees(
                0.35f, 0.40f, 0.65f, 0.40f,
                0.50f, 0.538f,
                0.50f, 0.70f, 1.0f);
        assertEquals(0f, neutralPitch, 1.0f);

        float chinUpPitch = HermesAlignment.estimatePitchDegrees(
                0.35f, 0.40f, 0.65f, 0.40f,
                0.50f, 0.46f,
                0.50f, 0.70f, 1.0f);
        assertTrue(Math.abs(chinUpPitch) > 20f);
    }

    @Test
    public void maxFacesSupportsGroupPhotos() {
        assertTrue(HermesAlignment.MAX_FACES >= 8);
    }
}
