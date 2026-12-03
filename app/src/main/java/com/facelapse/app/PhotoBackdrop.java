package com.facelapse.app;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;

final class PhotoBackdrop {
    private static final int WIDTH = 144;
    private static final int HEIGHT = 192;
    private static final int[] BLUR_WEIGHTS = {1, 2, 4, 6, 8, 9, 8, 6, 4, 2, 1};
    private static final int WEIGHT_SUM = 51;

    static Bitmap create(Bitmap source, Matrix alignment, int alignedWidth, int alignedHeight) {
        Bitmap blurred = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(blurred);
        Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
        // Fill the entire backdrop with a center-cropped base first so steep rotations never expose black corners.
        Matrix baseFill = new Matrix();
        TimelinePresentation.mapAlignedFrame(baseFill, source.getWidth(), source.getHeight(), WIDTH, HEIGHT, 100);
        canvas.drawBitmap(source, baseFill, filter);
        Matrix sample = alignment == null ? new Matrix() : new Matrix(alignment);
        sample.postScale(WIDTH / (float) alignedWidth, HEIGHT / (float) alignedHeight);
        sample.postScale(1.16f, 1.16f, WIDTH / 2f, HEIGHT / 2f);
        canvas.drawBitmap(source, sample, filter);

        int[] pixels = new int[WIDTH * HEIGHT];
        int[] horizontal = new int[pixels.length];
        blurred.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
        blurPass(pixels, horizontal, true);
        blurPass(horizontal, pixels, false);
        blurred.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
        return blurred;
    }

    private static void blurPass(int[] source, int[] result, boolean horizontal) {
        int radius = BLUR_WEIGHTS.length / 2;
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                int red = 0;
                int green = 0;
                int blue = 0;
                for (int step = -radius; step <= radius; step++) {
                    int sx = horizontal ? Math.max(0, Math.min(WIDTH - 1, x + step)) : x;
                    int sy = horizontal ? y : Math.max(0, Math.min(HEIGHT - 1, y + step));
                    int pixel = source[sy * WIDTH + sx];
                    int weight = BLUR_WEIGHTS[step + radius];
                    red += ((pixel >> 16) & 255) * weight;
                    green += ((pixel >> 8) & 255) * weight;
                    blue += (pixel & 255) * weight;
                }
                result[y * WIDTH + x] = 0xff000000 | (red / WEIGHT_SUM << 16) | (green / WEIGHT_SUM << 8) | blue / WEIGHT_SUM;
            }
        }
    }

    static void draw(Canvas canvas, Bitmap blurred, float width, float height, Matrix transform, Paint paint) {
        TimelinePresentation.mapAlignedFrame(transform, WIDTH, HEIGHT, width, height, 115);
        canvas.drawBitmap(blurred, transform, paint);
    }
}
