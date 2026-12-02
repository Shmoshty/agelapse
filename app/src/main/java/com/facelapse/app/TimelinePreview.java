package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

final class TimelinePreview extends View {
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF viewport = new RectF();
    private final Matrix transform = new Matrix();
    private final Path footprint = new Path();
    private final float[] mappedCorners = new float[8];
    private TimelinePresentation presentation = TimelinePresentation.DEFAULT;
    private Bitmap bitmap;
    private Bitmap backdrop;
    private float[] photoCorners;

    TimelinePreview(Context context) {
        super(context);
    }

    void setPhoto(Bitmap bitmap, PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        if (this.bitmap == bitmap) return;
        this.bitmap = bitmap;
        backdrop = bitmap == null ? null : PhotoBackdrop.create(bitmap, null, bitmap.getWidth(), bitmap.getHeight());
        photoCorners = pose == null || bitmap == null ? null :
                PhotoEngine.alignedCorners(pose, target, bitmap.getWidth(), bitmap.getHeight());
        invalidate();
    }

    void setPresentation(TimelinePresentation presentation) {
        this.presentation = presentation;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(Color.BLACK);
        if (bitmap == null) return;
        PhotoBackdrop.draw(canvas, backdrop, getWidth(), getHeight(), transform, paint);

        float aspect = presentation.framing().width / (float) presentation.framing().height;
        float width = Math.min(getWidth(), getHeight() * aspect);
        float height = width / aspect;
        float left = (getWidth() - width) / 2f;
        float top = (getHeight() - height) / 2f;
        viewport.set(left, top, left + width, top + height);
        TimelinePresentation.mapAlignedFrame(transform, bitmap.getWidth(), bitmap.getHeight(),
                width, height, presentation.zoom());
        transform.postTranslate(left, top);
        int state = canvas.save();
        canvas.clipRect(viewport);
        if (photoCorners != null) {
            transform.mapPoints(mappedCorners, photoCorners);
            footprint.rewind();
            footprint.moveTo(mappedCorners[0], mappedCorners[1]);
            footprint.lineTo(mappedCorners[2], mappedCorners[3]);
            footprint.lineTo(mappedCorners[4], mappedCorners[5]);
            footprint.lineTo(mappedCorners[6], mappedCorners[7]);
            footprint.close();
            canvas.clipPath(footprint);
        }
        canvas.drawBitmap(bitmap, transform, paint);
        canvas.restoreToCount(state);
    }
}
