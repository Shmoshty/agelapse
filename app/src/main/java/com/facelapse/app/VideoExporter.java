package com.facelapse.app;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

final class VideoExporter {
    private static final int OUTPUT_FPS = 30;
    private static final int MIN_DECODE_LIMIT = 1600;
    private static final int MAX_DECODE_LIMIT = 3200;

    enum Framing {
        // Every preset uses mod-16 dimensions so hardware AVC encoders accept them cleanly.
        PORTRAIT("Portrait · 3:4", 816, 1088),
        VERTICAL("Vertical · 9:16", 720, 1280),
        SQUARE("Square · 1:1", 1088, 1088),
        LANDSCAPE("Landscape · 16:9", 1280, 720);

        final String label;
        final int width;
        final int height;

        Framing(String label, int width, int height) {
            this.label = label;
            this.width = width;
            this.height = height;
        }

        @Override public String toString() { return label; }
    }

    private static final int DEFAULT_BITRATE = 6_000_000;
    private static final int MAX_TARGET_BITRATE = 14_000_000;

    record EncoderPlan(String codecName, int width, int height, int bitrate, boolean hardware) {}

    /**
     * Picks an output frame rate in [24, 60] that is an exact integer multiple of photosPerSecond
     * so every photo holds for an identical duration with zero 33ms/67ms cadence judder.
     */
    static int outputFpsFor(int photosPerSecond) {
        int speed = Math.max(1, Math.min(60, photosPerSecond));
        if (OUTPUT_FPS % speed == 0) return OUTPUT_FPS;
        for (int mult = 1; mult * speed <= 60; mult++) {
            int candidate = mult * speed;
            if (candidate >= 24) return candidate;
        }
        return OUTPUT_FPS;
    }

    /** Scales target AVC bitrate with output pixels and photo speed (high-speed timelapses have low inter-frame redundancy). */
    static int desiredBitrateFor(int width, int height, int photosPerSecond) {
        double areaScale = Math.max(0.75, (width * (double) height) / (1080.0 * 1440.0));
        double speedScale = 1.0 + Math.max(0, photosPerSecond - 6) * 0.045;
        int target = (int) Math.round(DEFAULT_BITRATE * areaScale * speedScale);
        return Math.max(DEFAULT_BITRATE, Math.min(MAX_TARGET_BITRATE, target));
    }

    /** Estimates temp MP4 disk headroom needed before rendering starts. */
    static long estimatedRequiredBytes(int frameCount, TimelinePresentation presentation) {
        Framing framing = presentation.framing();
        int bitrate = desiredBitrateFor(framing.width, framing.height, presentation.speed());
        double seconds = Math.max(1.0, frameCount / (double) Math.max(1, presentation.speed()));
        long estimatedVideoBytes = (long) Math.ceil(seconds * (bitrate / 8.0) * 1.25);
        return estimatedVideoBytes + 32L * 1024 * 1024;
    }

    /** Non-retryable error reading/rendering a source frame (should not trigger codec fallback retries). */
    static final class FrameRenderException extends IOException {
        FrameRenderException(Throwable cause) {
            super(cause.getMessage() != null ? cause.getMessage() : "Couldn't render a timeline photo.", cause);
        }
    }

    static int clampBitrate(int desired, int minBitrate, int maxBitrate) {
        int lo = Math.max(1, minBitrate);
        int hi = Math.max(lo, maxBitrate);
        return Math.max(lo, Math.min(hi, desired));
    }

    static int decodeLimitFor(TimelinePresentation presentation) {
        Framing framing = presentation.framing();
        int maxOutput = Math.max(framing.width, framing.height);
        float zoomScale = Math.max(1f, presentation.zoom() / 100f);
        int target = Math.round(maxOutput * zoomScale * 1.5f);
        return Math.max(MIN_DECODE_LIMIT, Math.min(MAX_DECODE_LIMIT, target));
    }

    static int alignDimension(int size, int alignment) {
        int step = Math.max(2, alignment);
        int rounded = Math.round(size / (float) step) * step;
        return Math.max(step, rounded);
    }

    static void export(ProjectStore store, List<ProjectStore.Frame> frames, TimelinePresentation presentation,
                       File output, Consumer<Integer> progress) throws Exception {
        export(store, frames, presentation, output, progress, () -> false);
    }

