package com.jj.musebrowser;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.hardware.Camera;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;

import java.io.InputStream;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;

/** 扫码：直接调手机摄像头扫二维码，或选相册图片识别。ZXing 解码。
 *  结果经 setResult 返回 "scan_result"，网址由 MainActivity 打开。 */
public final class ScanActivity extends Activity implements SurfaceHolder.Callback {
    private Camera camera;
    private SurfaceView preview;
    private volatile boolean decoding;
    private volatile boolean done;
    private long lastTry;
    private final MultiFormatReader reader = new MultiFormatReader();

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Map<DecodeHintType, Object> hints = new EnumMap<DecodeHintType, Object>(
                DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, EnumSet.of(
                BarcodeFormat.QR_CODE, BarcodeFormat.CODE_128,
                BarcodeFormat.EAN_13, BarcodeFormat.DATA_MATRIX));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        reader.setHints(hints);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(this);
        root.addView(preview, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        TextView tip = new TextView(this);
        tip.setText("对准二维码");
        tip.setTextColor(Color.WHITE);
        tip.setTextSize(15);
        tip.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        tipLp.topMargin = dp(48);
        root.addView(tip, tipLp);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER);
        bottom.setPadding(dp(16), dp(12), dp(16), dp(28));
        Button album = pillBtn("相册图片");
        album.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_PICK);
                i.setType("image/*");
                startActivityForResult(i, 2);
            }
        });
        bottom.addView(album);
        Button cancel = pillBtn("取消");
        cancel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cancelLp.leftMargin = dp(12);
        bottom.addView(cancel, cancelLp);
        root.addView(bottom, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        setContentView(root);

        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        }
    }

    private Button pillBtn(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        android.graphics.drawable.GradientDrawable d =
                new android.graphics.drawable.GradientDrawable();
        d.setColor(0xCC5546D8);
        d.setCornerRadius(dp(24));
        b.setBackground(d);
        b.setPadding(dp(24), dp(10), dp(24), dp(10));
        return b;
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms,
            int[] grants) {
        if (code == 1 && (grants.length == 0
                || grants[0] != PackageManager.PERMISSION_GRANTED)) {
            Toast.makeText(this, "没给摄像头权限，可用相册图片扫码",
                    Toast.LENGTH_LONG).show();
        } else {
            startCamera();
        }
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { startCamera(); }

    @Override public void surfaceChanged(SurfaceHolder holder, int f, int w, int h) {}

    @Override public void surfaceDestroyed(SurfaceHolder holder) { stopCamera(); }

    private void startCamera() {
        if (camera != null || done) return;
        if (checkSelfPermission(Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            camera = Camera.open();
            camera.setDisplayOrientation(90);
            Camera.Parameters p = camera.getParameters();
            if (p.getSupportedFocusModes().contains(
                    Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            }
            camera.setParameters(p);
            camera.setPreviewDisplay(preview.getHolder());
            camera.setPreviewCallback(new Camera.PreviewCallback() {
                public void onPreviewFrame(byte[] data, Camera cam) {
                    long now = System.currentTimeMillis();
                    if (decoding || done || now - lastTry < 350) return;
                    lastTry = now;
                    decoding = true;
                    final Camera.Size size = cam.getParameters().getPreviewSize();
                    final byte[] frame = data;
                    new Thread(new Runnable() {
                        public void run() {
                            String text = decodeYuv(frame, size.width, size.height);
                            decoding = false;
                            if (text != null) deliver(text);
                        }
                    }).start();
                }
            });
            camera.startPreview();
        } catch (Throwable t) {
            Toast.makeText(this, "摄像头打开失败：" + t.getMessage(),
                    Toast.LENGTH_LONG).show();
            stopCamera();
        }
    }

    private void stopCamera() {
        if (camera != null) {
            try { camera.setPreviewCallback(null); } catch (Throwable ignored) {}
            try { camera.stopPreview(); } catch (Throwable ignored) {}
            try { camera.release(); } catch (Throwable ignored) {}
            camera = null;
        }
    }

    @Override protected void onPause() {
        stopCamera();
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (preview.getHolder().getSurface().isValid()) startCamera();
    }

    private String decodeYuv(byte[] data, int w, int h) {
        try {
            // 预览帧是横向的，旋转 90 度再解
            byte[] rotated = new byte[data.length];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    rotated[x * h + (h - y - 1)] = data[y * w + x];
                }
            }
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(
                    rotated, h, w, 0, 0, h, w, false);
            Result r = reader.decodeWithState(new BinaryBitmap(
                    new HybridBinarizer(src)));
            return r == null ? null : r.getText();
        } catch (Throwable t) {
            return null;
        } finally {
            reader.reset();
        }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != 2 || res != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        new Thread(new Runnable() {
            public void run() {
                String text = decodeImage(uri);
                if (text != null) {
                    deliver(text);
                } else {
                    runOnUiThread(new Runnable() {
                        public void run() {
                            Toast.makeText(ScanActivity.this,
                                    "这张图没识别到二维码", Toast.LENGTH_LONG).show();
                        }
                    });
                }
            }
        }).start();
    }

    private String decodeImage(Uri uri) {
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (in != null) in.close();
            if (bmp == null) return null;
            int max = 1600;
            if (bmp.getWidth() > max || bmp.getHeight() > max) {
                float s = Math.min((float) max / bmp.getWidth(),
                        (float) max / bmp.getHeight());
                bmp = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, (int) (bmp.getWidth() * s)),
                        Math.max(1, (int) (bmp.getHeight() * s)), true);
            }
            int w = bmp.getWidth(), h = bmp.getHeight();
            int[] pixels = new int[w * h];
            bmp.getPixels(pixels, 0, w, 0, 0, w, h);
            RGBLuminanceSource src = new RGBLuminanceSource(w, h, pixels);
            Result r = reader.decodeWithState(new BinaryBitmap(
                    new HybridBinarizer(src)));
            return r == null ? null : r.getText();
        } catch (Throwable t) {
            return null;
        } finally {
            reader.reset();
        }
    }

    private void deliver(final String text) {
        if (done) return;
        done = true;
        runOnUiThread(new Runnable() {
            public void run() {
                stopCamera();
                Intent i = new Intent();
                i.putExtra("scan_result", text);
                setResult(RESULT_OK, i);
                finish();
            }
        });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
