package com.lightcable.receiver;

import android.app.Activity;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * 基于 Camera2 的取帧引擎：只输出一路 YUV 亮度帧，
 * 解码扫码与预览绘制共用同一份数据，避免双路输出带来的尺寸/方向不一致。
 */
final class CameraEngine implements ImageReader.OnImageAvailableListener {

    interface Callback {
        void onLuma(byte[] data, int width, int height);
        void onError(String message);
    }

    private final Activity activity;
    private final Callback callback;

    private CameraManager manager;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread workThread;
    private Handler workHandler;
    private String cameraId;
    private Size frameSize;
    private int sensorOrientation = 90;
    private int facing = CameraCharacteristics.LENS_FACING_BACK;
    private int extraRotation;
    private byte[] lumaBuffer;
    private boolean running;

    CameraEngine(Activity activity, Callback callback) {
        this.activity = activity;
        this.callback = callback;
    }

    /** 用户在界面上手动微调的旋转角度（0/90/180/270）。 */
    void setExtraRotation(int deg) {
        extraRotation = ((deg % 360) + 360) % 360;
    }

    void start() {
        if (running) return;
        running = true;
        try {
            manager = (CameraManager) activity.getSystemService(Context.CAMERA_SERVICE);
            if (manager == null) { fail("无法访问相机服务"); return; }
            cameraId = pickCamera();
            if (cameraId == null) { fail("没有找到可用的摄像头"); return; }

            workThread = new HandlerThread("lc-camera");
            workThread.start();
            workHandler = new Handler(workThread.getLooper());

            CameraCharacteristics ch = manager.getCameraCharacteristics(cameraId);
            Integer orient = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            if (orient != null) sensorOrientation = orient;
            Integer f = ch.get(CameraCharacteristics.LENS_FACING);
            if (f != null) facing = f;
            StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            frameSize = pickFrameSize(map.getOutputSizes(ImageFormat.YUV_420_888));
            if (frameSize == null) { fail("摄像头不支持需要的输出尺寸"); return; }

            reader = ImageReader.newInstance(frameSize.getWidth(), frameSize.getHeight(),
                    ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(this, workHandler);

            manager.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice camera) {
                    device = camera;
                    createSession();
                }

                @Override public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    device = null;
                }

                @Override public void onError(CameraDevice camera, int error) {
                    camera.close();
                    device = null;
                    fail("相机打开失败（" + error + "）");
                }
            }, workHandler);
        } catch (SecurityException e) {
            fail("没有相机权限");
        } catch (Exception e) {
            fail("相机初始化异常：" + e.getMessage());
        }
    }

    private String pickCamera() throws CameraAccessException {
        String back = null, any = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics ch = manager.getCameraCharacteristics(id);
            Integer facingValue = ch.get(CameraCharacteristics.LENS_FACING);
            if (any == null) any = id;
            if (facingValue != null && facingValue == CameraCharacteristics.LENS_FACING_BACK) {
                back = id;
                break;
            }
        }
        return back != null ? back : any;
    }

    /** 选 16:9 且不超过 1280x720 的尺寸：预览与扫码都足够清晰，CPU 压力也小。 */
    private static Size pickFrameSize(Size[] sizes) {
        if (sizes == null || sizes.length == 0) return null;
        Size best720 = null, bestUnder = null, bestAny = null;
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            float ar = (float) s.getWidth() / s.getHeight();
            boolean wide = Math.abs(ar - 16f / 9f) <= 0.06f;
            if (wide && s.getWidth() == 1280 && s.getHeight() == 720) return s;
            if (wide && area <= 1280L * 720L) {
                if (best720 == null || area > (long) best720.getWidth() * best720.getHeight()) best720 = s;
            }
            if (area <= 1920L * 1080L) {
                if (bestUnder == null || area > (long) bestUnder.getWidth() * bestUnder.getHeight()) bestUnder = s;
            }
            if (bestAny == null || area < (long) bestAny.getWidth() * bestAny.getHeight()) bestAny = s;
        }
        if (best720 != null) return best720;
        if (bestUnder != null) return bestUnder;
        return bestAny;
    }

    private void createSession() {
        try {
            final CaptureRequest.Builder builder =
                    device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            builder.addTarget(reader.getSurface());
            builder.set(CaptureRequest.CONTROL_AF_MODE,
                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new android.util.Range<>(15, 30));

            device.createCaptureSession(java.util.Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                s.setRepeatingRequest(builder.build(), null, workHandler);
                            } catch (Exception e) {
                                fail("相机预览启动失败：" + e.getMessage());
                            }
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            fail("相机会话配置失败");
                        }
                    }, workHandler);
        } catch (Exception e) {
            fail("创建相机会话异常：" + e.getMessage());
        }
    }

    /** 画面需要顺时针旋转的角度（已含用户手动偏移）。 */
    int getRotationDegrees() {
        int rotation = sensorOrientation;
        try {
            int display = activity.getWindowManager().getDefaultDisplay().getRotation();
            int deg = 0;
            if (display == Surface.ROTATION_90) deg = 90;
            else if (display == Surface.ROTATION_180) deg = 180;
            else if (display == Surface.ROTATION_270) deg = 270;
            rotation = facing == CameraCharacteristics.LENS_FACING_FRONT
                    ? (sensorOrientation + deg) % 360
                    : (sensorOrientation - deg + 360) % 360;
        } catch (Exception ignored) { }
        return (rotation + extraRotation) % 360;
    }

    @Override
    public void onImageAvailable(ImageReader r) {
        Image image = null;
        try {
            image = r.acquireLatestImage();
            if (image == null) return;
            int w = image.getWidth();
            int h = image.getHeight();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            if (lumaBuffer == null || lumaBuffer.length != w * h) lumaBuffer = new byte[w * h];
            byte[] data = lumaBuffer;
            if (pixelStride == 1 && rowStride == w) {
                buffer.get(data, 0, w * h);
            } else if (pixelStride == 1) {
                for (int y = 0; y < h; y++) {
                    buffer.position(y * rowStride);
                    buffer.get(data, y * w, w);
                }
            } else {
                for (int y = 0; y < h; y++) {
                    int base = y * rowStride;
                    for (int x = 0; x < w; x++) {
                        data[y * w + x] = buffer.get(base + x * pixelStride);
                    }
                }
            }
            callback.onLuma(data, w, h);
        } catch (Exception ignored) {
            // 单帧异常直接跳过，不影响后续取景
        } finally {
            if (image != null) {
                try { image.close(); } catch (Exception ignored) { }
            }
        }
    }

    void stop() {
        running = false;
        try {
            if (session != null) session.close();
        } catch (Exception ignored) { }
        session = null;
        try {
            if (device != null) device.close();
        } catch (Exception ignored) { }
        device = null;
        try {
            if (reader != null) reader.close();
        } catch (Exception ignored) { }
        reader = null;
        if (workThread != null) {
            workThread.quitSafely();
            workThread = null;
        }
        workHandler = null;
    }

    private void fail(final String message) {
        activity.runOnUiThread(new Runnable() {
            @Override public void run() { callback.onError(message); }
        });
    }
}
