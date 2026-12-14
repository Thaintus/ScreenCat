package com.dubbo.cast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** 80 × 64 画布；轮廓在左下方留出信号波纹。 */
final class CastUiMark extends View {
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path frame = new Path();
    private final RectF inner = new RectF(-6, 43, 22, 71);
    private final RectF outer = new RectF(-17, 32, 33, 82);

    CastUiMark(Context context) {
        super(context);
        pen.setStrokeWidth(4);
        pen.setStrokeCap(Paint.Cap.ROUND);
        frame.moveTo(7, 21);
        frame.lineTo(7, 12);
        frame.quadTo(7, 6, 13, 6);
        frame.lineTo(67, 6);
        frame.quadTo(73, 6, 73, 12);
        frame.lineTo(73, 50);
        frame.quadTo(73, 56, 67, 56);
        frame.lineTo(44, 56);
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.scale(getWidth() / 80f, getHeight() / 64f);
        pen.setStyle(Paint.Style.STROKE);
        pen.setColor(0xFFBCE8FF);
        canvas.drawPath(frame, pen);
        pen.setColor(0xFF57E1D1);
        canvas.drawArc(outer, 270, 90, false, pen);
        canvas.drawArc(inner, 270, 90, false, pen);
        pen.setStyle(Paint.Style.FILL);
        canvas.drawCircle(8, 57, 4, pen);
        canvas.restore();
    }
}
