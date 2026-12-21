package com.lightcable.receiver;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * ZXing 封装：只识别二维码，直接喂 YUV 的亮度平面。
 * 实测 ZXing 的定位检测器对少数二维码图案会因朝向不同而识别失败（同一张码换个方向就能读出），
 * 因此常规识别失败后会把亮度帧旋转 90/180/270 度各再试一次，保证每一帧都能被读到。
 */
final class QrScanner {

    private final MultiFormatReader reader = new MultiFormatReader();
    private byte[] rotated;
    private int lastW = -1;
    private int lastH = -1;

    QrScanner() {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        reader.setHints(hints);
    }

    String decode(byte[] luma, int width, int height) {
        String text = attempt(luma, width, height, true);
        if (text != null) return text;

        if (rotated == null || rotated.length != width * height || lastW != width || lastH != height) {
            rotated = new byte[width * height];
            lastW = width;
            lastH = height;
        }
        int[] angles = {90, 180, 270};
        for (int angle : angles) {
            rotateInto(luma, width, height, angle, rotated);
            boolean swap = (angle % 180) != 0;
            text = attempt(rotated, swap ? height : width, swap ? width : height, false);
            if (text != null) return text;
        }
        return null;
    }

    private String attempt(byte[] data, int width, int height, boolean secondBinarizer) {
        String text = tryDecode(new BinaryBitmap(new HybridBinarizer(
                new PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false))));
        if (text != null || !secondBinarizer) return text;
        return tryDecode(new BinaryBitmap(new GlobalHistogramBinarizer(
                new PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false))));
    }

    private String tryDecode(BinaryBitmap bitmap) {
        try {
            return reader.decodeWithState(bitmap).getText();
        } catch (ReaderException e) {
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            reader.reset();
        }
    }

    /** 把亮度帧顺时针旋转 deg 度写入 dst。 */
    private static void rotateInto(byte[] src, int w, int h, int deg, byte[] dst) {
        if (deg == 90) {
            // dst 宽 h、高 w；dst(x'=h-1-y, y'=x) = src(x,y)
            for (int x = 0; x < w; x++) {
                for (int y = 0; y < h; y++) {
                    dst[x * h + (h - 1 - y)] = src[y * w + x];
                }
            }
        } else if (deg == 180) {
            int n = w * h;
            for (int i = 0; i < n; i++) dst[n - 1 - i] = src[i];
        } else { // 270
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    // dst(x'=y, y'=w-1-x) = src(x,y)
                    dst[(w - 1 - x) * h + y] = src[row + x];
                }
            }
        }
    }
}