    static void export(ProjectStore store, List<ProjectStore.Frame> frames, TimelinePresentation presentation,
                       File output, Consumer<Integer> progress, BooleanSupplier cancelled) throws Exception {
        Framing framing = presentation.framing();
        if (frames.isEmpty()) throw new IOException("There are no photos in that range.");
        if (cancelled.getAsBoolean()) throw new CancellationException("Video export cancelled.");

        int outputFps = outputFpsFor(presentation.speed());
        List<EncoderPlan> candidates = selectEncoders(framing.width, framing.height, presentation.speed(), outputFps);
        int decodeLimit = decodeLimitFor(presentation);
        Exception lastError = null;
        for (EncoderPlan plan : candidates) {
            if (cancelled.getAsBoolean()) throw new CancellationException("Video export cancelled.");
            try {
                exportWithPlan(store, frames, presentation, output, progress, cancelled, plan, decodeLimit, outputFps);
                return;
            } catch (CancellationException userCancelled) {
                throw userCancelled;
            } catch (FrameRenderException renderError) {
                output.delete();
                if (renderError.getCause() instanceof IOException io) throw io;
                throw renderError;
            } catch (IOException | RuntimeException encoderError) {
                android.util.Log.w("Facelapse", "Export failed with encoder " + plan.codecName()
                        + " (" + plan.width() + "x" + plan.height() + "); trying fallback", encoderError);
                lastError = encoderError;
                output.delete();
            }
        }
        if (lastError instanceof IOException io) throw io;
        throw new IOException("No compatible H.264 video encoder succeeded on this device.", lastError);
    }

