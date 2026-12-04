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
    public void adjustPoseAppliesShiftZoomAndTiltInExpectedDirections() {
        PhotoEngine.Pose base = PhotoEngine.defaultManualPose(0.75f);

        // Identity preserves eyes exactly.
        PhotoEngine.Pose identity = PhotoEngine.adjustPose(base, 0f, 0f, 1f, 0f);
        assertEquals(base.leftX(), identity.leftX(), 1e-5f);
        assertEquals(base.leftY(), identity.leftY(), 1e-5f);
        assertEquals(base.rightX(), identity.rightX(), 1e-5f);
        assertEquals(base.rightY(), identity.rightY(), 1e-5f);

        // Positive dx shifts rendered photo right -> source eye midpoint moves left (smaller X).
        PhotoEngine.Pose rightShift = PhotoEngine.adjustPose(base, 0.10f, 0f, 1f, 0f);
        assertTrue(rightShift.leftX() < base.leftX());
        assertTrue(rightShift.rightX() < base.rightX());
        assertEquals(base.leftY(), rightShift.leftY(), 1e-5f);

        // Positive dy shifts rendered photo down -> source eye midpoint moves up (smaller Y).
        PhotoEngine.Pose downShift = PhotoEngine.adjustPose(base, 0f, 0.10f, 1f, 0f);
        assertTrue(downShift.leftY() < base.leftY());
        assertTrue(downShift.rightY() < base.rightY());
        assertEquals(base.leftX(), downShift.leftX(), 1e-5f);

        // Zoom in (> 1) shrinks source eye span by 1 / scale while keeping midpoint fixed.
        PhotoEngine.Pose zoomedIn = PhotoEngine.adjustPose(base, 0f, 0f, 1.25f, 0f);
        double baseSpan = base.rightX() - base.leftX();
        double zoomedSpan = zoomedIn.rightX() - zoomedIn.leftX();
        assertEquals(baseSpan / 1.25, zoomedSpan, 1e-5);
        assertEquals((base.leftX() + base.rightX()) / 2f, (zoomedIn.leftX() + zoomedIn.rightX()) / 2f, 1e-5f);

        // Positive tilt (+10 deg clockwise rendered rotation) rotates source eye vector CCW (right eye higher = smaller Y).
        PhotoEngine.Pose tilted = PhotoEngine.adjustPose(base, 0f, 0f, 1f, 10f);
        assertTrue(tilted.rightY() < tilted.leftY());
        double angleDeg = Math.toDegrees(Math.atan2(
                tilted.rightY() - tilted.leftY(),
                (tilted.rightX() - tilted.leftX()) * base.widthOverHeight()));
        assertEquals(-10.0, angleDeg, 1e-3);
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
