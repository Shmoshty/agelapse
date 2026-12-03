package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Aspect-matched camera frame and baseplate + eye-alignment guide.
 * Mirrors overlay and eye targets for front camera; disables mirroring on back-camera fallback.
 */
final class CameraGuideView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final RectF overlayBounds = new RectF();
    private final float[] eyes;
    private Bitmap reference;
    private boolean showReference = true;
    private boolean mirrored = true;

    CameraGuideView(Context context) {
        this(context, null);
    }

    CameraGuideView(Context context, PhotoEngine.Pose target) {
        super(context);
        eyes = PhotoEngine.targetEyes(target, PhotoEngine.PREVIEW_WIDTH, PhotoEngine.PREVIEW_HEIGHT);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setReferenceBitmap(Bitmap bitmap) {
        this.reference = bitmap;
        invalidate();
    }

    void setMirrored(boolean mirrored) {
        if (this.mirrored == mirrored) return;
        this.mirrored = mirrored;
        invalidate();
    }

    boolean isShowingReference() {
        return showReference;
    }

    void setShowReference(boolean show) {
        this.showReference = show;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w == 0 || h == 0) return;
        float frameWidth = Math.min(w, h * 0.75f);
        float frameHeight = frameWidth * 4f / 3f;
        float left = (w - frameWidth) / 2f;
        float top = (h - frameHeight) / 2f;
        if (reference != null && showReference) {
            paint.setAlpha(72);
            canvas.save();
            if (mirrored) canvas.scale(-1, 1, w / 2, h / 2);
            overlayBounds.set(left, top, left + frameWidth, top + frameHeight);
            canvas.drawBitmap(reference, null, overlayBounds, paint);
            canvas.restore();
        }
        float norm1X = eyes[0] / PhotoEngine.PREVIEW_WIDTH;
        float norm2X = eyes[2] / PhotoEngine.PREVIEW_WIDTH;
        float eye1X = left + frameWidth * (mirrored ? 1 - norm1X : norm1X);
        float eye1Y = top + frameHeight * eyes[1] / PhotoEngine.PREVIEW_HEIGHT;
        float eye2X = left + frameWidth * (mirrored ? 1 - norm2X : norm2X);
        float eye2Y = top + frameHeight * eyes[3] / PhotoEngine.PREVIEW_HEIGHT;
        float density = getResources().getDisplayMetrics().density;
        paint.setColor(UiKit.ACCENT);
        paint.setAlpha(210);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.round(2 * density));
        canvas.drawCircle(eye1X, eye1Y, Math.round(9 * density), paint);
        canvas.drawCircle(eye2X, eye2Y, Math.round(9 * density), paint);
        paint.setStyle(Paint.Style.FILL);
    }

    /** Centers its child at an exact width/height aspect ratio within available space. */
    static final class AspectFrameLayout extends FrameLayout {
        private final float ratio;

        AspectFrameLayout(Context context) {
            this(context, 3f / 4f);
        }

        AspectFrameLayout(Context context, float widthOverHeight) {
            super(context);
            this.ratio = widthOverHeight;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxW = MeasureSpec.getSize(widthMeasureSpec);
            int maxH = MeasureSpec.getSize(heightMeasureSpec);
            int targetW = maxW;
            int targetH = Math.round(maxW / ratio);
            if (targetH > maxH && maxH > 0) {
                targetH = maxH;
                targetW = Math.round(maxH * ratio);
            }
            super.onMeasure(MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY));
        }
    }
}
