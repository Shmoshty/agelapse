package com.facelapse.app;

import android.graphics.Bitmap;

import java.io.IOException;

/** Stub for shipping release builds, which always bundle the Hermes face landmarker. */
final class LegacyFaceDetector implements AutoCloseable {
    static LegacyFaceDetector create() {
        return null;
    }

    PhotoEngine.Detection detect(Bitmap bitmap) throws Exception {
        throw new IOException("The Hermes face model is required in this build.");
    }

    @Override public void close() {}
}
