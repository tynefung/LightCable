package com.lightcable.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/** 取景框：四周压暗 + 四角高亮直角，帮助用户把二维码放正。 */
final class ReticleView extends View {

    private final Paint mask = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF hole = new RectF();
    private final float density;

    ReticleView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        mask.setColor(Color.argb(150, 4, 8, 12));
        corner.setColor(Color.parseColor("#38E1A4"));
        corner.setStyle(Paint.Style.STROKE);
        corner.setStrokeWidth(3.5f * density);
        corner.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        float side = Math.min(w * 0.78f, h * 0.52f);
        float left = (w - side) / 2f;
        float top = h * 0.16f;
        hole.set(left, top, left + side, top + side);

        // 外部遮罩
        canvas.drawRect(0, 0, w, hole.top, mask);
        canvas.drawRect(0, hole.bottom, w, h, mask);
        canvas.drawRect(0, hole.top, hole.left, hole.bottom, mask);
        canvas.drawRect(hole.right, hole.top, w, hole.bottom, mask);

        float arm = side * 0.17f;
        float r = 14f * density;
        // 四个角
        canvas.drawLine(hole.left, hole.top + arm, hole.left, hole.top + r, corner);
        canvas.drawLine(hole.left, hole.top, hole.left + arm, hole.top, corner);
        canvas.drawLine(hole.right - arm, hole.top, hole.right, hole.top, corner);
        canvas.drawLine(hole.right, hole.top + r, hole.right, hole.top + arm, corner);
        canvas.drawLine(hole.left, hole.bottom - arm, hole.left, hole.bottom, corner);
        canvas.drawLine(hole.left, hole.bottom, hole.left + arm, hole.bottom, corner);
        canvas.drawLine(hole.right - arm, hole.bottom, hole.right, hole.bottom, corner);
        canvas.drawLine(hole.right, hole.bottom, hole.right, hole.bottom - arm, corner);
    }
}
