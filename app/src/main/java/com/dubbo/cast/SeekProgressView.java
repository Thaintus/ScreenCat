package com.dubbo.cast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

final class SeekProgressView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float ratio;

    SeekProgressView(Context c) {
        super(c);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    void setProgress(long position, long duration) {
        float next = duration > 0 ? Math.max(0f, Math.min(1f, (float) position / duration)) : 0f;
        if (next != ratio) {
            ratio = next;
            invalidate();
        }
    }

    void reset() {
        setProgress(0, 0);
    }

    @Override protected void onDraw(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        float r = CastUiPolicy.radius(w, h);
        if (r <= 0) return;
        float y = h * .5f;
        float x = CastUiPolicy.thumbX(w, r, ratio);
        paint.setStrokeWidth(r * .78f);
        paint.setColor(0x55FFFFFF);
        canvas.drawLine(r, y, w - r, y, paint);
        paint.setColor(0xFF59D9EA);
        canvas.drawLine(r, y, x, y, paint);
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(x, y, r, paint);
    }
}
