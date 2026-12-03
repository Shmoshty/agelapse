package com.facelapse.app;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class VideoExporterConfigTest {
    @Test
    public void allExportFramingPresetsAreMod16WithExactAspectRatios() {
        for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
            assertEquals(framing.name() + " width must be mod 16", 0, framing.width % 16);
            assertEquals(framing.name() + " height must be mod 16", 0, framing.height % 16);
        }
        assertEquals(3.0 / 4.0, VideoExporter.Framing.PORTRAIT.width / (double) VideoExporter.Framing.PORTRAIT.height, 1e-6);
        assertEquals(9.0 / 16.0, VideoExporter.Framing.VERTICAL.width / (double) VideoExporter.Framing.VERTICAL.height, 1e-6);
        assertEquals(1.0, VideoExporter.Framing.SQUARE.width / (double) VideoExporter.Framing.SQUARE.height, 1e-6);
        assertEquals(16.0 / 9.0, VideoExporter.Framing.LANDSCAPE.width / (double) VideoExporter.Framing.LANDSCAPE.height, 1e-6);
    }

    @Test
    public void decodeLimitScalesWithZoomAndCapsMemoryUse() {
        int base = VideoExporter.decodeLimitFor(TimelinePresentation.DEFAULT);
        assertTrue(base >= 1600 && base <= 2000);

        int zoomed = VideoExporter.decodeLimitFor(new TimelinePresentation(
                VideoExporter.Framing.LANDSCAPE, 6, new TimelineFraming(400, 0, 0)));
        assertEquals(3200, zoomed);

        int zoomedOut = VideoExporter.decodeLimitFor(new TimelinePresentation(
                VideoExporter.Framing.PORTRAIT, 6, new TimelineFraming(50, 0, 0)));
        assertTrue(zoomedOut >= 1600 && zoomedOut <= 2000);
    }

    @Test
    public void alignDimensionHonorsEncoderAlignment() {
        assertEquals(816, VideoExporter.alignDimension(810, 16));
        assertEquals(812, VideoExporter.alignDimension(810, 4));
        assertEquals(16, VideoExporter.alignDimension(4, 16));
    }

    @Test
    public void clampBitrateRespectsEncoderRange() {
        assertEquals(6_000_000, VideoExporter.clampBitrate(6_000_000, 1_000_000, 12_000_000));
        assertEquals(4_000_000, VideoExporter.clampBitrate(6_000_000, 500_000, 4_000_000));
        assertEquals(8_000_000, VideoExporter.clampBitrate(6_000_000, 8_000_000, 12_000_000));
    }
}
