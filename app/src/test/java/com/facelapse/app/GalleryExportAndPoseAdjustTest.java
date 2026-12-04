package com.facelapse.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class GalleryExportAndPoseAdjustTest {
    @Rule
    public final TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void sniffExtensionAndGalleryFormatFallbackHandleAllSupportedTypes() throws Exception {
        File jpg = writeBytes("a.bin", new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0});
        File png = writeBytes("b.bin", new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        File webp = writeBytes("c.bin", "RIFF1234WEBP".getBytes(StandardCharsets.US_ASCII));
        File heic = writeBytes("d.bin", new byte[]{0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'h', 'e', 'i', 'c'});
        File avif = writeBytes("e.bin", new byte[]{0, 0, 0, 0x1C, 'f', 't', 'y', 'p', 'a', 'v', 'i', 'f'});
        File bmp = writeBytes("f.bin", new byte[]{'B', 'M', 0, 0, 0, 0});
        File junk = writeBytes("g.bin", "not-an-image".getBytes(StandardCharsets.US_ASCII));

        assertEquals("jpg", ProjectBackup.sniffExtensionOrNull(jpg));
        assertEquals("png", ProjectBackup.sniffExtensionOrNull(png));
        assertEquals("webp", ProjectBackup.sniffExtensionOrNull(webp));
        assertEquals("heic", ProjectBackup.sniffExtensionOrNull(heic));
        assertEquals("avif", ProjectBackup.sniffExtensionOrNull(avif));
        assertEquals("bmp", ProjectBackup.sniffExtensionOrNull(bmp));
        assertNull(ProjectBackup.sniffExtensionOrNull(junk));

        // When BitmapFactory decodedMime is null (e.g. AVIF/HEIC without extension), fallback must resolve cleanly.
        assertFormat("jpg", "image/jpeg", GalleryExport.resolveFormat(jpg, null));
        assertFormat("png", "image/png", GalleryExport.resolveFormat(png, null));
        assertFormat("webp", "image/webp", GalleryExport.resolveFormat(webp, null));
        assertFormat("heic", "image/heic", GalleryExport.resolveFormat(heic, null));
        assertFormat("avif", "image/avif", GalleryExport.resolveFormat(avif, null));
        assertFormat("bmp", "image/bmp", GalleryExport.resolveFormat(bmp, null));
        assertNull(GalleryExport.resolveFormat(junk, null));

        // Explicit decoded MIME takes precedence.
        assertFormat("jpg", "image/jpeg", GalleryExport.resolveFormat(junk, "image/jpeg"));
        assertFormat("png", "image/png", GalleryExport.resolveFormat(junk, "image/png"));
    }

    @Test
    public void adjustPosePreservesLandmarksAndAnchorsWhileShiftingEffectiveEyes() throws Exception {
        PhotoEngine.Pose base = HermesAlignmentTest.makePose(
                0.365f, 0.42f, 0.635f, 0.42f, 0.9f, 10f, 0.75f, 0, 1, 0, 0, 0);

        // Zero-change adjustment returns base with landmarks and Hermes anchors intact.
        PhotoEngine.Pose identity = PhotoEngine.adjustPose(base, 0f, 0f, 1f, 0f);
        assertEquals(base, identity);
        assertNotNull(identity.anchors());
        assertEquals(0.0, HermesAlignment.residual(identity, base), 1e-6);

        // Positive dx shifts rendered photo right -> effective source eye midpoint moves left (smaller X),
        // while detected landmarks and Hermes anchors remain unchanged for ranking.
        PhotoEngine.Pose rightShift = PhotoEngine.adjustPose(base, 0.10f, 0f, 1f, 0f);
        assertEquals(base.leftX(), rightShift.leftX(), 1e-6f);
        assertEquals(base.anchors(), rightShift.anchors());
        assertEquals(0.0, HermesAlignment.residual(rightShift, base), 1e-6);
        float[] rightEyes = PhotoEngine.effectiveEyes(rightShift);
        assertTrue(rightEyes[0] < base.leftX());
        assertTrue(rightEyes[2] < base.rightX());
        assertEquals(base.leftY(), rightEyes[1], 1e-5f);

        // Positive dy shifts rendered photo down -> effective source eye midpoint moves up (smaller Y).
        PhotoEngine.Pose downShift = PhotoEngine.adjustPose(base, 0f, 0.10f, 1f, 0f);
        float[] downEyes = PhotoEngine.effectiveEyes(downShift);
        assertTrue(downEyes[1] < base.leftY());
        assertTrue(downEyes[3] < base.rightY());
        assertEquals(base.leftX(), downEyes[0], 1e-5f);

        // Zoom in (> 1) shrinks effective source eye span by 1 / scale while keeping midpoint fixed.
        PhotoEngine.Pose zoomedIn = PhotoEngine.adjustPose(base, 0f, 0f, 1.25f, 0f);
        float[] zoomEyes = PhotoEngine.effectiveEyes(zoomedIn);
        double baseSpan = base.rightX() - base.leftX();
        double zoomedSpan = zoomEyes[2] - zoomEyes[0];
        assertEquals(baseSpan / 1.25, zoomedSpan, 1e-5);
        assertEquals((base.leftX() + base.rightX()) / 2f, (zoomEyes[0] + zoomEyes[2]) / 2f, 1e-5f);

        // Positive tilt (+10 deg clockwise rendered rotation) rotates effective eye vector CCW (right eye higher = smaller Y).
        PhotoEngine.Pose tilted = PhotoEngine.adjustPose(base, 0f, 0f, 1f, 10f);
        float[] tiltEyes = PhotoEngine.effectiveEyes(tilted);
        assertTrue(tiltEyes[3] < tiltEyes[1]);
        double angleDeg = Math.toDegrees(Math.atan2(
                tiltEyes[3] - tiltEyes[1],
                (tiltEyes[2] - tiltEyes[0]) * base.widthOverHeight()));
        assertEquals(-10.0, angleDeg, 1e-3);

        // JSON serialization round-trips CropAdjust and preserves anchors.
        PhotoEngine.Pose combined = PhotoEngine.adjustPose(base, 0.05f, -0.04f, 1.12f, -6.5f);
        PhotoEngine.Pose roundTripped = PhotoEngine.Pose.fromJson(combined.toJson());
        assertEquals(combined, roundTripped);
        assertEquals(base.anchors(), roundTripped.anchors());
        assertEquals(0.05f, roundTripped.cropAdjust().dx(), 1e-5f);
        assertEquals(-0.04f, roundTripped.cropAdjust().dy(), 1e-5f);
        assertEquals(1.12f, roundTripped.cropAdjust().scale(), 1e-5f);
        assertEquals(-6.5f, roundTripped.cropAdjust().tiltDeg(), 1e-4f);
    }

    @Test
    public void targetEyesReflectsBaseplateCropAdjustAndOutputFpsHasZeroCadenceJudder() {
        PhotoEngine.Pose base = PhotoEngine.defaultManualPose(0.75f);
        float[] neutral = PhotoEngine.targetEyes(base, 540, 720);

        // Shifting baseplate right/down moves targetEyes right/down.
        PhotoEngine.Pose shifted = PhotoEngine.adjustPose(base, 0.10f, 0.08f, 1f, 0f);
        float[] shiftedTarget = PhotoEngine.targetEyes(shifted, 540, 720);
        assertTrue(shiftedTarget[0] > neutral[0] + 40f);
        assertTrue(shiftedTarget[1] > neutral[1] + 30f);

        // Zooming baseplate in widens target eye span by the zoom factor.
        PhotoEngine.Pose zoomed = PhotoEngine.adjustPose(base, 0f, 0f, 1.25f, 0f);
        float[] zoomedTarget = PhotoEngine.targetEyes(zoomed, 540, 720);
        double neutralSpan = Math.hypot(neutral[2] - neutral[0], neutral[3] - neutral[1]);
        double zoomedSpan = Math.hypot(zoomedTarget[2] - zoomedTarget[0], zoomedTarget[3] - zoomedTarget[1]);
        assertEquals(neutralSpan * 1.25, zoomedSpan, 0.5);

        // Tilting baseplate clockwise (+10 deg) tilts targetEyes clockwise (right eye lower = larger Y).
        PhotoEngine.Pose tilted = PhotoEngine.adjustPose(base, 0f, 0f, 1f, 10f);
        float[] tiltedTarget = PhotoEngine.targetEyes(tilted, 540, 720);
        assertTrue(tiltedTarget[3] > tiltedTarget[1]);
        double angle = Math.toDegrees(Math.atan2(
                tiltedTarget[3] - tiltedTarget[1], tiltedTarget[2] - tiltedTarget[0]));
        assertEquals(10.0, angle, 0.1);

        // Every speed 1..30 selects an output FPS in [24, 60] that is an exact integer multiple of speed.
        for (int speed = 1; speed <= 30; speed++) {
            int fps = VideoExporter.outputFpsFor(speed);
            assertTrue("fps=" + fps + " for speed=" + speed, fps >= 24 && fps <= 60);
            assertEquals("fps=" + fps + " not exact multiple of speed=" + speed, 0, fps % speed);
        }
    }

    @Test
    public void centralFaceProcrustesAlignmentReducesChinWobbleAndPreservesSimilarity() {
        // Realistic T-zone geometry for MediaPipe REGIONS[0]:
        // left eye (33,133), right eye (362,263), nose bridge (168,6,197,195,5,4,1), nose base/wings (2,98,327).
        float[][] central = {
                {0.30f, 0.42f}, {0.40f, 0.42f}, {0.60f, 0.42f}, {0.70f, 0.42f},
                {0.50f, 0.41f}, {0.50f, 0.44f}, {0.50f, 0.47f}, {0.50f, 0.50f},
                {0.50f, 0.52f}, {0.50f, 0.54f}, {0.50f, 0.55f},
                {0.50f, 0.56f}, {0.44f, 0.55f}, {0.56f, 0.55f}
        };
        java.util.List<Float> refAnchors = new java.util.ArrayList<>(HermesAlignment.COORDINATE_COUNT);
        for (float[] pt : central) {
            refAnchors.add(pt[0]);
            refAnchors.add(pt[1]);
        }
        while (refAnchors.size() < HermesAlignment.COORDINATE_COUNT) {
            refAnchors.add(0.50f);
            refAnchors.add(0.60f);
        }
        PhotoEngine.Pose ref = new PhotoEngine.Pose(
                0.35f, 0.42f, 0.65f, 0.42f, 0f, 0f, 0.9f, 10f, 0.75f, refAnchors);

        // Simulate realistic right-eye landmark jitter (+0.020 normalized Y on right eye only)
        // while the remaining central-face landmarks (left eye + nose bridge/base) are accurate.
        java.util.List<Float> jitteredAnchors = new java.util.ArrayList<>(refAnchors);
        // Right eye corners in REGIONS[0] are anchor indices 2 and 3.
        jitteredAnchors.set(2 * 2 + 1, jitteredAnchors.get(2 * 2 + 1) + 0.020f);
        jitteredAnchors.set(3 * 2 + 1, jitteredAnchors.get(3 * 2 + 1) + 0.020f);
        PhotoEngine.Pose jittered = new PhotoEngine.Pose(
                ref.leftX(), ref.leftY(), ref.rightX(), ref.rightY() + 0.020f,
                ref.yaw(), ref.pitch(), ref.openness(), ref.sharpness(), ref.widthOverHeight(), jitteredAnchors);
        PhotoEngine.Pose jitteredTwoEyeOnly = new PhotoEngine.Pose(
                ref.leftX(), ref.leftY(), ref.rightX(), ref.rightY() + 0.020f,
                ref.yaw(), ref.pitch(), ref.openness(), ref.sharpness(), ref.widthOverHeight(), null);

        float sw = 900f;
        float sh = 1200f;
        int outW = PhotoEngine.PREVIEW_WIDTH;
        int outH = PhotoEngine.PREVIEW_HEIGHT;

        float[] procrustes = PhotoEngine.alignmentMatrixValues(jittered, ref, sw, sh, outW, outH);
        float[] twoEye = PhotoEngine.alignmentMatrixValues(jitteredTwoEyeOnly, ref, sw, sh, outW, outH);
        float[] ideal = PhotoEngine.alignmentMatrixValues(ref, ref, sw, sh, outW, outH);

        // Procrustes matrix must be an orientation-preserving similarity (zero shear).
        assertEquals(procrustes[0], procrustes[4], 1e-5f);
        assertEquals(procrustes[1], -procrustes[3], 1e-5f);
        assertTrue(procrustes[0] * procrustes[4] - procrustes[1] * procrustes[3] > 0f);

        // Measure chin displacement (chin sits around x=0.50, y=0.72 in normalized source space).
        float chinX = 0.50f * sw;
        float chinY = 0.72f * sh;
        double idealX = ideal[0] * chinX + ideal[1] * chinY + ideal[2];
        double idealY = ideal[3] * chinX + ideal[4] * chinY + ideal[5];
        double procErr = Math.hypot(
                (procrustes[0] * chinX + procrustes[1] * chinY + procrustes[2]) - idealX,
                (procrustes[3] * chinX + procrustes[4] * chinY + procrustes[5]) - idealY);
        double twoEyeErr = Math.hypot(
                (twoEye[0] * chinX + twoEye[1] * chinY + twoEye[2]) - idealX,
                (twoEye[3] * chinX + twoEye[4] * chinY + twoEye[5]) - idealY);

        assertTrue("Expected Procrustes chin error (" + procErr + ") to be < 40% of 2-eye error (" + twoEyeErr + ")",
                procErr < twoEyeErr * 0.40);

        // Manual CropAdjust on a 14-point Procrustes frame shifts output right by +dx.
        PhotoEngine.Pose shifted = PhotoEngine.adjustPose(ref, 0.10f, 0f, 1f, 0f);
        float[] shiftedM = PhotoEngine.alignmentMatrixValues(shifted, ref, sw, sh, outW, outH);
        double shiftedChinX = shiftedM[0] * chinX + shiftedM[1] * chinY + shiftedM[2];
        assertTrue(shiftedChinX > idealX + 40.0);

        // Self-baseplate with CropAdjust maps raw eyes onto targetEyes(adjustedBaseplate) cleanly.
        float[] adjBaseM = PhotoEngine.alignmentMatrixValues(shifted, shifted, sw, sh, outW, outH);
        float[] adjTargetEyes = PhotoEngine.targetEyes(shifted, outW, outH);
        double mappedLeftX = adjBaseM[0] * (shifted.leftX() * sw) + adjBaseM[1] * (shifted.leftY() * sh) + adjBaseM[2];
        double mappedLeftY = adjBaseM[3] * (shifted.leftX() * sw) + adjBaseM[4] * (shifted.leftY() * sh) + adjBaseM[5];
        assertEquals(adjTargetEyes[0], mappedLeftX, 0.25);
        assertEquals(adjTargetEyes[1], mappedLeftY, 0.25);
    }

    private File writeBytes(String name, byte[] data) throws Exception {
        File file = new File(temp.getRoot(), name);
        Files.write(file.toPath(), data);
        return file;
    }

    private static void assertFormat(String expectedExt, String expectedMime, GalleryExport.Format actual) {
        assertNotNull(actual);
        assertEquals(expectedExt, actual.extension());
        assertEquals(expectedMime, actual.mime());
    }
}
