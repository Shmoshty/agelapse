package com.facelapse.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

final class TimelinePreview extends View {
    interface PanListener {
        void moveTo(int x, int y);
    }

    private PanListener panListener;
    private boolean panEnabled;
    private int pointer = MotionEvent.INVALID_POINTER_ID;
    private float startX;
    private float startY;
    private TimelineFraming startCrop;
    private final int touchSlop;
    private boolean dragging;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF viewport = new RectF();
    private final Matrix transform = new Matrix();
    private final Path footprint = new Path();
    private final float[] mappedCorners = new float[8];
    private TimelinePresentation presentation = TimelinePresentation.DEFAULT;
    private boolean showGrid;
    private Bitmap bitmap;
    private Bitmap backdrop;
    private float[] photoCorners;
    private PointF faceFocus;

    TimelinePreview(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    void setPanListener(PanListener listener) {
        panListener = listener;
    }

    void setPanEnabled(boolean enabled) {
        panEnabled = enabled;
        if (!enabled) pointer = MotionEvent.INVALID_POINTER_ID;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (!panEnabled || panListener == null || bitmap == null || viewport.isEmpty()) {
            return super.onTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                if (!viewport.contains(event.getX(), event.getY())) return false;
                pointer = event.getPointerId(0);
                startX = event.getX();
                startY = event.getY();
                startCrop = presentation.crop();
                dragging = false;
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                int index = event.findPointerIndex(pointer);
                if (index < 0) return true;
                float dx = event.getX(index) - startX;
                float dy = event.getY(index) - startY;
                if (!dragging && Math.hypot(dx, dy) < touchSlop) return true;
                dragging = true;
                panListener.moveTo(startCrop.x() + Math.round(100 * dx / viewport.width()),
                        startCrop.y() + Math.round(100 * dy / viewport.height()));
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.getActionIndex()) == pointer) {
                    pointer = MotionEvent.INVALID_POINTER_ID;
                }
                return true;
            }
            case MotionEvent.ACTION_UP -> {
                if (!dragging && pointer != MotionEvent.INVALID_POINTER_ID) performClick();
                pointer = MotionEvent.INVALID_POINTER_ID;
                return true;
            }
            case MotionEvent.ACTION_CANCEL -> {
                pointer = MotionEvent.INVALID_POINTER_ID;
                return true;
            }
            default -> {
                return true;
            }
        }
    }

    @Override public boolean performClick() {
        return super.performClick();
    }

    void setPhoto(Bitmap bitmap, PhotoEngine.Pose pose, PhotoEngine.Pose target) {
        if (this.bitmap == bitmap) return;
        this.bitmap = bitmap;
        backdrop = bitmap == null ? null : PhotoBackdrop.create(bitmap, null, bitmap.getWidth(), bitmap.getHeight());
        faceFocus = bitmap == null ? null : PhotoEngine.timelineFocus(pose, target, bitmap.getWidth(), bitmap.getHeight());
        photoCorners = pose == null || bitmap == null ? null :
                PhotoEngine.alignedCorners(pose, target, bitmap.getWidth(), bitmap.getHeight());
        invalidate();
    }

    void setPresentation(TimelinePresentation presentation) {
        this.presentation = presentation;
        invalidate();
    }

    void setShowGrid(boolean show) {
        showGrid = show;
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
        presentation.mapAlignedFrame(transform, bitmap.getWidth(), bitmap.getHeight(), width, height, faceFocus);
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
        if (showGrid) {
            paint.setColor(0xAAFFFFFF);
            paint.setStrokeWidth(getResources().getDisplayMetrics().density);
            for (int i = 1; i < 3; i++) {
                float x = left + width * i / 3;
                float y = top + height * i / 3;
                canvas.drawLine(x, top, x, top + height, paint);
                canvas.drawLine(left, y, left + width, y, paint);
            }
            paint.setColor(Color.WHITE);
        }
    }
}