    private static void exportWithPlan(ProjectStore store, List<ProjectStore.Frame> frames,
                                       TimelinePresentation presentation, File output,
                                       Consumer<Integer> progress, BooleanSupplier cancelled,
                                       EncoderPlan plan, int decodeLimit, int outputFps) throws IOException {
        MediaCodec codec = null;
        Surface surface = null;
        MediaMuxer muxer = null;
        boolean started = false;
        boolean success = false;
        int width = plan.width();
        int height = plan.height();
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, plan.bitrate());
            format.setInteger(MediaFormat.KEY_FRAME_RATE, outputFps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709);
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);

            codec = plan.codecName() != null
                    ? MediaCodec.createByCodecName(plan.codecName())
                    : MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            codec.start();
            started = true;

            Muxing drain = new Muxing(codec, muxer);
            try (EncoderSurface renderer = new EncoderSurface(surface)) {
                int videoFrame = 0;
                for (int i = 0; i < frames.size(); i++) {
                    if (cancelled.getAsBoolean()) throw new CancellationException("Video export cancelled.");
                    ProjectStore.Frame frame = frames.get(i);
                    Bitmap bitmap;
                    try {
                        bitmap = PhotoEngine.renderTimeline(store.original(frame), frame.pose(), store.alignment(),
                                presentation, width, height, decodeLimit);
                    } catch (IOException | RuntimeException renderError) {
                        throw new FrameRenderException(renderError);
                    }
                    try {
                        renderer.load(bitmap);
                    } finally {
                        bitmap.recycle();
                    }
                    int next = (int) Math.round((i + 1) * (double) outputFps / presentation.speed());
                    while (videoFrame < next) {
                        if (cancelled.getAsBoolean()) throw new CancellationException("Video export cancelled.");
                        drain.read(false, cancelled);
                        renderer.frame(videoFrame * 1_000_000_000L / outputFps, width, height);
                        videoFrame++;
                    }
                    progress.accept(i + 1);
                }
                codec.signalEndOfInputStream();
                drain.read(true, cancelled);
            }
            if (drain.track < 0) throw new IOException("The video encoder produced no output.");
            muxer.stop();
            success = true;
        } finally {
            try {
                if (started && codec != null) codec.stop();
            } catch (RuntimeException ignored) {
                // Ensure release still runs if stopping a failed or cancelled codec throws.
            } finally {
                if (codec != null) {
                    try {
                        codec.release();
                    } catch (RuntimeException ignored) {}
                }
                if (surface != null) {
                    try {
                        surface.release();
                    } catch (RuntimeException ignored) {}
                }
                if (muxer != null) {
                    try {
                        muxer.release();
                    } catch (RuntimeException ignored) {
                        // Muxer may not have started if cancelled early.
                    }
                }
                if (!success) output.delete();
            }
        }
    }

    private static List<EncoderPlan> selectEncoders(int desiredWidth, int desiredHeight, int speed, int outputFps) {
        int desiredBitrate = desiredBitrateFor(desiredWidth, desiredHeight, speed);
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        List<EncoderPlan> hardwareRate = new ArrayList<>();
        List<EncoderPlan> hardwareSize = new ArrayList<>();
        List<EncoderPlan> softwareRate = new ArrayList<>();
        List<EncoderPlan> softwareSize = new ArrayList<>();
        for (MediaCodecInfo info : codecs) {
            if (!info.isEncoder()) continue;
            MediaCodecInfo.CodecCapabilities capabilities = avcCapabilities(info);
            if (capabilities == null || !supportsSurfaceInput(capabilities)) continue;
            MediaCodecInfo.VideoCapabilities video = capabilities.getVideoCapabilities();
            if (video == null) continue;
            boolean hardware = info.isHardwareAccelerated();
            android.util.Range<Integer> bitrateRange = video.getBitrateRange();
            int bitrate = bitrateRange != null
                    ? clampBitrate(desiredBitrate, bitrateRange.getLower(), bitrateRange.getUpper())
                    : desiredBitrate;

            int width = desiredWidth;
            int height = desiredHeight;
            boolean exactSize = video.isSizeSupported(width, height);
            if (!exactSize) {
                width = alignDimension(desiredWidth, video.getWidthAlignment());
                height = alignDimension(desiredHeight, video.getHeightAlignment());
                if (!video.isSizeSupported(width, height)) continue;
            }
            EncoderPlan plan = new EncoderPlan(info.getName(), width, height, bitrate, hardware);
            boolean rateSupported = video.areSizeAndRateSupported(width, height, outputFps);
            if (hardware) {
                if (rateSupported) hardwareRate.add(plan);
                else hardwareSize.add(plan);
            } else {
                if (rateSupported) softwareRate.add(plan);
                else softwareSize.add(plan);
            }
        }
        List<EncoderPlan> ordered = new ArrayList<>();
        ordered.addAll(hardwareRate);
        ordered.addAll(hardwareSize);
        ordered.addAll(softwareRate);
        ordered.addAll(softwareSize);
        ordered.add(new EncoderPlan(null, desiredWidth, desiredHeight, desiredBitrate, false));
        return ordered;
    }

    private static MediaCodecInfo.CodecCapabilities avcCapabilities(MediaCodecInfo info) {
        for (String type : info.getSupportedTypes()) {
            if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)) {
                return info.getCapabilitiesForType(type);
            }
        }
        return null;
    }

    private static boolean supportsSurfaceInput(MediaCodecInfo.CodecCapabilities capabilities) {
        for (int format : capabilities.colorFormats) {
            if (format == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) return true;
        }
        return false;
    }

    private static final class Muxing {
        final MediaCodec codec;
        final MediaMuxer muxer;
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int track = -1;

        Muxing(MediaCodec codec, MediaMuxer muxer) {
            this.codec = codec;
            this.muxer = muxer;
        }

        void read(boolean endOfStream, BooleanSupplier cancelled) throws IOException {
            long deadline = android.os.SystemClock.elapsedRealtime() + 15000;
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (cancelled.getAsBoolean()) throw new CancellationException("Video export cancelled.");
                int index = codec.dequeueOutputBuffer(info, endOfStream ? 10000 : 0);
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER && !endOfStream) return;
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (track >= 0) throw new IOException("The video encoder changed format.");
                    track = muxer.addTrack(codec.getOutputFormat());
                    muxer.start();
                    deadline = android.os.SystemClock.elapsedRealtime() + 15000;
                }
                if (index >= 0) {
                    deadline = android.os.SystemClock.elapsedRealtime() + 15000;
                    try {
                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            ByteBuffer data = codec.getOutputBuffer(index);
                            if (track < 0 || data == null) throw new IOException("Missing encoded video data.");
                            data.position(info.offset);
                            data.limit(info.offset + info.size);
                            muxer.writeSampleData(track, data, info);
                        }
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                }
            }
            throw new IOException("The video encoder timed out.");
        }
    }

    private static final class EncoderSurface implements AutoCloseable {
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        boolean eglInitialized;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        int program;
        int texture;
        final FloatBuffer vertices = ByteBuffer.allocateDirect(16 * Float.BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();

        EncoderSurface(Surface target) throws IOException {
            try {
                display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, new int[2], 0, new int[2], 0)) {
                    throw new IOException("Couldn't initialize video rendering.");
                }
                eglInitialized = true;
                int[] options = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,
                        EGL14.EGL_WINDOW_BIT, 0x3142, 1, EGL14.EGL_NONE};
                EGLConfig[] config = new EGLConfig[1];
                int[] count = new int[1];
                if (!EGL14.eglChooseConfig(display, options, 0, config, 0, 1, count, 0) || count[0] == 0) {
                    throw new IOException("No video rendering configuration is available.");
                }
                context = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                surface = EGL14.eglCreateWindowSurface(display, config[0], target, new int[]{EGL14.EGL_NONE}, 0);
                if (context == EGL14.EGL_NO_CONTEXT || surface == EGL14.EGL_NO_SURFACE
                        || !EGL14.eglMakeCurrent(display, surface, surface, context)) {
                    throw new IOException("Couldn't open the video encoder surface.");
                }

                int vertex = shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 position; attribute vec2 tex; "
                        + "varying vec2 uv; void main(){ gl_Position=vec4(position,0.0,1.0); uv=tex; }");
                int fragment = shader(GLES20.GL_FRAGMENT_SHADER, "precision mediump float; varying vec2 uv; "
                        + "uniform sampler2D picture; void main(){ gl_FragColor=texture2D(picture,uv); }");
                program = GLES20.glCreateProgram();
                GLES20.glAttachShader(program, vertex);
                GLES20.glAttachShader(program, fragment);
                GLES20.glLinkProgram(program);
                GLES20.glDeleteShader(vertex);
                GLES20.glDeleteShader(fragment);
                int[] status = new int[1];
                GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
                if (status[0] == 0) throw new IOException("Couldn't link the video renderer.");

                vertices.put(new float[]{-1, -1, 0, 1, 1, -1, 1, 1, -1, 1, 0, 0, 1, 1, 1, 0});
                GLES20.glGenTextures(1, status, 0);
                texture = status[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            } catch (IOException | RuntimeException error) {
                close();
                throw error;
            }
        }

        private static int shader(int type, String source) throws IOException {
            int shader = GLES20.glCreateShader(type);
            GLES20.glShaderSource(shader, source);
            GLES20.glCompileShader(shader);
            int[] status = new int[1];
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] == 0) throw new IOException("Couldn't compile the video renderer.");
            return shader;
        }

        void load(Bitmap bitmap) throws IOException {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0);
            if (GLES20.glGetError() != GLES20.GL_NO_ERROR) throw new IOException("Couldn't load an export frame.");
        }

        void frame(long timestampNs, int width, int height) throws IOException {
            GLES20.glViewport(0, 0, width, height);
            GLES20.glUseProgram(program);
            int position = GLES20.glGetAttribLocation(program, "position");
            int tex = GLES20.glGetAttribLocation(program, "tex");
            vertices.position(0);
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 16, vertices);
            vertices.position(2);
            GLES20.glVertexAttribPointer(tex, 2, GLES20.GL_FLOAT, false, 16, vertices);
            GLES20.glEnableVertexAttribArray(position);
            GLES20.glEnableVertexAttribArray(tex);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            if (!EGLExt.eglPresentationTimeANDROID(display, surface, timestampNs)
                    || !EGL14.eglSwapBuffers(display, surface)) {
                throw new IOException("Couldn't write an export frame.");
            }
        }

        @Override public void close() {
            if (!eglInitialized || display == EGL14.EGL_NO_DISPLAY) return;
            if (program != 0) GLES20.glDeleteProgram(program);
            if (texture != 0) GLES20.glDeleteTextures(1, new int[]{texture}, 0);
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
            eglInitialized = false;
        }
    }
}
