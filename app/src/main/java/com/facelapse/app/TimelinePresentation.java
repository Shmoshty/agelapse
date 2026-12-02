package com.facelapse.app;

import android.graphics.Matrix;

record TimelinePresentation(VideoExporter.Framing framing, int speed, TimelineFraming crop) {
    static final int MIN_SPEED = 1;
    static final int MAX_SPEED = 30;
    static final TimelinePresentation DEFAULT = new TimelinePresentation(
            VideoExporter.Framing.PORTRAIT, 6, TimelineFraming.DEFAULT);

    TimelinePresentation {
        speed = Math.min(MAX_SPEED, Math.max(MIN_SPEED, speed));
    }

    int zoom() {
        return crop.zoom();
    }

    void mapAlignedFrame(Matrix matrix, float sourceWidth, float sourceHeight, float width, float height) {
        mapAlignedFrame(matrix, sourceWidth, sourceHeight, width, height, 100);
        crop.apply(matrix, width, height);
    }

    static VideoExporter.Framing readFraming(String value) {
        if (value != null) {
            for (VideoExporter.Framing framing : VideoExporter.Framing.values()) {
                if (framing.name().equals(value)) return framing;
            }
        }
        return DEFAULT.framing();
    }

    static void mapAlignedFrame(Matrix matrix, float sourceWidth, float sourceHeight,
                                float width, float height, int zoom) {
        float scale = Math.max(width / sourceWidth, height / sourceHeight) * zoom / 100f;
        matrix.setScale(scale, scale);
        matrix.postTranslate((width - sourceWidth * scale) / 2f, (height - sourceHeight * scale) / 2f);
    }
}
