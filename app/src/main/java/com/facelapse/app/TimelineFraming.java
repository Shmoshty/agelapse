package com.facelapse.app;

import android.graphics.Matrix;

import org.json.JSONException;
import org.json.JSONObject;

record TimelineFraming(int zoom, int x, int y) {
    static final int MIN_ZOOM = 50;
    static final int MAX_ZOOM = 400;
    static final int MAX_SHIFT = 150;
    static final TimelineFraming DEFAULT = new TimelineFraming(100, 0, 0);

    TimelineFraming {
        zoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, zoom));
        x = Math.max(-MAX_SHIFT, Math.min(MAX_SHIFT, x));
        y = Math.max(-MAX_SHIFT, Math.min(MAX_SHIFT, y));
    }

    void apply(Matrix transform, float width, float height, float focusX, float focusY) {
        if (equals(DEFAULT)) return;
        float scale = zoom / 100f;
        transform.postScale(scale, scale, focusX, focusY);
        float centerBlend = scale > 1 ? 1 - 1 / scale : 0;
        transform.postTranslate((width / 2f - focusX) * centerBlend + x * width / 100f,
                (height / 2f - focusY) * centerBlend + y * height / 100f);
    }

    JSONObject toJson() throws JSONException {
        return new JSONObject().put("zoom", zoom).put("x", x).put("y", y);
    }

    static TimelineFraming fromJson(JSONObject json) {
        return json == null ? DEFAULT
                : new TimelineFraming(json.optInt("zoom", 100), json.optInt("x", 0), json.optInt("y", 0));
    }
}
