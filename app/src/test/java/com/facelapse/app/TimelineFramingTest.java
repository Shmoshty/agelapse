package com.facelapse.app;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class TimelineFramingTest {
    @Test
    public void clampsZoomAndOffsetsAndRoundTripsJson() throws Exception {
        TimelineFraming low = new TimelineFraming(10, -500, -250);
        assertEquals(TimelineFraming.MIN_ZOOM, low.zoom());
        assertEquals(-TimelineFraming.MAX_SHIFT, low.x());
        assertEquals(-TimelineFraming.MAX_SHIFT, low.y());

        TimelineFraming high = new TimelineFraming(900, 300, 999);
        assertEquals(TimelineFraming.MAX_ZOOM, high.zoom());
        assertEquals(TimelineFraming.MAX_SHIFT, high.x());
        assertEquals(TimelineFraming.MAX_SHIFT, high.y());

        TimelineFraming custom = new TimelineFraming(175, -24, 38);
        JSONObject json = custom.toJson();
        assertEquals(custom, TimelineFraming.fromJson(json));
        assertEquals(TimelineFraming.DEFAULT, TimelineFraming.fromJson(null));
    }

    @Test
    public void presentationClampsSpeedAndReadsFramingSafely() {
        TimelinePresentation fast = new TimelinePresentation(VideoExporter.Framing.LANDSCAPE, 99, TimelineFraming.DEFAULT);
        assertEquals(TimelinePresentation.MAX_SPEED, fast.speed());

        TimelinePresentation slow = new TimelinePresentation(VideoExporter.Framing.SQUARE, 0, TimelineFraming.DEFAULT);
        assertEquals(TimelinePresentation.MIN_SPEED, slow.speed());

        assertEquals(VideoExporter.Framing.VERTICAL, TimelinePresentation.readFraming("VERTICAL"));
        assertEquals(VideoExporter.Framing.PORTRAIT, TimelinePresentation.readFraming("UNKNOWN"));
        assertEquals(VideoExporter.Framing.PORTRAIT, TimelinePresentation.readFraming(null));
    }
}
