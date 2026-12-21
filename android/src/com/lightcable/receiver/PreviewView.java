package com.lightcable.receiver;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

/**
 * 自行绘制的相机预览：直接拿相机亮度帧画到画布上，按传感器方向整体旋转、
 * 等比缩放居中裁切。旋转和缩放都只是画布变换，几何上不可能产生拉伸或斜扯。
 */
final class PreviewView extends View {

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Object lock = new Object();
    private int[] pixelBuffer;
    private int bufW;
    private int bufH;
    private int rotation = 90;
    private boolean ready;
    private Bitmap bitmap;

    PreviewView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setBackgroundColor(Color.BLACK);
    }

    /** 由相机线程调用：把亮度数据转成灰度画面并请求刷新。 */
    void submit(byte[] luma, int width, int height, int rotationDeg) {
        int n = width * height;
        synchronized (lock) {
            if (pixelBuffer == null || pixelBuffer.length != n) pixelBuffer = new int[n];
            int[] p = pixelBuffer;
            for (int i = 0; i < n; i++) {
                int y = luma[i] & 0xff;
                p[i] = 0xff000000 | (y << 16) | (y << 8) | y;
            }
            bufW = width;
            bufH = height;
            rotation = ((rotationDeg % 360) + 360) % 360;
            ready = true;
        }
        postInvalidate();
    }

    void setRotationDeg(int rotationDeg) {
        synchronized (lock) {
            rotation = ((rotationDeg % 360) + 360) % 360;
        }
        if (ready) postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int vw = getWidth();
        int vh = getHeight();
        if (vw == 0 || vh == 0) return;

        int w, h, rot;
        synchronized (lock) {
            if (!ready || pixelBuffer == null) return;
            w = bufW;
            h = bufH;
            rot = rotation;
            if (bitmap == null || bitmap.getWidth() != w || bitmap.getHeight() != h) {
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            }
            bitmap.setPixels(pixelBuffer, 0, w, 0, 0, w, h);
        }

        boolean swap = (rot % 180) != 0;
        float shownW = swap ? h : w;
        float shownH = swap ? w : h;
        float scale = Math.max(vw / shownW, vh / shownH);

        canvas.save();
        canvas.translate(vw / 2f, vh / 2f);
        canvas.rotate(rot);
        canvas.scale(scale, scale);
        canvas.drawBitmap(bitmap, -w / 2f, -h / 2f, paint);
        canvas.restore();
    }
}
