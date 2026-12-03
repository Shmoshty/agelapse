package com.facelapse.app;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
        assertTrue("Chin-up pitch should be positive (matching 3D Rx)", chinUpPitch > 20f);
    }

    @Test
    public void classifyDetectionIgnoresSubThresholdBackgroundFaces() {
        // 1 valid foreground face + 1 tiny sub-threshold background face -> accepted as clean single face!
        assertNull(HermesAlignment.classifyDetection(true, 1, true));
        assertEquals("multiple_faces", HermesAlignment.classifyDetection(true, 2, false));
        assertEquals("eye_span_too_small", HermesAlignment.classifyDetection(true, 0, true));
        assertEquals("invalid_landmarks", HermesAlignment.classifyDetection(true, 0, false));
        assertEquals("no_face", HermesAlignment.classifyDetection(false, 0, false));
    }

    @Test
    public void maxFacesSupportsGroupPhotos() {
        assertTrue(HermesAlignment.MAX_FACES >= 8);
    }

    @Test
    public void yawPitchFromTransformMatrixMatches3dRotations() {
        float[] identity = new float[]{
                1, 0, 0, 0,
                0, 1, 0, 0,
                0, 0, 1, 0,
                0, 0, 0, 1
        };
        float[] zero = HermesAlignment.yawPitchFromTransformMatrix(identity);
        assertNotNull(zero);
        assertEquals(0f, zero[0], 1e-4f);
        assertEquals(0f, zero[1], 1e-4f);

        // Pure 30-degree yaw rotation around Y axis (column-major).
        double yRad = Math.toRadians(30);
        float cy = (float) Math.cos(yRad);
        float sy = (float) Math.sin(yRad);
        float[] yawMatrix = new float[]{
                cy, 0, -sy, 0,
                0, 1, 0, 0,
                sy, 0, cy, 0,
                0, 0, 0, 1
        };
        float[] yawOnly = HermesAlignment.yawPitchFromTransformMatrix(yawMatrix);
        assertNotNull(yawOnly);
        assertEquals(30f, Math.abs(yawOnly[0]), 0.1f);
        assertEquals(0f, Math.abs(yawOnly[1]), 0.1f);

        // Pure 25-degree pitch rotation around X axis (column-major).
        double pRad = Math.toRadians(25);
        float cp = (float) Math.cos(pRad);
        float sp = (float) Math.sin(pRad);
        float[] pitchMatrix = new float[]{
                1, 0, 0, 0,
                0, cp, sp, 0,
                0, -sp, cp, 0,
                0, 0, 0, 1
        };
        float[] pitchOnly = HermesAlignment.yawPitchFromTransformMatrix(pitchMatrix);
        assertNotNull(pitchOnly);
        assertEquals(0f, Math.abs(pitchOnly[0]), 0.1f);
        assertEquals(25f, Math.abs(pitchOnly[1]), 0.1f);

        assertNull(HermesAlignment.yawPitchFromTransformMatrix(null));
        assertNull(HermesAlignment.yawPitchFromTransformMatrix(new float[]{1, 2, 3}));
        float[] nanMatrix = identity.clone();
        nanMatrix[8] = Float.NaN;
        assertNull(HermesAlignment.yawPitchFromTransformMatrix(nanMatrix));

        // Combined Rz(45°) * Ry(30°) * Rx(25°): in-plane roll must NOT cross-talk into yaw or pitch.
        double rRad = Math.toRadians(45);
        float cr = (float) Math.cos(rRad);
        float sr = (float) Math.sin(rRad);
        // Column-major Rz * (Ry * Rx)
        float[] combined = multiply4x4(
                new float[]{cr, sr, 0, 0, -sr, cr, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1},
                multiply4x4(yawMatrix, pitchMatrix));
        float[] unrolled = HermesAlignment.yawPitchFromTransformMatrix(combined);
        assertNotNull(unrolled);
        assertEquals(30f, unrolled[0], 0.1f);
        assertEquals(25f, unrolled[1], 0.1f);
    }

    private static float[] multiply4x4(float[] a, float[] b) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) {
                    sum += a[k * 4 + row] * b[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }

    @Test
    public void residualGuardsZeroEyeSpan() {
        PhotoEngine.Pose valid = makePose(0.35f, 0.42f, 0.65f, 0.42f, 0.9f, 10f, 0.75f, 0, 1.0, 0, 0, 0);
        PhotoEngine.Pose degenerate = new PhotoEngine.Pose(0.5f, 0.5f, 0.5f, 0.5f,
                0f, 0f, 0.9f, 10f, 0.75f, valid.anchors());
        assertEquals(Double.POSITIVE_INFINITY, HermesAlignment.residual(degenerate, valid), 0.0);
        assertEquals(Double.POSITIVE_INFINITY, HermesAlignment.residual(valid, degenerate), 0.0);
    }
}
