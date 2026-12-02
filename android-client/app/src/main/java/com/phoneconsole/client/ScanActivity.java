package com.phoneconsole.client;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * 轻量扫码页：Camera（API1）预览 + ZXing core 直接解 Y 平面。
 * 不依赖 CameraX/ZXing-Android，minSdk 21 可用。
 */
@SuppressWarnings("deprecation")
public class ScanActivity extends AppCompatActivity implements SurfaceHolder.Callback {

    public static final String EXTRA_RESULT = "scan_result";

    private static final int REQ_CAMERA = 2001;

    private SurfaceView surfacePreview;
    private TextView tvScanHint;

    private volatile Camera camera;
    private int cameraId = 0;
    private volatile boolean decoding;
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final MultiFormatReader reader = new MultiFormatReader();
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean finished;
    private boolean surfaceReady;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_scan);

        surfacePreview = findViewById(R.id.surfacePreview);
        tvScanHint = findViewById(R.id.tvScanHint);
        findViewById(R.id.btnScanCancel).setOnClickListener(v -> finish());

        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        reader.setHints(hints);

        surfacePreview.getHolder().addCallback(this);

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            if (surfaceReady) {
                startPreview(surfacePreview.getHolder());
            }
        } else {
            tvScanHint.setText("未授予相机权限，无法扫码");
        }
    }

    @Override
    public void surfaceCreated(@NonNull SurfaceHolder holder) {
        surfaceReady = true;
        startPreview(holder);
    }

    @Override
    public void surfaceChanged(@NonNull SurfaceHolder holder, int format, int width, int height) {
        if (camera != null) {
            try {
                camera.stopPreview();
                camera.setDisplayOrientation(computeDisplayOrientation(cameraId));
                camera.setPreviewDisplay(holder);
                camera.startPreview();
            } catch (Exception e) {
                releaseCamera();
                startPreview(holder);
            }
        }
    }

    @Override
    public void surfaceDestroyed(@NonNull SurfaceHolder holder) {
        surfaceReady = false;
        releaseCamera();
    }

    private void startPreview(SurfaceHolder holder) {
        if (finished) {
            return;
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            tvScanHint.setText("等待相机权限…");
            return;
        }
        try {
            if (camera == null) {
                cameraId = findPreferredCameraId();
                camera = cameraId >= 0 ? Camera.open(cameraId) : Camera.open();
            }
            if (camera == null) {
                tvScanHint.setText("未检测到可用相机");
                return;
            }
            camera.setPreviewCallbackWithBuffer(null);
            Camera.Parameters params = camera.getParameters();
            params.setPreviewFormat(ImageFormat.NV21);
            Camera.Size size = pickPreviewSize(params);
            if (size != null) {
                params.setPreviewSize(size.width, size.height);
            }
            List<String> focusModes = params.getSupportedFocusModes();
            if (focusModes != null && focusModes.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                params.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(params);
            camera.setDisplayOrientation(computeDisplayOrientation(cameraId));
            camera.setPreviewDisplay(holder);

            Camera.Size activeSize = size != null ? size : camera.getParameters().getPreviewSize();
            final int frameW = activeSize != null ? activeSize.width : 1280;
            final int frameH = activeSize != null ? activeSize.height : 720;
            int bits = ImageFormat.getBitsPerPixel(ImageFormat.NV21);
            int bufferSize = frameW * frameH * (bits > 0 ? bits : 12) / 8;
            camera.addCallbackBuffer(new byte[bufferSize]);
            camera.addCallbackBuffer(new byte[bufferSize]);
            camera.setPreviewCallbackWithBuffer((data, cam) -> {
                if (!decoding && !finished && !decoder.isShutdown()) {
                    decoding = true;
                    try {
                        decoder.execute(() -> decodeFrame(data, cam, frameW, frameH));
                    } catch (RejectedExecutionException e) {
                        decoding = false;
                    }
                } else {
                    try {
                        cam.addCallbackBuffer(data);
                    } catch (Exception ignored) {
                        // 相机释放时忽略
                    }
                }
            });
            camera.startPreview();
            tvScanHint.setText("");
        } catch (Exception e) {
            tvScanHint.setText("相机启动失败：" + e.getMessage());
            releaseCamera();
        }
    }

    private int findPreferredCameraId() {
        int count = Camera.getNumberOfCameras();
        Camera.CameraInfo info = new Camera.CameraInfo();
        for (int i = 0; i < count; i++) {
            Camera.getCameraInfo(i, info);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                return i;
            }
        }
        return count > 0 ? 0 : -1;
    }

    private int computeDisplayOrientation(int id) {
        if (id < 0 || id >= Camera.getNumberOfCameras()) {
            return 90;
        }
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(id, info);
        int rotation = getWindowManager().getDefaultDisplay().getRotation();
        int degrees = 0;
        switch (rotation) {
            case Surface.ROTATION_90:
                degrees = 90;
                break;
            case Surface.ROTATION_180:
                degrees = 180;
                break;
            case Surface.ROTATION_270:
                degrees = 270;
                break;
            default:
                degrees = 0;
                break;
        }
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            int result = (info.orientation + degrees) % 360;
            return (360 - result) % 360;
        }
        return (info.orientation - degrees + 360) % 360;
    }

    private Camera.Size pickPreviewSize(Camera.Parameters params) {
        List<Camera.Size> sizes = params.getSupportedPreviewSizes();
        if (sizes == null) {
            return null;
        }
        Camera.Size best = null;
        for (Camera.Size size : sizes) {
            int pixels = size.width * size.height;
            if (pixels <= 1920 * 1080 && (best == null || pixels > best.width * best.height)) {
                best = size;
            }
        }
        return best;
    }

    private void decodeFrame(byte[] data, Camera cam, int width, int height) {
        try {
            PlanarYUVLuminanceSource source = new PlanarYUVLuminanceSource(
                    data, width, height, 0, 0, width, height, false);
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            Result result = reader.decodeWithState(bitmap);
            if (result != null && result.getText() != null) {
                deliver(result.getText());
            }
        } catch (Exception ignored) {
            // 没扫到属正常情况，继续下一帧
        } finally {
            reader.reset();
            decoding = false;
            if (!finished && camera == cam) {
                try {
                    cam.addCallbackBuffer(data);
                } catch (Exception ignored) {
                    // 相机可能已被释放
                }
            }
        }
    }

    private void deliver(String text) {
        if (finished) {
            return;
        }
        finished = true;
        main.post(() -> {
            Intent intent = new Intent();
            intent.putExtra(EXTRA_RESULT, text);
            setResult(Activity.RESULT_OK, intent);
            finish();
        });
    }

    private void releaseCamera() {
        Camera cam = camera;
        camera = null;
        if (cam != null) {
            try {
                cam.setPreviewCallbackWithBuffer(null);
                cam.stopPreview();
                cam.release();
            } catch (Exception ignored) {
                // 释放阶段失败可忽略
            }
        }
    }

    @Override
    protected void onDestroy() {
        finished = true;
        main.removeCallbacksAndMessages(null);
        releaseCamera();
        decoder.shutdownNow();
        super.onDestroy();
    }
}
